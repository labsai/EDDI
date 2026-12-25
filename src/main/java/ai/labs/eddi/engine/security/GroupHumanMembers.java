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
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Who is a HUMAN member of a group <em>now</em>: the members its current
 * configuration declares, and for a discussion also those recruited into it at
 * runtime. A configuration that cannot be read makes nobody a member.
 * <p>
 * Never {@code GroupConversation#getHumanMemberIds()}: that is the record of
 * everybody who was ever asked for a turn, and a person taken out of the group
 * stays in it.
 */
public final class GroupHumanMembers {

    private static final Logger LOGGER = Logger.getLogger(GroupHumanMembers.class);

    /** What a person taken out of a group is told. */
    public static final String REMOVED_MESSAGE = "You are no longer a member of this group, so this turn is not yours to answer any more. "
            + "The owner of the discussion can skip or cancel it, or add you to the group again.";

    private GroupHumanMembers() {
    }

    /**
     * Whether {@code principal} is a HUMAN member of the group's current
     * configuration.
     */
    public static boolean isHumanMember(IAgentGroupStore store, String groupId, String principal) {
        return principal != null && isHumanMember(currentMembers(store, groupId), principal);
    }

    /**
     * Whether the member turn {@code discussion} waits on belongs to somebody who
     * is no longer a member of its group. {@code false} when nothing is pending,
     * and for the two requests that are not a member's turn and whose addressee
     * need not be a member: a facilitator's escalation and a tie-break (neither has
     * a speaker position).
     */
    public static boolean pendingMemberRemoved(IAgentGroupStore store, GroupConversation discussion) {
        return pendingMemberRemoved(discussion, currentMembers(store, discussion == null ? null : discussion.getGroupId()));
    }

    /**
     * As {@link #pendingMemberRemoved(IAgentGroupStore, GroupConversation)}, for a
     * listing: each group's configuration is read once.
     */
    public static final class Lookup {
        private final IAgentGroupStore store;
        private final Map<String, List<GroupMember>> membersByGroup = new HashMap<>();

        public Lookup(IAgentGroupStore store) {
            this.store = store;
        }

        public boolean pendingMemberRemoved(GroupConversation discussion) {
            if (discussion == null || discussion.getGroupId() == null) {
                return GroupHumanMembers.pendingMemberRemoved(discussion, null);
            }
            if (!membersByGroup.containsKey(discussion.getGroupId())) {
                membersByGroup.put(discussion.getGroupId(), currentMembers(store, discussion.getGroupId()));
            }
            return GroupHumanMembers.pendingMemberRemoved(discussion, membersByGroup.get(discussion.getGroupId()));
        }
    }

    private static boolean pendingMemberRemoved(GroupConversation discussion, List<GroupMember> configured) {
        GroupConversation.PendingHumanInput pending = discussion == null ? null : discussion.getPendingHumanInput();
        if (pending == null || pending.speakerIdx() < 0 || (pending.detail() != null && pending.detail().isTieBreak())) {
            return false;
        }
        String memberId = pending.memberId();
        return memberId == null || !(isHumanMember(configured, memberId) || isHumanMember(discussion.getDynamicMembers(), memberId));
    }

    private static boolean isHumanMember(List<GroupMember> members, String principal) {
        if (members == null) {
            return false;
        }
        for (GroupMember member : members) {
            if (member != null && member.memberType() == MemberType.HUMAN && principal.equals(member.agentId())) {
                return true;
            }
        }
        return false;
    }

    /** The current configuration's members; {@code null} when it cannot be read. */
    private static List<GroupMember> currentMembers(IAgentGroupStore store, String groupId) {
        if (store == null || groupId == null) {
            return null;
        }
        try {
            var current = store.getCurrentResourceId(groupId);
            if (current == null) {
                return null;
            }
            AgentGroupConfiguration group = store.read(groupId, current.getVersion());
            return group == null ? null : group.getMembers();
        } catch (ResourceNotFoundException e) {
            return null;
        } catch (Exception e) {
            LOGGER.warnf("Could not read group %s to check its members: %s", sanitize(groupId), e.getMessage());
            return null;
        }
    }
}
