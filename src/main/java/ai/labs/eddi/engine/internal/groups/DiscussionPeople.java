/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The people a group discussion can show a file to, and the one rule about them
 * that {@code shareWithGroup}, {@code delegateToGroup} and
 * {@code documentSplit} apply: a file reaches a discussion with HUMAN members
 * only when each of them is its owner.
 * <p>
 * The people are the HUMAN members of the group and of its nested groups, those
 * added while the discussion runs, and those the discussion has recorded
 * ({@link GroupConversation#getHumanMemberIds()}): somebody taken out of the
 * group since has still taken part. A nested group that cannot be read leaves
 * the list incomplete, and then no file that needs the rule passes.
 *
 * @since 6.8.0
 */
public final class DiscussionPeople {

    private static final Logger LOGGER = Logger.getLogger(DiscussionPeople.class);

    private static final int MAX_NESTING = 8;

    /** A HUMAN member; the name is null for one only the record knows. */
    public record Person(String principalId, String displayName) {
    }

    /** The answer for one file, with the text a model may read. */
    public enum Verdict {
        ALLOWED(null), PEOPLE_UNKNOWN("the people in this group cannot be determined just now"), OWNER_UNKNOWN(
                "the owner of this file cannot be determined, and the discussion includes a person"), TEAM_FILE(
                        "this is a team file, and the team membership of the people in this discussion cannot be verified"), NOT_THE_OWNER(
                                "the discussion includes a person who is not this file's owner");

        private final String text;

        Verdict(String text) {
            this.text = text;
        }

        public String text() {
            return text;
        }
    }

    /**
     * @param person
     *            who the file must not reach; null unless the verdict is about one
     */
    public record Ruling(Verdict verdict, Person person) {
    }

    /** Reads the file's owner; asked only when the rule needs it. */
    @FunctionalInterface
    public interface OwnerReader {
        OwnerRef read() throws AttachmentStoreException;
    }

    /** A group's current configuration, or null when it cannot be read. */
    @FunctionalInterface
    public interface GroupLookup {
        AgentGroupConfiguration read(String groupId);
    }

    private final Map<String, Person> people = new LinkedHashMap<>();
    private final boolean complete;

    private DiscussionPeople(boolean complete) {
        this.complete = complete;
    }

    /** Nobody can tell who is in the group. */
    public static DiscussionPeople unknown() {
        return new DiscussionPeople(false);
    }

    /** The people among {@code members}, which already names nested ones. */
    public static DiscussionPeople among(List<GroupMember> members) {
        var people = new DiscussionPeople(true);
        people.addHumans(members);
        return people;
    }

    /** The people of {@code group} and its nested groups. */
    public static DiscussionPeople of(AgentGroupConfiguration group, String groupId, GroupLookup nested) {
        List<GroupMember> roster = new ArrayList<>();
        var people = new DiscussionPeople(collect(group, groupId, nested, roster, new HashSet<>(), 0));
        people.addHumans(roster);
        return people;
    }

    /**
     * The members of {@code group} and of its nested groups, or null when one of
     * them cannot be read.
     */
    public static List<GroupMember> roster(AgentGroupConfiguration group, String groupId, GroupLookup nested) {
        List<GroupMember> roster = new ArrayList<>();
        return collect(group, groupId, nested, roster, new HashSet<>(), 0) ? roster : null;
    }

    /** Reads groups from {@code store}; a failure is logged and answers null. */
    public static GroupLookup lookup(IAgentGroupStore store) {
        return groupId -> {
            if (store == null || groupId == null) {
                return null;
            }
            try {
                var resourceId = store.getCurrentResourceId(groupId);
                return resourceId == null ? null : store.read(groupId, resourceId.getVersion());
            } catch (Exception e) {
                LOGGER.warnf("Could not read group '%s' to see who a file would reach: %s", sanitize(groupId), sanitize(e.getMessage()));
                return null;
            }
        };
    }

    private static boolean collect(AgentGroupConfiguration group, String groupId, GroupLookup nested, List<GroupMember> out, Set<String> seen,
                                   int depth) {
        if (group == null || depth > MAX_NESTING) {
            return false;
        }
        if (!seen.add(groupId) || group.getMembers() == null) {
            return true;
        }
        boolean complete = true;
        for (GroupMember member : group.getMembers()) {
            if (member == null) {
                continue;
            }
            out.add(member);
            if (member.memberType() == MemberType.GROUP) {
                complete &= collect(nested != null ? nested.read(member.agentId()) : null, member.agentId(), nested, out, seen, depth + 1);
            }
        }
        return complete;
    }

    /** These people and the ones {@code discussion} added or recorded. */
    public DiscussionPeople with(GroupConversation discussion) {
        var all = new DiscussionPeople(complete);
        all.people.putAll(people);
        if (discussion != null) {
            all.addHumans(discussion.getDynamicMembers());
            if (discussion.getHumanMemberIds() != null) {
                discussion.getHumanMemberIds().forEach(id -> all.people.putIfAbsent(id, new Person(id, null)));
            }
        }
        return all;
    }

    private void addHumans(List<GroupMember> members) {
        if (members != null) {
            members.stream().filter(GroupHumanTasks::isHuman)
                    .forEach(m -> people.putIfAbsent(m.agentId(), new Person(m.agentId(), m.displayName())));
        }
    }

    /** The rule for every file, one a conversation owns included. */
    public Ruling mayReceive(OwnerReader ownerReader) {
        return rule(ownerReader, false);
    }

    /**
     * The rule for library files only: a file owned by a conversation goes to the
     * discussion whoever is in it.
     */
    public Ruling mayReceiveLibraryFile(OwnerReader ownerReader) {
        return rule(ownerReader, true);
    }

    private Ruling rule(OwnerReader ownerReader, boolean libraryOnly) {
        if (complete && people.isEmpty()) {
            return new Ruling(Verdict.ALLOWED, null);
        }
        OwnerRef owner;
        try {
            owner = ownerReader != null ? ownerReader.read() : null;
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("The owner of a file could not be read: %s", e.getClass().getSimpleName());
            owner = null;
        }
        if (libraryOnly && owner != null && owner.scope() == OwnerScope.CONVERSATION) {
            return new Ruling(Verdict.ALLOWED, null);
        }
        if (!complete) {
            return new Ruling(Verdict.PEOPLE_UNKNOWN, null);
        }
        if (owner == null || owner.scope() == null) {
            return new Ruling(Verdict.OWNER_UNKNOWN, null);
        }
        if (owner.scope() == OwnerScope.TEAM) {
            return new Ruling(Verdict.TEAM_FILE, people.values().iterator().next());
        }
        for (Person person : people.values()) {
            if (person.principalId() == null || !person.principalId().equals(owner.ownerUserId())) {
                return new Ruling(Verdict.NOT_THE_OWNER, person);
            }
        }
        return new Ruling(Verdict.ALLOWED, null);
    }
}
