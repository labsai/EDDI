/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.PendingHumanInput;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople.Ruling;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople.Verdict;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.engine.internal.groups.PeopleFixtures.escalatingTo;
import static ai.labs.eddi.engine.internal.groups.PeopleFixtures.groupOf;
import static ai.labs.eddi.engine.internal.groups.PeopleFixtures.human;
import static ai.labs.eddi.engine.internal.groups.PeopleFixtures.subGroup;
import static ai.labs.eddi.engine.internal.groups.PeopleFixtures.tieDecidedBy;
import static ai.labs.eddi.engine.internal.groups.PeopleFixtures.voteDecidedBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Whom a discussion reaches, for the rule that keeps a file with its owner. */
@DisplayName("DiscussionPeople")
class DiscussionPeopleTest {

    private static final String GROUP = "group-1";

    private final Map<String, AgentGroupConfiguration> nested = new HashMap<>();

    private DiscussionPeople of(AgentGroupConfiguration group) {
        return DiscussionPeople.of(group, GROUP, nested::get);
    }

    /** The rule for a personal file of alice. */
    private static Ruling alices(DiscussionPeople people) {
        return people.mayReceiveLibraryFile(() -> new OwnerRef(OwnerScope.USER, "space-1", "alice"));
    }

    private static void assertReachesOnly(String principalId, DiscussionPeople people) {
        assertEquals(Verdict.NOT_THE_OWNER, alices(people).verdict());
        assertEquals(Verdict.ALLOWED,
                people.mayReceiveLibraryFile(() -> new OwnerRef(OwnerScope.USER, "space-1", principalId)).verdict(), "nobody but " + principalId);
    }

    @Test
    @DisplayName("who the facilitator may escalate to counts, except where the discussion runs as a member's turn and cannot escalate")
    void escalateTo() {
        assertReachesOnly("boss", of(escalatingTo(groupOf(), "boss")));
        assertEquals(Verdict.ALLOWED, alices(DiscussionPeople.of(escalatingTo(groupOf(), "boss"), GROUP, nested::get, true)).verdict());

        nested.put("sub", escalatingTo(groupOf(), "boss"));
        assertEquals(Verdict.ALLOWED, alices(of(groupOf(subGroup("sub")))).verdict(), "a nested discussion runs as a member's turn");
    }

    @Test
    @DisplayName("who decides a tie counts, in a nested group too")
    void tieDecider() {
        assertReachesOnly("judge", of(tieDecidedBy(groupOf(), "judge")));
        nested.put("sub", tieDecidedBy(groupOf(), "judge"));
        assertReachesOnly("judge", of(groupOf(subGroup("sub"))));
    }

    @Test
    @DisplayName("the running discussion adds its dynamic members, its stored phases' tie deciders and whoever it waits for")
    void runningDiscussion() {
        var recruited = new GroupConversation();
        recruited.setDynamicMembers(List.of(human("guest")));
        assertReachesOnly("guest", of(groupOf()).with(recruited));

        var voting = new GroupConversation();
        voting.setRuntimePhases(List.of(voteDecidedBy("judge")));
        assertReachesOnly("judge", of(groupOf()).with(voting));

        var waiting = new GroupConversation();
        waiting.setPendingHumanInput(new PendingHumanInput("asked", "Asked", 0, 0, 0, null, null, null, null));
        assertReachesOnly("asked", of(groupOf()).with(waiting));
    }

    @Test
    @DisplayName("only a member of the discussion's own group is named, also when a nested group lists the same person")
    void namesOnlyDirectMembers() {
        nested.put("sub", groupOf(human("bob")));
        assertNull(alices(of(groupOf(subGroup("sub")))).person().displayName());
        assertEquals("Person bob", alices(of(groupOf(subGroup("sub"), human("bob")))).person().displayName());
        assertNull(alices(of(escalatingTo(groupOf(), "boss"))).person().displayName());
    }

    @Test
    @DisplayName("groups that contain each other are read once; nesting deeper than the cap, like an unreadable group, leaves the people unknown")
    void cycleAndDepth() {
        nested.put("sub", groupOf(subGroup(GROUP), subGroup("sub")));
        assertEquals(Verdict.ALLOWED, alices(of(groupOf(subGroup("sub")))).verdict());

        for (int i = 1; i <= 8; i++) {
            nested.put("g" + i, groupOf(subGroup("g" + (i + 1))));
        }
        nested.put("g9", groupOf());
        assertEquals(Verdict.PEOPLE_UNKNOWN, alices(of(groupOf(subGroup("g1")))).verdict());
        nested.put("g8", groupOf());
        assertEquals(Verdict.ALLOWED, alices(of(groupOf(subGroup("g1")))).verdict(), "the deepest level that is read");
        nested.remove("g8");
        assertEquals(Verdict.PEOPLE_UNKNOWN, alices(of(groupOf(subGroup("g1")))).verdict());
    }
}
