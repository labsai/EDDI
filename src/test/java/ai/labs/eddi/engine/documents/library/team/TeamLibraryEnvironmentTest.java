/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.internal.groups.PeopleFixtures;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.FacilitatorConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.FacilitatorMove;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TiePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.VoteConfig;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.HumanTieBreakConfig;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment.Readers;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The facts of a group member turn, as the team library check reads them. */
class TeamLibraryEnvironmentTest {

    private static final String GC = "64b7f0c2a1d3e4f5a6b7c8f0";
    private static final String GROUP = "6560a1b2c3d4e5f6a7b8cb01";

    private IGroupConversationStore discussions;
    private IAgentGroupStore groups;
    private IDocumentDescriptorStore descriptors;
    private TeamLibraryEnvironment env;
    private GroupConversation discussion;

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> instance(T value) {
        Instance<T> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(value != null);
        when(instance.get()).thenReturn(value);
        return instance;
    }

    @BeforeEach
    void setUp() throws Exception {
        discussions = mock(IGroupConversationStore.class);
        groups = mock(IAgentGroupStore.class);
        descriptors = mock(IDocumentDescriptorStore.class);
        discussion = new GroupConversation();
        discussion.setGroupId(GROUP);
        discussion.setUserId("alice");
        when(discussions.read(GC)).thenReturn(discussion);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(GROUP);
        when(current.getVersion()).thenReturn(1);
        when(groups.getCurrentResourceId(GROUP)).thenReturn(current);
        var descriptor = new DocumentDescriptor();
        descriptor.setSpaceId("team:engineering");
        when(descriptors.readCurrentDescriptor(GROUP)).thenReturn(descriptor);
        env = new TeamLibraryEnvironment(instance(null), instance(descriptors), instance(discussions), instance(groups),
                instance((CallerIdentityContext) null));
    }

    private static AgentGroupConfiguration config(GroupMember... members) {
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(members));
        return config;
    }

    @Test
    void aCadenceRun_isOnlyTheRunningDiscussionsOwnMembersInItsFirstRound() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        discussion.setRequiresGroupLease(true);
        var memory = turn("conv-1", GC);
        assertFalse(env.group(GC, memory).orElseThrow().cadenceRun(), "without the registry nobody vouches for it");

        var registry = new LiveDiscussionRegistry();
        env.liveDiscussions = instance(registry);
        assertFalse(env.group(GC, memory).orElseThrow().cadenceRun(), "not running");

        var running = new GroupConversation();
        running.setId(GC);
        running.setGroupId(GROUP);
        running.setRequiresGroupLease(true);
        running.getMemberConversationIds().put("agent-1", "conv-1");
        registry.register(running);
        assertTrue(env.group(GC, memory).orElseThrow().cadenceRun());
        discussion.setRequiresGroupLease(false);
        assertTrue(env.group(GC, memory).orElseThrow().cadenceRun(), "the mark is stored only when the run pauses or ends");
        assertFalse(env.group(GC, turn("conv-2", GC)).orElseThrow().cadenceRun(), "not a member's conversation");
        assertFalse(env.group(GC, turn(null, GC)).orElseThrow().cadenceRun());
        assertFalse(env.group(GC, turn("conv-1", null)).orElseThrow().cadenceRun(), "a turn the engine did not start");
        assertFalse(env.group(GC, turn("conv-1", "gc-other")).orElseThrow().cadenceRun(), "a turn of another discussion");
        assertTrue(env.isCadenceMember(GC, "conv-1"), "whoever starts the turn, the conversation is the run's");
        assertFalse(env.isCadenceMember(GC, "conv-2"));
        assertFalse(env.isCadenceMember(null, "conv-1"));

        assertNull(env.group(GC, memory).orElseThrow().cadenceLibrarySpaceId());
        discussion.setCadenceLibrarySpace("team:sales");
        running.setCadenceLibrarySpace("team:engineering");
        assertEquals("team:engineering", env.group(GC, memory).orElseThrow().cadenceLibrarySpaceId(), "from the running discussion alone");
        assertNull(env.group(GC).orElseThrow().cadenceLibrarySpaceId());

        assertEquals(List.of(), env.group(GC, memory).orElseThrow().humanMemberIds());
        running.getDynamicMembers().add(new GroupMember("erin", "Erin", 2, null, MemberType.HUMAN));
        assertEquals(List.of("erin"), env.group(GC, memory).orElseThrow().humanMemberIds(), "joined since the discussion was stored");

        running.setRound(2);
        assertFalse(env.group(GC, memory).orElseThrow().cadenceRun(), "somebody's question to the finished discussion");
        assertFalse(env.isCadenceMember(GC, "conv-1"));
        running.setRound(1);
        running.setRequiresGroupLease(false);
        assertFalse(env.group(GC, memory).orElseThrow().cadenceRun(), "not started by a cadence");
    }

    private static ConversationMemory turn(String conversationId, String discussionTurnOf) {
        var memory = new ConversationMemory(conversationId, "agent-1", 1, "alice");
        memory.setDiscussionTurn(discussionTurnOf, true);
        return memory;
    }

    @Test
    void aHumanMemberTheRunningDiscussionWasStartedWith_countsAfterLeavingTheStoredGroup() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        var registry = new LiveDiscussionRegistry();
        env.liveDiscussions = instance(registry);
        var running = new GroupConversation();
        running.setId(GC);
        registry.register(running);
        assertEquals(List.of(), env.group(GC).orElseThrow().humanMemberIds());
        running.setGoverningConfig(config(new GroupMember("carol", "Carol", 2, null, MemberType.HUMAN)));
        assertEquals(List.of("carol"), env.group(GC).orElseThrow().humanMemberIds(), "in any discussion, not only a cadence's");
    }

    @Test
    void aCadencesTeam_isTheOneItsGroupIsFiledIn() throws Exception {
        assertTrue(env.cadenceTeam(GROUP).isEmpty(), "team libraries are off");
        var settings = mock(TeamLibrarySettingsService.class);
        when(settings.enabled()).thenReturn(true);
        env = new TeamLibraryEnvironment(instance(settings), instance(descriptors), instance(discussions), instance(groups),
                instance((CallerIdentityContext) null));
        assertEquals("team:engineering", env.cadenceTeam(GROUP).orElseThrow().spaceId());
        assertTrue(env.cadenceTeam("elsewhere").isEmpty());
        var personal = new DocumentDescriptor();
        personal.setSpaceId("user:alice");
        when(descriptors.readCurrentDescriptor(GROUP)).thenReturn(personal);
        assertTrue(env.cadenceTeam(GROUP).isEmpty(), "a personal space");
        personal.setSpaceId("engineering");
        assertTrue(env.cadenceTeam(GROUP).isEmpty(), "a space of no kind is not read as a team's name");
    }

    @Test
    void humanMembersComeFromTheConfiguration_beforeTheyEverSpeak() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT),
                new GroupMember("carol", "Carol", 2, null, MemberType.HUMAN)));
        GroupFacts facts = env.group(GC).orElseThrow();
        assertEquals(List.of("carol"), facts.humanMemberIds(), "declared, not yet asked for a turn");
        assertEquals("alice", facts.starterUserId());
        assertEquals("team:engineering", facts.groupSpaceId());
        assertFalse(facts.cadenceRun());
    }

    @Test
    void anUnreadableConfiguration_countsAsAnOutsideMember() throws Exception {
        when(groups.read(any(), any())).thenThrow(new IResourceStore.ResourceStoreException("down"));
        assertTrue(env.group(GC).orElseThrow().rosterUnreadable());
    }

    @Test
    void recordedAndRecruitedHumansCountToo() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        discussion.getDynamicMembers().add(new GroupMember("dave", "Dave", 3, null, MemberType.HUMAN));
        discussion.setHumanMemberIds(List.of("erin"));
        assertEquals(List.of("dave", "erin"), env.group(GC).orElseThrow().humanMemberIds());
    }

    private static FacilitatorConfig facilitator(boolean enabled, FacilitatorMove move, String escalateTo) {
        return new FacilitatorConfig(enabled, "facilitator-1", List.of(FacilitatorMove.CONTINUE, move), null, 3, escalateTo);
    }

    private static DiscussionPhase vote(TiePolicy tiePolicy, HumanTieBreakConfig tieBreak) {
        return new DiscussionPhase("Vote", PhaseType.VOTE, "ALL", TurnOrder.PARALLEL, ContextScope.NONE, false, null, 1, false, null, false,
                new VoteConfig(null, null, null, 0.5, null, false, tiePolicy, tieBreak), null);
    }

    @Test
    void whoeverTheFacilitatorMayEscalateTo_readsFromTheStart() throws Exception {
        var config = config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT));
        when(groups.read(GROUP, 1)).thenReturn(config);

        config.setFacilitator(facilitator(true, FacilitatorMove.ESCALATE_HUMAN, "erin"));
        assertEquals(List.of("erin"), env.group(GC).orElseThrow().humanMemberIds(), "nobody has been asked yet");
        assertTrue(env.isShared(GC));

        config.setFacilitator(facilitator(true, FacilitatorMove.ESCALATE_HUMAN, "alice"));
        assertFalse(env.isShared(GC), "the starter answers their own discussion's questions");
        config.setFacilitator(facilitator(true, FacilitatorMove.CALL_VOTE, "erin"));
        assertFalse(env.isShared(GC), "a move that is not allowed asks nobody");
        config.setFacilitator(facilitator(false, FacilitatorMove.ESCALATE_HUMAN, "erin"));
        assertFalse(env.isShared(GC), "a facilitator that is off asks nobody");
    }

    /** Its facilitator cannot escalate there, so nobody is asked. */
    @Test
    void whoeverTheFacilitatorMayEscalateTo_isNoReaderOfAGroupMembersTurn() throws Exception {
        var config = config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT));
        config.setFacilitator(facilitator(true, FacilitatorMove.ESCALATE_HUMAN, "erin"));
        when(groups.read(GROUP, 1)).thenReturn(config);
        discussion.setDepth(1);
        assertFalse(env.isShared(GC), "the stored configuration");

        discussion.setPendingHumanInput(new GroupConversation.PendingHumanInput("erin", "Erin", 0, 0, 0, "FOLLOW_UP", "Which one?",
                "SKIP_TURN", Instant.now()));
        assertTrue(env.isShared(GC), "whoever it is waiting for counts all the same");
    }

    @Test
    void whoeverTheFacilitatorMayEscalateTo_isNoReaderOfARunningGroupMembersTurn() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        discussion.setDepth(1);
        var governing = config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT));
        governing.setFacilitator(facilitator(true, FacilitatorMove.ESCALATE_HUMAN, "erin"));
        var running = new GroupConversation();
        running.setId(GC);
        running.setDepth(1);
        running.setGoverningConfig(governing);
        var registry = new LiveDiscussionRegistry();
        registry.register(running);
        env.liveDiscussions = instance(registry);

        assertFalse(env.isShared(GC), "the configuration it runs with");
        running.setDepth(0);
        assertTrue(env.isShared(GC), "no depth known: counted");
    }

    @Test
    void whoeverTheFacilitatorMayEscalateTo_readsADelegatedDiscussion() throws Exception {
        var config = config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT));
        config.setFacilitator(facilitator(true, FacilitatorMove.ESCALATE_HUMAN, "erin"));
        when(groups.read(GROUP, 1)).thenReturn(config);
        discussion.setDepth(1);
        discussion.setDelegated(true);
        assertTrue(env.isShared(GC), "it can pause for them");
    }

    /** A tied vote pauses there too and shows them its question. */
    @Test
    void whoeverDecidesATie_readsAlsoAGroupMembersTurn() throws Exception {
        var config = config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT));
        config.setPhases(List.of(vote(TiePolicy.HUMAN_DECIDES, new HumanTieBreakConfig("erin", null, null))));
        when(groups.read(GROUP, 1)).thenReturn(config);
        discussion.setDepth(1);
        assertTrue(env.isShared(GC));
    }

    @Test
    void whoeverDecidesATie_readsFromTheStart() throws Exception {
        var config = config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT));
        when(groups.read(GROUP, 1)).thenReturn(config);

        config.setPhases(List.of(vote(TiePolicy.HUMAN_DECIDES, new HumanTieBreakConfig("erin", null, null))));
        assertEquals(List.of("erin"), env.group(GC).orElseThrow().humanMemberIds());
        assertTrue(env.isShared(GC));

        config.setPhases(List.of(vote(TiePolicy.HUMAN_DECIDES, new HumanTieBreakConfig("alice", null, null))));
        assertFalse(env.isShared(GC), "the starter decides");
        config.setPhases(List.of(vote(TiePolicy.NO_DECISION, new HumanTieBreakConfig("erin", null, null))));
        assertFalse(env.isShared(GC), "nobody is asked under another tie policy");
    }

    /** A resumed discussion runs the phases it stored, not the group's. */
    @Test
    void whoeverDecidesATieInThePhasesTheDiscussionStored_countsAfterTheGroupWasEdited() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        assertFalse(env.isShared(GC));

        discussion.setRuntimePhases(List.of(vote(TiePolicy.HUMAN_DECIDES, new HumanTieBreakConfig("erin", null, null))));
        assertEquals(List.of("erin"), env.group(GC).orElseThrow().humanMemberIds());
        assertTrue(env.isShared(GC));

        discussion.setRuntimePhases(List.of(vote(TiePolicy.HUMAN_DECIDES, new HumanTieBreakConfig("alice", null, null))));
        assertFalse(env.isShared(GC), "the starter decides");
    }

    @Test
    void whoeverDecidesATieInThePhasesOfTheRunningDiscussion_counts() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        var registry = new LiveDiscussionRegistry();
        env.liveDiscussions = instance(registry);
        var running = new GroupConversation();
        running.setId(GC);
        registry.register(running);
        assertFalse(env.isShared(GC));

        running.setRuntimePhases(List.of(vote(TiePolicy.HUMAN_DECIDES, new HumanTieBreakConfig("erin", null, null))));
        assertTrue(env.isShared(GC));
    }

    @Test
    void whoeverTheDiscussionIsWaitingFor_countsAfterTheGroupWasEdited() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));

        discussion.setPendingHumanInput(new GroupConversation.PendingHumanInput("erin", "Erin", 0, 0, 0, "FACILITATION", "Which one?",
                "SKIP_TURN", Instant.now()));

        assertTrue(env.isShared(GC), "they were asked, and may still answer");
    }

    @Test
    void thePeopleARunningDiscussionWasStartedWith_countAfterTheStoredGroupDroppedThem() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        var registry = new LiveDiscussionRegistry();
        env.liveDiscussions = instance(registry);
        var running = new GroupConversation();
        running.setId(GC);
        registry.register(running);
        assertFalse(env.isShared(GC));

        var governing = config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT));
        governing.setFacilitator(facilitator(true, FacilitatorMove.ESCALATE_HUMAN, "erin"));
        governing.setPhases(List.of(vote(TiePolicy.HUMAN_DECIDES, new HumanTieBreakConfig("frank", null, null))));
        running.setGoverningConfig(governing);
        assertEquals(List.of("erin", "frank"), env.group(GC).orElseThrow().humanMemberIds());
        assertTrue(env.isShared(GC));
    }

    @Test
    void withoutSettingsATeamCountsAsOrphaned_andNoTeamAsNone() {
        assertTrue(env.orphaned("team:engineering"), "nobody can tell: closed");
        assertFalse(env.orphaned("user:alice"));
        assertFalse(env.orphaned(null));
    }

    @Test
    void anUnreadableDiscussion_isEmpty() throws Exception {
        when(discussions.read(GC)).thenThrow(new IResourceStore.ResourceStoreException("down"));
        assertTrue(env.group(GC).isEmpty());
        assertTrue(env.group(null).isEmpty());
        assertFalse(env.enabled(), "no settings service: no team library");
    }

    private static final String PARENT_GC = "64b7f0c2a1d3e4f5a6b7c8f1";
    private static final String PARENT_GROUP = "6560a1b2c3d4e5f6a7b8cb02";

    private GroupConversation parentDiscussion(String starter, GroupMember... members) throws Exception {
        var parent = new GroupConversation();
        parent.setGroupId(PARENT_GROUP);
        parent.setUserId(starter);
        when(discussions.read(PARENT_GC)).thenReturn(parent);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(PARENT_GROUP);
        when(current.getVersion()).thenReturn(1);
        when(groups.getCurrentResourceId(PARENT_GROUP)).thenReturn(current);
        when(groups.read(PARENT_GROUP, 1)).thenReturn(config(members));
        return parent;
    }

    @Test
    void parentHumansCountInADelegatedDiscussion() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        assertEquals(List.of(), env.group(GC).orElseThrow().humanMemberIds(), "started from no discussion");
        assertFalse(TeamLibraryEnvironment.sharedWithOtherHumans(env.group(GC).orElseThrow()));

        parentDiscussion("alice", new GroupMember("xavier", "Xavier", 1, null, MemberType.HUMAN));
        discussion.setOriginGroupConversationId(PARENT_GC);

        var facts = env.group(GC).orElseThrow();
        assertEquals(List.of("xavier", "alice"), facts.humanMemberIds(), "the humans of the discussion it came from, and its starter");
        assertFalse(facts.rosterUnreadable());
        assertTrue(TeamLibraryEnvironment.sharedWithOtherHumans(facts));
    }

    private void nestedGroup(String id, AgentGroupConfiguration config) throws Exception {
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(id);
        when(current.getVersion()).thenReturn(1);
        when(groups.getCurrentResourceId(id)).thenReturn(current);
        when(groups.read(id, 1)).thenReturn(config);
    }

    @Test
    void peopleOfNestedGroupsReadTheAnswer_inEveryDiscussionOfTheChain() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(PeopleFixtures.subGroup("sub-1")));
        nestedGroup("sub-1", config(PeopleFixtures.human("ben"), PeopleFixtures.subGroup(GROUP)));
        var facts = env.callingDiscussion(GC).orElseThrow().facts();
        assertEquals(List.of("ben"), facts.humanMemberIds());
        assertFalse(facts.rosterUnreadable(), "a group nested in itself is complete");
        assertEquals(List.of(), env.group(GC).orElseThrow().humanMemberIds(), "what a turn is offered is decided as before");

        when(groups.read(GROUP, 1)).thenReturn(config());
        parentDiscussion("alice", PeopleFixtures.subGroup("sub-1"));
        discussion.setOriginGroupConversationId(PARENT_GC);
        assertEquals(List.of("ben", "alice"), env.callingDiscussion(GC).orElseThrow().facts().humanMemberIds());

        parentDiscussion("alice", PeopleFixtures.subGroup("sub-gone"));
        assertTrue(env.callingDiscussion(GC).orElseThrow().facts().rosterUnreadable());
        assertFalse(env.group(GC).orElseThrow().rosterUnreadable());
    }

    @Test
    void nestedGroupsOfTheConfigurationARunningDiscussionStartedWith_count() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config());
        nestedGroup("sub-1", config(PeopleFixtures.human("ben")));
        var registry = new LiveDiscussionRegistry();
        env.liveDiscussions = instance(registry);
        var running = new GroupConversation();
        running.setId(GC);
        running.setGoverningConfig(config(PeopleFixtures.subGroup("sub-1")));
        registry.register(running);
        assertEquals(List.of("ben"), env.callingDiscussion(GC).orElseThrow().facts().humanMemberIds());
        running.setGoverningConfig(config(PeopleFixtures.subGroup("sub-gone")));
        assertTrue(env.callingDiscussion(GC).orElseThrow().facts().rosterUnreadable());
    }

    @Test
    void theFilesOfTheCallingDiscussion_areTheStoredAndTheRunningOnes_eachAsItsPart() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config());
        var page = new AttachmentSelector("file-1", "4-4", null, null);
        discussion.setAttachmentSelectors(List.of(page));
        assertEquals(Set.of(page), env.callingDiscussion(GC).orElseThrow().files());

        var registry = new LiveDiscussionRegistry();
        env.liveDiscussions = instance(registry);
        var running = new GroupConversation();
        running.setId(GC);
        var shared = AttachmentSelector.wholeFile("file-2");
        running.setMemberShares(List.of(new GroupConversation.MemberShare(shared, "conv-1", List.of(), 1, 2)));
        registry.register(running);
        assertEquals(Set.of(page, shared), env.callingDiscussion(GC).orElseThrow().files());

        assertTrue(env.callingDiscussion(null).isEmpty());
        assertTrue(env.callingDiscussion("64b7f0c2a1d3e4f5a6b7c8ff").isEmpty());
        doThrow(new IResourceStore.ResourceStoreException("down")).when(discussions).read(GC);
        assertTrue(env.callingDiscussion(GC).isEmpty());
    }

    @Test
    void aParentWithOnlyTheSameStarter_addsNobodyElse() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        parentDiscussion("alice", new GroupMember("alice", "Alice", 1, null, MemberType.HUMAN));
        discussion.setOriginGroupConversationId(PARENT_GC);

        assertFalse(TeamLibraryEnvironment.sharedWithOtherHumans(env.group(GC).orElseThrow()));
    }

    @Test
    void aParentStartedBySomebodyElse_isShared() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        parentDiscussion("bob", new GroupMember("agent-2", "Agent", 1, null, MemberType.AGENT));
        discussion.setOriginGroupConversationId(PARENT_GC);

        assertTrue(TeamLibraryEnvironment.sharedWithOtherHumans(env.group(GC).orElseThrow()));
    }

    @Test
    void aParentThatCannotBeRead_orAChainThatReturnsToItself_makesTheRosterUnreadable() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        discussion.setOriginGroupConversationId("64b7f0c2a1d3e4f5a6b7c8ff");
        assertTrue(env.group(GC).orElseThrow().rosterUnreadable(), "the discussion it came from is gone");

        var parent = parentDiscussion("alice");
        parent.setOriginGroupConversationId(GC);
        discussion.setOriginGroupConversationId(PARENT_GC);
        assertTrue(env.group(GC).orElseThrow().rosterUnreadable(), "a chain that returns to itself is not followed");
    }

    @Test
    void aReadThatFailed_isToldFromADiscussionThatIsGone() throws Exception {
        var down = new IResourceStore.ResourceStoreException("down");
        var gone = new IResourceStore.ResourceNotFoundException("gone");
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("agent-1", "Agent", 1, null, MemberType.AGENT)));
        assertEquals(Readers.STARTER_ONLY, env.readersOf(GC));
        assertEquals(Readers.STARTER_ONLY, env.readersOf(null));

        doThrow(down).when(discussions).read(GC);
        assertEquals(Readers.UNKNOWN, env.readersOf(GC), "the discussion");
        doThrow(new IllegalStateException("no connection")).when(discussions).read(GC);
        assertEquals(Readers.UNKNOWN, env.readersOf(GC), "a driver's own exception");
        assertTrue(env.isShared(GC), "whoever cannot ask again treats it as shared");
        doThrow(gone).when(discussions).read(GC);
        assertEquals(Readers.OTHERS, env.readersOf(GC));

        doReturn(discussion).when(discussions).read(GC);
        discussion.setOriginGroupConversationId(PARENT_GC);
        doThrow(down).when(discussions).read(PARENT_GC);
        assertEquals(Readers.UNKNOWN, env.readersOf(GC), "the discussion it came from");
        doThrow(gone).when(discussions).read(PARENT_GC);
        assertEquals(Readers.OTHERS, env.readersOf(GC));

        discussion.setOriginGroupConversationId(null);
        doThrow(down).when(groups).read(GROUP, 1);
        assertEquals(Readers.UNKNOWN, env.readersOf(GC), "the group's configuration");
        discussion.getDynamicMembers().add(new GroupMember("erin", "Erin", 2, null, MemberType.HUMAN));
        assertEquals(Readers.OTHERS, env.readersOf(GC), "one reader is known, whatever else could not be read");
    }

    @Test
    void theAudienceOfATurn_isItsOwnDiscussion_elseTheOneItsWorkCameFrom() throws Exception {
        when(groups.read(GROUP, 1)).thenReturn(config(new GroupMember("xavier", "Xavier", 1, null, MemberType.HUMAN)));
        var oneToOne = new ConversationMemory("conv-9", "agent-1", 1, "alice");
        assertTrue(env.audience(oneToOne).isEmpty(), "a conversation only its user reads");

        var callee = new ConversationMemory("conv-9", "agent-1", 1, "alice");
        callee.getCurrentStep().storeData(new Data<>("context:originGroupConversationId", new Context(Context.ContextType.string, GC)));
        assertTrue(TeamLibraryEnvironment.sharedWithOtherHumans(env.audience(callee).orElseThrow()));

        var unknown = new ConversationMemory("conv-9", "agent-1", 1, "alice");
        unknown.getCurrentStep()
                .storeData(new Data<>("context:originGroupConversationId", new Context(Context.ContextType.string, "64b7f0c2a1d3e4f5a6b7c8ff")));
        assertTrue(env.audience(unknown).orElseThrow().rosterUnreadable(), "a discussion that cannot be read is shared");
    }
}
