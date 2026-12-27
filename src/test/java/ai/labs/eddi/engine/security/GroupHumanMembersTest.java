/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.HumanRequestDetail;
import ai.labs.eddi.datastore.IResourceStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("GroupHumanMembers — who a pending member turn still belongs to")
class GroupHumanMembersTest {

    private static final String GROUP = "group-1";

    private final IAgentGroupStore store = mock(IAgentGroupStore.class);
    private AgentGroupConfiguration config;

    @BeforeEach
    void setUp() throws Exception {
        config = new AgentGroupConfiguration();
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(GROUP);
        when(current.getVersion()).thenReturn(2);
        when(store.getCurrentResourceId(GROUP)).thenReturn(current);
        when(store.read(GROUP, 2)).thenReturn(config);
    }

    private static GroupMember human(String id) {
        return new GroupMember(id, id, 1, null, MemberType.HUMAN);
    }

    private static GroupConversation pausedOn(String memberId, int speakerIdx, HumanRequestDetail detail) {
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId(GROUP);
        gc.setPendingHumanInput(new GroupConversation.PendingHumanInput(memberId, memberId, 0, 0, speakerIdx, "OPINION", "prompt", "SKIP_TURN",
                Instant.now(), detail));
        return gc;
    }

    @Test
    @DisplayName("a member still in the configuration keeps the turn")
    void memberStillListed() {
        config.setMembers(List.of(human("hannah")));

        assertFalse(GroupHumanMembers.pendingMemberRemoved(store, pausedOn("hannah", 1, null)));
        assertTrue(GroupHumanMembers.isHumanMember(store, GROUP, "hannah"));
    }

    @Test
    @DisplayName("a member taken out of the configuration loses the turn")
    void memberRemoved() {
        config.setMembers(List.of(human("somebody-else")));

        assertTrue(GroupHumanMembers.pendingMemberRemoved(store, pausedOn("hannah", 1, null)));
        assertFalse(GroupHumanMembers.isHumanMember(store, GROUP, "hannah"));
    }

    @Test
    @DisplayName("a member recruited into the discussion at runtime keeps the turn")
    void dynamicMember() {
        config.setMembers(List.of());
        var gc = pausedOn("hannah", 1, null);
        gc.setDynamicMembers(List.of(human("hannah")));

        assertFalse(GroupHumanMembers.pendingMemberRemoved(store, gc));
    }

    @Test
    @DisplayName("having once been asked for a turn does not make a member")
    void turnHistoryIsNotMembership() {
        config.setMembers(List.of());
        var gc = pausedOn("hannah", 1, null);
        gc.setHumanMemberIds(List.of("hannah"));

        assertTrue(GroupHumanMembers.pendingMemberRemoved(store, gc));
    }

    @Test
    @DisplayName("a tie-break and an escalation are not member turns: their addressee need not be a member")
    void tieBreakAndEscalationAreExempt() {
        config.setMembers(List.of());

        assertFalse(GroupHumanMembers.pendingMemberRemoved(store, pausedOn("facilitator-principal", -1, null)));
        assertFalse(GroupHumanMembers.pendingMemberRemoved(store,
                pausedOn("decider", -1, HumanRequestDetail.tieBreak(List.of("a", "b"), 0, "SKIP_TURN"))));
    }

    private static GroupConversation taskOf(String memberId) {
        return pausedOn(memberId, -1, new HumanRequestDetail(HumanRequestDetail.KIND_TASK, List.of(), "task-1", null, null));
    }

    @Test
    @DisplayName("a task-force task is a member's turn although it has no speaker position")
    void taskFollowsMembership() throws Exception {
        config.setMembers(List.of(human("hannah")));
        assertEquals(GroupHumanMembers.PendingMember.MEMBER, GroupHumanMembers.pendingMember(store, taskOf("hannah")));

        config.setMembers(List.of(human("somebody-else")));
        assertEquals(GroupHumanMembers.PendingMember.REMOVED, GroupHumanMembers.pendingMember(store, taskOf("hannah")));
        assertTrue(new GroupHumanMembers.Lookup(store).pendingMemberRemoved(taskOf("hannah")), "and so in the listing");

        when(store.read(anyString(), anyInt())).thenThrow(new IResourceStore.ResourceStoreException("down"));
        assertEquals(GroupHumanMembers.PendingMember.UNCHECKED, GroupHumanMembers.pendingMember(store, taskOf("hannah")));
    }

    @Test
    @DisplayName("a configuration that cannot be read says nothing either way: not removed, but unchecked")
    void unreadableIsUncheckedNotRemoved() throws Exception {
        when(store.read(anyString(), anyInt())).thenThrow(new IResourceStore.ResourceStoreException("down"));

        var pending = pausedOn("hannah", 1, null);
        assertEquals(GroupHumanMembers.PendingMember.UNCHECKED, GroupHumanMembers.pendingMember(store, pending));
        assertFalse(GroupHumanMembers.pendingMemberRemoved(store, pending), "the turn is not taken from them for good");
        assertFalse(new GroupHumanMembers.Lookup(store).pendingMemberRemoved(pending));
        assertFalse(GroupHumanMembers.isHumanMember(store, GROUP, "hannah"));
    }

    @Test
    @DisplayName("a group that no longer exists has no members; nothing pending is never removed")
    void goneGroupAndNothingPending() throws Exception {
        when(store.read(anyString(), anyInt())).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        assertEquals(GroupHumanMembers.PendingMember.REMOVED, GroupHumanMembers.pendingMember(store, pausedOn("hannah", 1, null)));
        assertEquals(GroupHumanMembers.PendingMember.MEMBER, GroupHumanMembers.pendingMember(store, new GroupConversation()));
    }

    @Test
    @DisplayName("only the two texts about a person's own turn are passed on")
    void refusalText() {
        assertEquals(GroupHumanMembers.REMOVED_MESSAGE, GroupHumanMembers.refusalText(GroupHumanMembers.REMOVED_MESSAGE, "Access denied"));
        assertEquals(GroupHumanMembers.UNCHECKED_MESSAGE, GroupHumanMembers.refusalText(GroupHumanMembers.UNCHECKED_MESSAGE, "Access denied"));
        assertEquals("Access denied", GroupHumanMembers.refusalText("anything else", "Access denied"));
    }

    @Test
    @DisplayName("a listing reads each group's configuration once")
    void lookupReadsEachGroupOnce() throws Exception {
        config.setMembers(List.of(human("hannah")));
        var lookup = new GroupHumanMembers.Lookup(store);

        assertFalse(lookup.pendingMemberRemoved(pausedOn("hannah", 1, null)));
        assertTrue(lookup.pendingMemberRemoved(pausedOn("bob", 1, null)));

        verify(store, times(1)).read(GROUP, 2);
    }
}
