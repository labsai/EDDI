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

    /**
     * What a person is told while the group's configuration cannot be read, so
     * nobody can say whether the turn is still theirs.
     */
    public static final String UNCHECKED_MESSAGE = "Your membership of this group could not be checked just now, so the turn cannot be "
            + "shown or answered at the moment. Nothing was lost: try again in a moment.";

    /** Whether a pending member turn still belongs to the person it waits on. */
    public enum PendingMember {
        /** Still a member, or the request is not a member's turn at all. */
        MEMBER,
        /** Known to have been taken out of the group. */
        REMOVED,
        /** The group's configuration could not be read: nobody can tell. */
        UNCHECKED
    }

    private GroupHumanMembers() {
    }

    /**
     * {@code message} when it is one of the two texts a person is told about their
     * own pending turn, otherwise {@code fallback}: no other refusal's text is
     * passed on.
     */
    public static String refusalText(String message, String fallback) {
        return REMOVED_MESSAGE.equals(message) || UNCHECKED_MESSAGE.equals(message) ? message : fallback;
    }

    /**
     * Whether {@code principal} is a HUMAN member of the group's current
     * configuration; {@code false} when it cannot be read.
     */
    public static boolean isHumanMember(IAgentGroupStore store, String groupId, String principal) {
        return principal != null && isHumanMember(currentMembers(store, groupId).members(), principal);
    }

    /**
     * Whether the member turn {@code discussion} waits on still belongs to the
     * person it waits on. {@link PendingMember#MEMBER} when nothing is pending, and
     * for the two requests that are not a member's turn and whose addressee need
     * not be a member: a facilitator's escalation and a tie-break. A task of a task
     * force is a member's turn like any other. A group that no longer exists has no
     * members; a configuration that could not be read says nothing either way.
     */
    public static PendingMember pendingMember(IAgentGroupStore store, GroupConversation discussion) {
        return pendingMember(discussion, currentMembers(store, discussion == null ? null : discussion.getGroupId()));
    }

    /** Whether {@link #pendingMember} is {@link PendingMember#REMOVED}. */
    public static boolean pendingMemberRemoved(IAgentGroupStore store, GroupConversation discussion) {
        return pendingMember(store, discussion) == PendingMember.REMOVED;
    }

    /**
     * As {@link #pendingMember(IAgentGroupStore, GroupConversation)}, for a
     * listing: each group's configuration is read once.
     */
    public static final class Lookup {
        private final IAgentGroupStore store;
        private final Map<String, Members> membersByGroup = new HashMap<>();

        public Lookup(IAgentGroupStore store) {
            this.store = store;
        }

        public PendingMember pendingMember(GroupConversation discussion) {
            String groupId = discussion == null ? null : discussion.getGroupId();
            if (groupId == null) {
                return GroupHumanMembers.pendingMember(discussion, currentMembers(store, null));
            }
            return GroupHumanMembers.pendingMember(discussion, membersByGroup.computeIfAbsent(groupId, id -> currentMembers(store, id)));
        }

        public boolean pendingMemberRemoved(GroupConversation discussion) {
            return pendingMember(discussion) == PendingMember.REMOVED;
        }
    }

    /**
     * A group's configured members: {@code members} is {@code null} when there is
     * none to read, and {@code unreadable} says that reading failed (as opposed to
     * the group not existing).
     */
    private record Members(List<GroupMember> members, boolean unreadable) {
    }

    private static PendingMember pendingMember(GroupConversation discussion, Members configured) {
        GroupConversation.PendingHumanInput pending = discussion == null ? null : discussion.getPendingHumanInput();
        if (pending == null || !isMemberTurn(pending)) {
            return PendingMember.MEMBER;
        }
        String memberId = pending.memberId();
        if (memberId != null && (isHumanMember(configured.members(), memberId) || isHumanMember(discussion.getDynamicMembers(), memberId))) {
            return PendingMember.MEMBER;
        }
        return configured.unreadable() ? PendingMember.UNCHECKED : PendingMember.REMOVED;
    }

    /**
     * Whether the pause waits on a member as such. A task-force task does although
     * it has no speaker position; without a detail, no position means an
     * escalation.
     */
    private static boolean isMemberTurn(GroupConversation.PendingHumanInput pending) {
        HumanRequestDetail detail = pending.detail();
        if (detail != null && (detail.isTask() || detail.isTieBreak())) {
            return detail.isTask();
        }
        return pending.speakerIdx() >= 0;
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

    private static Members currentMembers(IAgentGroupStore store, String groupId) {
        if (store == null || groupId == null) {
            return new Members(null, false);
        }
        try {
            var current = store.getCurrentResourceId(groupId);
            if (current == null) {
                return new Members(null, false);
            }
            AgentGroupConfiguration group = store.read(groupId, current.getVersion());
            return new Members(group == null ? null : group.getMembers(), false);
        } catch (ResourceNotFoundException e) {
            return new Members(null, false);
        } catch (Exception e) {
            LOGGER.warnf("Could not read group %s to check its members: %s", sanitize(groupId), e.getMessage());
            return new Members(null, true);
        }
    }
}
