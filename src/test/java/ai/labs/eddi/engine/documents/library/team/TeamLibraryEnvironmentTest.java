/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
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
}
