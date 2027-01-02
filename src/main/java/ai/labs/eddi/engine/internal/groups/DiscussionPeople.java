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
import ai.labs.eddi.configs.groups.validation.GroupGapsValidation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The people a group discussion can show a file to, and the one rule about them
 * that {@code shareWithGroup}, {@code delegateToGroup} and
 * {@code documentSplit} apply: a file reaches a discussion with people only
 * when each of them is its owner.
 * <p>
 * The people are the HUMAN members of the group and of its nested groups, those
 * the group may ask without their being members
 * ({@link GroupGapsValidation#peopleWhoMayBeAsked}: the facilitator's
 * {@code escalateTo} and whoever decides a tie), those added while the
 * discussion runs, the one it waits for, and those it has recorded
 * ({@link GroupConversation#getHumanMemberIds()}): somebody taken out of the
 * group since has still taken part. A nested group that cannot be read leaves
 * the list incomplete, and then no file that needs the rule passes.
 *
 * @since 6.8.0
 */
public final class DiscussionPeople {

    private static final Logger LOGGER = Logger.getLogger(DiscussionPeople.class);

    private static final int MAX_NESTING = 8;

    /**
     * A person the discussion reaches. The name is set for a member of the
     * discussion's own group only: who is in a nested group, or may be asked, is
     * not for every reader of a refusal.
     */
    public record Person(String principalId, String displayName) {
    }

    /** The answer for one file, with the text a model may read. */
    public enum Verdict {
        ALLOWED(null), PEOPLE_UNKNOWN("the people in this group cannot be determined just now"), OWNER_UNKNOWN(
                "the owner of this file cannot be determined, and the discussion includes or may ask a person"), TEAM_FILE(
                        "this is a team file, and the team membership of the people in this discussion cannot be verified"), NOT_THE_OWNER(
                                "the discussion includes or may ask a person who is not this file's owner");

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
    /** The group's configuration, for a vote that names no decider; may be null. */
    private final AgentGroupConfiguration group;
    private boolean complete;

    private DiscussionPeople(AgentGroupConfiguration group, boolean complete) {
        this.group = group;
        this.complete = complete;
    }

    /** Nobody can tell who is in the group. */
    public static DiscussionPeople unknown() {
        return new DiscussionPeople(null, false);
    }

    /**
     * The people of {@code group} and its nested groups, for a discussion of its
     * own: a root one or a delegated one.
     */
    public static DiscussionPeople of(AgentGroupConfiguration group, String groupId, GroupLookup nested) {
        return of(group, groupId, nested, false);
    }

    /**
     * The people of {@code group} and its nested groups.
     *
     * @param runsAsMembersTurn
     *            {@link GroupConversation#runsAsMembersTurn()} of the discussion
     */
    public static DiscussionPeople of(AgentGroupConfiguration group, String groupId, GroupLookup nested, boolean runsAsMembersTurn) {
        var people = new DiscussionPeople(group, true);
        people.complete = people.collect(group, groupId, nested, new HashSet<>(), 0, runsAsMembersTurn);
        return people;
    }

    /**
     * The people with these principal ids.
     *
     * @param complete
     *            whether nobody can be missing
     */
    public static DiscussionPeople of(Collection<String> principalIds, boolean complete) {
        var people = new DiscussionPeople(null, complete);
        people.addUnnamed(principalIds);
        return people;
    }

    /** Whether every group could be read, so that nobody is missing. */
    public boolean complete() {
        return complete;
    }

    /** The principal ids of these people. */
    public Set<String> principalIds() {
        return Collections.unmodifiableSet(people.keySet());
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

    private boolean collect(AgentGroupConfiguration config, String groupId, GroupLookup nested, Set<String> seen, int depth,
                            boolean runsAsMembersTurn) {
        if (!seen.add(groupId)) {
            return true;
        }
        if (config == null || depth > MAX_NESTING) {
            return false;
        }
        addHumans(config.getMembers(), depth == 0);
        addUnnamed(GroupGapsValidation.peopleWhoMayBeAsked(config, runsAsMembersTurn));
        boolean all = true;
        for (GroupMember member : config.getMembers() != null ? config.getMembers() : List.<GroupMember>of()) {
            if (member != null && member.memberType() == MemberType.GROUP) {
                all &= collect(nested != null ? nested.read(member.agentId()) : null, member.agentId(), nested, seen, depth + 1, true);
            }
        }
        return all;
    }

    /** These people and those of {@code other}. */
    public DiscussionPeople and(DiscussionPeople other) {
        var all = new DiscussionPeople(group, complete && other.complete);
        all.people.putAll(people);
        other.people.values().forEach(all::add);
        return all;
    }

    /**
     * These people and the ones {@code discussion} added, recorded or may still
     * ask: whoever decides a tie in the phases it stored to run on, which an edit
     * of the group does not change, and whoever it is waiting for.
     */
    public DiscussionPeople with(GroupConversation discussion) {
        var all = new DiscussionPeople(group, complete);
        all.people.putAll(people);
        if (discussion != null) {
            all.addHumans(discussion.getDynamicMembers(), true);
            all.addUnnamed(discussion.getHumanMemberIds());
            all.addUnnamed(GroupGapsValidation.tieDeciders(discussion.getRuntimePhases(),
                    discussion.getGoverningConfig() != null ? discussion.getGoverningConfig() : group));
            var pending = discussion.getPendingHumanInput();
            if (pending != null && pending.memberId() != null && !pending.memberId().isBlank()) {
                all.add(new Person(pending.memberId(), null));
            }
        }
        return all;
    }

    private void addHumans(List<GroupMember> members, boolean named) {
        if (members != null) {
            members.stream().filter(GroupHumanTasks::isHuman).forEach(m -> add(new Person(m.agentId(), named ? m.displayName() : null)));
        }
    }

    private void addUnnamed(Collection<String> principalIds) {
        if (principalIds != null) {
            principalIds.forEach(id -> add(new Person(id, null)));
        }
    }

    /** Somebody known twice keeps the name they have as a direct member. */
    private void add(Person person) {
        people.merge(person.principalId(), person, (known, same) -> known.displayName() != null ? known : same);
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
