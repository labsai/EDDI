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
import ai.labs.eddi.configs.groups.validation.GroupGapsValidation;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople;
import ai.labs.eddi.engine.internal.groups.GroupAttachmentBinder;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.spaces.Subjects;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;

/**
 * What the library tools need to know, beyond configuration and memory, to
 * decide a turn's team libraries ({@link TeamLibraryTurn}): whether team
 * libraries exist, which space a resource is filed in, the discussion of a
 * group member turn, and who is calling.
 * <p>
 * Every lookup fails closed: a descriptor or a discussion that cannot be read
 * yields "not filed" / an unverifiable discussion, never an admission.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamLibraryEnvironment {

    private static final Logger LOGGER = Logger.getLogger(TeamLibraryEnvironment.class);

    private final Instance<TeamLibrarySettingsService> settings;
    private final Instance<IDocumentDescriptorStore> descriptors;
    private final Instance<IGroupConversationStore> groupConversations;
    private final Instance<IAgentGroupStore> groups;
    private final Instance<CallerIdentityContext> identities;

    /**
     * CDI: the discussions running on this node. Without it no run is a cadence's.
     */
    @Inject
    Instance<LiveDiscussionRegistry> liveDiscussions;

    @Inject
    public TeamLibraryEnvironment(Instance<TeamLibrarySettingsService> settings, Instance<IDocumentDescriptorStore> descriptors,
            Instance<IGroupConversationStore> groupConversations, Instance<IAgentGroupStore> groups,
            Instance<CallerIdentityContext> identities) {
        this.settings = settings;
        this.descriptors = descriptors;
        this.groupConversations = groupConversations;
        this.groups = groups;
        this.identities = identities;
    }

    /** For tests: no CDI. Subclasses override what they need. */
    protected TeamLibraryEnvironment() {
        this(null, null, null, null, null);
    }

    /** Whether team libraries exist on this deployment. */
    public boolean enabled() {
        try {
            return settings != null && settings.isResolvable() && settings.get().enabled();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The space the resource's current descriptor is filed in. */
    public Optional<String> spaceOf(String resourceId) {
        if (resourceId == null || resourceId.isBlank() || descriptors == null || !descriptors.isResolvable()) {
            return Optional.empty();
        }
        try {
            DocumentDescriptor descriptor = descriptors.get().readCurrentDescriptor(resourceId);
            String space = descriptor == null ? null : descriptor.getSpaceId();
            return space == null || space.isBlank() ? Optional.empty() : Optional.of(space);
        } catch (Exception e) {
            LOGGER.debugf("Could not read a descriptor for the team library check: %s", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * The facts of a group member turn's discussion; empty when it cannot be read
     * (the caller then treats the discussion as unverifiable).
     */
    public Optional<GroupFacts> group(String groupConversationId) {
        return Optional.ofNullable(read(groupConversationId).facts());
    }

    /**
     * What a read found. Only {@link #FAILED} can come out differently a moment
     * later.
     */
    private enum Reading {
        COMPLETE,
        /** Something it needs is not there (any more). */
        MISSING,
        /** The store did not answer. */
        FAILED;

        static Reading of(Exception e) {
            return e instanceof IResourceStore.ResourceNotFoundException ? MISSING : FAILED;
        }

        Reading and(Reading other) {
            return compareTo(other) >= 0 ? this : other;
        }
    }

    /**
     * @param facts
     *            {@code null} when the discussion itself was not read
     */
    private record DiscussionReading(GroupFacts facts, Reading reading) {
    }

    private DiscussionReading read(String groupConversationId) {
        if (groupConversationId == null || groupConversationId.isBlank() || groupConversations == null
                || !groupConversations.isResolvable()) {
            return new DiscussionReading(null, Reading.MISSING);
        }
        try {
            GroupConversation discussion = groupConversations.get().read(groupConversationId);
            if (discussion == null) {
                return new DiscussionReading(null, Reading.MISSING);
            }
            Roster roster = roster(groupConversationId, discussion, false);
            return new DiscussionReading(new GroupFacts(discussion.getUserId(), spaceOf(discussion.getGroupId()).orElse(null), roster.humans(),
                    discussion.isRequiresGroupLease(), roster.unreadable()), roster.reading());
        } catch (Exception e) {
            LOGGER.debugf("Could not read a group discussion for the team library check: %s", e.getClass().getSimpleName());
            return new DiscussionReading(null, Reading.of(e));
        }
    }

    /**
     * The discussion another one's answer goes back to.
     *
     * @param facts
     *            who reads it, the people of nested groups included
     * @param files
     *            the files it holds, each as the part it was given
     */
    public record CallingDiscussion(GroupFacts facts, Set<AttachmentSelector> files) {
    }

    /**
     * Who reads {@code discussionId} and the discussions it was started from, for a
     * library file whose content comes back there; empty when it cannot be read.
     * Counts more people than {@link #group(String)}, which decides what a turn is
     * offered: those of the groups nested in each discussion's group as well. A
     * nested group that cannot be read makes the roster unreadable.
     */
    public Optional<CallingDiscussion> callingDiscussion(String discussionId) {
        if (discussionId == null || discussionId.isBlank() || groupConversations == null || !groupConversations.isResolvable()) {
            return Optional.empty();
        }
        try {
            GroupConversation discussion = groupConversations.get().read(discussionId);
            if (discussion == null) {
                return Optional.empty();
            }
            Roster roster = roster(discussionId, discussion, true);
            Set<AttachmentSelector> files = new LinkedHashSet<>(GroupAttachmentBinder.discussionFiles(discussion));
            // A file shared since the discussion was stored is known to the running one
            // only.
            running(discussionId).ifPresent(live -> files.addAll(GroupAttachmentBinder.discussionFiles(live)));
            return Optional.of(new CallingDiscussion(
                    new GroupFacts(discussion.getUserId(), null, roster.humans(), false, roster.unreadable()), files));
        } catch (Exception e) {
            LOGGER.debugf("Could not read the discussion an answer goes back to: %s", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private Optional<GroupConversation> running(String discussionId) {
        return liveDiscussions != null && liveDiscussions.isResolvable() ? liveDiscussions.get().get(discussionId) : Optional.empty();
    }

    /**
     * As {@link #group(String)}, for the member turn that asks: whether the
     * discussion is a cadence run, and whose library that run may read, come from
     * the running discussion alone ({@link #cadenceRunOf}). The stored document
     * does not say it: the mark is first written when the run pauses or ends, and
     * it stays after the run. The turn must also be one the group engine started
     * ({@code IConversationMemory#getDiscussionTurnOf()}): a rerun, or a resume
     * somebody asked for, is that person's turn, not the run's.
     */
    public Optional<GroupFacts> group(String groupConversationId, IConversationMemory memory) {
        Optional<GroupConversation> run = groupConversationId != null && groupConversationId.equals(memory.getDiscussionTurnOf())
                ? cadenceRunOf(groupConversationId, memory.getConversationId())
                : Optional.empty();
        return group(groupConversationId).map(facts -> new GroupFacts(facts.starterUserId(), facts.groupSpaceId(), facts.humanMemberIds(),
                run.isPresent(), facts.rosterUnreadable(), run.map(GroupConversation::getCadenceLibrarySpace).orElse(null)));
    }

    /**
     * The facts of the discussion whose participants read what this turn produces
     * ({@link DiscussionAudience#idOf(IConversationMemory)}): the discussion the
     * turn is a member's turn of, or the one its work was handed over from. Empty
     * for a turn with no such discussion; {@link GroupFacts#unreadable()} when
     * there is one that cannot be read.
     */
    public Optional<GroupFacts> audience(IConversationMemory memory) {
        return audience(DiscussionAudience.idOf(memory), memory);
    }

    /**
     * As {@link #audience(IConversationMemory)}, for a discussion id the caller
     * already resolved; {@code null} or blank is no discussion.
     */
    public Optional<GroupFacts> audience(String discussionId, IConversationMemory memory) {
        if (discussionId == null || discussionId.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(group(discussionId, memory).orElse(GroupFacts.unreadable()));
    }

    /**
     * Whether somebody other than the discussion's starter reads it: a HUMAN member
     * who is not the starter, somebody else the group names to break a tie or to
     * answer a facilitator's escalation, or a roster that cannot be read. What such
     * a turn produces is not for the starter alone, so nothing that is the
     * starter's own may go into it.
     */
    public static boolean sharedWithOtherHumans(GroupFacts group) {
        return group != null && (group.rosterUnreadable() || hasOtherHumans(group));
    }

    private static boolean hasOtherHumans(GroupFacts group) {
        return group.humanMemberIds() != null && group.humanMemberIds().stream().anyMatch(id -> id == null || !id.equals(group.starterUserId()));
    }

    /**
     * Whether what this turn produces is read by somebody other than the user of
     * its conversation, as the turn recorded it when it started
     * ({@link DiscussionAudience#markedShared}); a turn that recorded nothing is
     * judged now ({@link #sharedNow}). What a turn is <em>offered</em> is decided
     * by this.
     *
     * @param environment
     *            {@code null} when none is wired: a turn with a discussion then
     *            counts as shared
     */
    public static boolean sharedAtStart(TeamLibraryEnvironment environment, IConversationMemory memory) {
        Boolean marked = DiscussionAudience.markedShared(memory);
        return marked != null ? marked : sharedNow(environment, memory);
    }

    /**
     * As {@link #sharedAtStart}, read from the discussion as it is now: a person
     * can join while a turn runs, so whatever acts on somebody's own data asks this
     * when it runs.
     */
    public static boolean sharedNow(TeamLibraryEnvironment environment, IConversationMemory memory) {
        String discussionId = DiscussionAudience.idOf(memory);
        if (discussionId == null) {
            return false;
        }
        return environment == null || environment.audience(discussionId, memory).map(TeamLibraryEnvironment::sharedWithOtherHumans).orElse(true);
    }

    /**
     * The ids of the discussion {@code discussionId} and of every discussion it was
     * started from, as far as they can be read ({@link #MAX_ORIGIN_HOPS} at most).
     * Empty for {@code null} or blank.
     */
    public Set<String> discussionChain(String discussionId) {
        Set<String> chain = new LinkedHashSet<>();
        String id = discussionId;
        while (id != null && !id.isBlank() && chain.size() <= MAX_ORIGIN_HOPS && chain.add(id)) {
            String next = null;
            try {
                GroupConversation discussion = groupConversations != null && groupConversations.isResolvable()
                        ? groupConversations.get().read(id)
                        : null;
                next = discussion == null ? null : discussion.getOriginGroupConversationId();
            } catch (Exception e) {
                LOGGER.debugf("Could not read a discussion of the chain: %s", e.getClass().getSimpleName());
            }
            id = next;
        }
        return chain;
    }

    /**
     * Whether somebody other than its starter reads the discussion
     * {@code discussionId}; one that cannot be read counts as shared, {@code null}
     * or blank is no discussion.
     */
    public boolean isShared(String discussionId) {
        if (discussionId == null || discussionId.isBlank()) {
            return false;
        }
        return group(discussionId).map(TeamLibraryEnvironment::sharedWithOtherHumans).orElse(true);
    }

    /**
     * As {@link #isShared(String)}, for a caller that may have no environment to
     * ask: a discussion then counts as shared.
     */
    public static boolean isShared(Instance<TeamLibraryEnvironment> environment, String discussionId) {
        if (discussionId == null || discussionId.isBlank()) {
            return false;
        }
        return environment == null || !environment.isResolvable() || environment.get().isShared(discussionId);
    }

    /** Who reads a discussion besides its starter. */
    public enum Readers {
        STARTER_ONLY,
        /**
         * Somebody else does, or nobody can say any more: the discussion, or something
         * its participants are read from, is gone.
         */
        OTHERS,
        /** A store did not answer; asking again later may tell. */
        UNKNOWN
    }

    /**
     * As {@link #isShared(Instance, String)}, for a caller that can ask again: only
     * a read that failed is told apart, everything else that counts as shared is
     * {@link Readers#OTHERS}.
     */
    public static Readers readersOf(Instance<TeamLibraryEnvironment> environment, String discussionId) {
        if (discussionId == null || discussionId.isBlank()) {
            return Readers.STARTER_ONLY;
        }
        return environment == null || !environment.isResolvable() ? Readers.OTHERS : environment.get().readersOf(discussionId);
    }

    /** As {@link #readersOf(Instance, String)}. */
    public Readers readersOf(String discussionId) {
        if (discussionId == null || discussionId.isBlank()) {
            return Readers.STARTER_ONLY;
        }
        DiscussionReading read = read(discussionId);
        if (read.facts() != null) {
            if (hasOtherHumans(read.facts())) {
                return Readers.OTHERS;
            }
            if (!read.facts().rosterUnreadable()) {
                return Readers.STARTER_ONLY;
            }
        }
        return read.reading() == Reading.FAILED ? Readers.UNKNOWN : Readers.OTHERS;
    }

    /**
     * Whether a credential that is a person's own (a linked account, a credential
     * or token that came with their request) must not be used for this turn: it
     * answers into a discussion other people take part in, so what others wrote
     * steers the call and they read its result. True when the turn recorded that at
     * its start, and when it is so now, since a person can join while the turn
     * runs. Never for a turn with no discussion.
     */
    public static boolean refusesPersonalCredentials(Instance<TeamLibraryEnvironment> environment, ResolutionPrincipal principal) {
        return principal != null && (principal.sharedDiscussion() || isShared(environment, principal.discussionId()));
    }

    /**
     * Whether {@code memberConversationId} is a member's conversation in a standing
     * team's run that is going on now. Such a conversation has no library user,
     * whoever its stored user is and however they were verified: it may only be
     * offered what the run itself may read.
     */
    public boolean isCadenceMember(String groupConversationId, String memberConversationId) {
        return cadenceRunOf(groupConversationId, memberConversationId).isPresent();
    }

    /**
     * The team whose library a cadence of {@code groupId} would read: the one the
     * group is filed in. Empty when team libraries are off or the group is filed in
     * no team's space.
     */
    public Optional<TeamSpace> cadenceTeam(String groupId) {
        return enabled() ? spaceOf(groupId).filter(space -> space.startsWith(Subjects.TEAM_PREFIX)).flatMap(TeamSpace::parse) : Optional.empty();
    }

    /**
     * The standing team's scheduled run {@code memberConversationId} belongs to.
     * Such a run reads the team's library without anybody's token, so the fact
     * comes only from what the engine itself keeps, never from the discussion id
     * alone, which reaches a turn as a context value: the discussion is
     * <b>running</b> on this node, the conversation is one the engine started for
     * one of its members ({@link LiveDiscussionRegistry#getForMember}), and it is a
     * cadence's run ({@link LiveDiscussionRegistry#isCadenceRun}).
     */
    protected Optional<GroupConversation> cadenceRunOf(String groupConversationId, String memberConversationId) {
        if (liveDiscussions == null || !liveDiscussions.isResolvable()) {
            return Optional.empty();
        }
        return liveDiscussions.get().getForMember(groupConversationId, memberConversationId).filter(LiveDiscussionRegistry::isCadenceRun);
    }

    private record Roster(List<String> humans, Reading reading) {

        boolean unreadable() {
            return reading != Reading.COMPLETE;
        }
    }

    /**
     * How many discussions up the roster follows
     * {@code GroupConversation#getOriginGroupConversationId()}. Discussions nest
     * and delegate only a few levels deep; a longer chain, or one that returns to
     * itself, is not followed and makes the roster unreadable.
     */
    static final int MAX_ORIGIN_HOPS = 8;

    /**
     * Every HUMAN who reads what the discussion produces: its own HUMAN members —
     * those its group configuration declares (the principal ids in
     * {@code agentId}), as it is stored now and as the running discussion was
     * started with, those recruited into it at runtime, and those recorded as
     * having been asked for a turn —, the people that configuration names to be
     * asked without being members ({@link GroupGapsValidation#peopleWhoMayBeAsked})
     * and, for a discussion started from another one (a nested sub-group, a
     * delegation), the same of every discussion up that chain together with its
     * starter, since the result goes back there. A configuration or a discussion up
     * the chain that cannot be read marks the roster unreadable: the discussion is
     * then treated as having a member outside the team.
     *
     * @param nested
     *            also count the people of the groups nested in each configuration
     */
    private Roster roster(String groupConversationId, GroupConversation discussion, boolean nested) {
        Set<String> humans = new LinkedHashSet<>();
        Reading reading = addHumansOf(humans, groupConversationId, discussion, nested);
        Set<String> seen = new LinkedHashSet<>();
        seen.add(groupConversationId);
        String originId = discussion.getOriginGroupConversationId();
        for (int hop = 0; originId != null; hop++) {
            if (hop >= MAX_ORIGIN_HOPS || !seen.add(originId)) {
                reading = reading.and(Reading.MISSING);
                break;
            }
            GroupConversation origin = null;
            Reading ofOrigin = Reading.MISSING;
            try {
                origin = groupConversations.get().read(originId);
            } catch (Exception e) {
                LOGGER.debugf("Could not read the discussion a discussion was started from: %s", e.getClass().getSimpleName());
                ofOrigin = Reading.of(e);
            }
            if (origin == null) {
                reading = reading.and(ofOrigin);
                break;
            }
            reading = reading.and(addHumansOf(humans, originId, origin, nested));
            // Its starter reads its transcript: somebody else than this discussion's
            // starter is one more reader.
            if (origin.getUserId() != null && !origin.getUserId().isBlank()) {
                humans.add(origin.getUserId());
            }
            originId = origin.getOriginGroupConversationId();
        }
        return new Roster(new ArrayList<>(humans), reading);
    }

    /**
     * Adds the people who read one discussion besides its starter to
     * {@code humans}.
     *
     * @return how its group configuration was read, and with {@code nested} those
     *         of its nested groups
     */
    private Reading addHumansOf(Set<String> humans, String groupConversationId, GroupConversation discussion, boolean nested) {
        Reading reading = Reading.COMPLETE;
        AgentGroupConfiguration config = null;
        try {
            if (groups != null && groups.isResolvable() && discussion.getGroupId() != null) {
                IAgentGroupStore store = groups.get();
                var current = store.getCurrentResourceId(discussion.getGroupId());
                config = current == null ? null : store.read(current.getId(), current.getVersion());
            }
            if (config == null) {
                reading = Reading.MISSING;
            } else {
                addConfigured(humans, config, discussion);
                reading = nested ? addNested(humans, config, discussion) : reading;
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not read a group configuration for the team library check: %s", e.getClass().getSimpleName());
            reading = Reading.of(e);
        }
        addJoined(humans, discussion);
        addAskedByTheDiscussion(humans, discussion, config);
        // The running discussion knows of a member who joined since it was stored, and
        // of one it was started with who was taken out of the configuration since.
        GroupConversation running = running(groupConversationId).orElse(null);
        if (running != null) {
            AgentGroupConfiguration governing = running.getGoverningConfig();
            addJoined(humans, running);
            addAskedByTheDiscussion(humans, running, governing != null ? governing : config);
            if (governing != null) {
                addConfigured(humans, governing, running);
                reading = nested ? reading.and(addNested(humans, governing, running)) : reading;
            }
        }
        return reading;
    }

    /**
     * The people of the groups nested in {@code config}, by the rule every other
     * check of a group's people uses.
     */
    private Reading addNested(Set<String> humans, AgentGroupConfiguration config, GroupConversation discussion) {
        DiscussionPeople people = DiscussionPeople.of(config, discussion.getGroupId(), DiscussionPeople.lookup(groups.get()),
                discussion.runsAsMembersTurn());
        humans.addAll(people.principalIds());
        return people.complete() ? Reading.COMPLETE : Reading.MISSING;
    }

    /**
     * The HUMAN members a configuration declares, and the people it names who may
     * be asked about the discussion without being members.
     */
    private static void addConfigured(Set<String> humans, AgentGroupConfiguration config, GroupConversation discussion) {
        addHumans(humans, config.getMembers());
        humans.addAll(GroupGapsValidation.peopleWhoMayBeAsked(config, discussion));
    }

    /**
     * The people the discussion itself may still ask, whatever its group says by
     * now: whoever decides a tie in the phases it stored to run on, and whoever it
     * is waiting for.
     */
    private static void addAskedByTheDiscussion(Set<String> humans, GroupConversation discussion, AgentGroupConfiguration config) {
        humans.addAll(GroupGapsValidation.tieDeciders(discussion.getRuntimePhases(), config));
        var pending = discussion.getPendingHumanInput();
        if (pending != null && pending.memberId() != null && !pending.memberId().isBlank()) {
            humans.add(pending.memberId());
        }
    }

    private static void addJoined(Set<String> humans, GroupConversation discussion) {
        addHumans(humans, discussion.getDynamicMembers());
        if (discussion.getHumanMemberIds() != null) {
            humans.addAll(discussion.getHumanMemberIds());
        }
    }

    private static void addHumans(Set<String> humans, List<GroupMember> members) {
        if (members == null) {
            return;
        }
        for (GroupMember member : members) {
            if (member != null && member.memberType() == MemberType.HUMAN) {
                humans.add(member.agentId());
            }
        }
    }

    /**
     * Whether the space {@code spaceId} is known to be gone, or nobody can tell
     * ({@link TeamLibrarySettingsService#orphaned}): its documents are then for
     * administrators only.
     */
    public boolean orphaned(String spaceId) {
        Optional<TeamSpace> team = TeamSpace.parse(spaceId);
        return team.isPresent() && (settings == null || !settings.isResolvable() || settings.get().orphaned(team.get()));
    }

    /** The identity bound to this thread, or {@code null}. */
    public CallerIdentity identity() {
        return identities != null && identities.isResolvable() ? identities.get().current() : null;
    }

    /**
     * Whether an approver is bound — the turn resumes after an approval, and the
     * identity is not the user's own.
     */
    public boolean approverBound() {
        return identities != null && identities.isResolvable() && identities.get().approver() != null;
    }

    /**
     * Whether the identity bound is the conversation user's own, with no approver
     * bound: only then does the token say which teams the user is in <em>now</em>.
     */
    public boolean isUsersOwnTurn(IConversationMemory memory) {
        CallerIdentity identity = identity();
        return !approverBound() && identity != null && identity.userId() != null && Objects.equals(identity.userId(), memory.getUserId());
    }

    /**
     * Whether the conversation's user is a member of {@code team} <em>now</em>, by
     * the token bound to this thread. An approval by somebody else, or one that
     * arrived without the user's token, leaves nothing to read: {@code false}. What
     * every add to a team library needs when it runs.
     */
    public boolean isCurrentMember(IConversationMemory memory, TeamSpace team) {
        return isUsersOwnTurn(memory) && TeamSpace.memberTeamFor(identity().teamSubjects(), team.ownerKey()).isPresent();
    }

    /**
     * The space ids of {@code candidates} the conversation's user is a member of.
     * On the user's own turn from the current token's team subjects, kept on the
     * current step under {@code snapshotKey}; on any other turn, the snapshot the
     * user's turn wrote, which may be out of date: it only keeps a tool offered
     * across an approval pause and never admits an add ({@link #isCurrentMember}).
     * Never the directory, and never an approver's teams.
     *
     * @param snapshotKey
     *            the step-data key of the snapshot; each caller keeps its own,
     *            since each snapshots its own candidates
     */
    public List<String> memberSpaceIds(List<TeamSpace> candidates, IConversationMemory memory, String snapshotKey) {
        IWritableConversationStep step = memory.getCurrentStep();
        if (isUsersOwnTurn(memory)) {
            CallerIdentity identity = identity();
            Set<String> members = new LinkedHashSet<>();
            for (TeamSpace team : candidates) {
                if (TeamSpace.memberTeamFor(identity.teamSubjects(), team.ownerKey()).isPresent()) {
                    members.add(team.spaceId());
                }
            }
            List<String> snapshot = List.copyOf(members);
            if (step != null) {
                Data<List<String>> data = new Data<>(snapshotKey, snapshot);
                data.setPublic(false);
                step.storeData(data);
            }
            return snapshot;
        }
        if (step == null) {
            return List.of();
        }
        IData<List<String>> stored = step.getData(snapshotKey);
        if (stored == null || stored.getResult() == null) {
            return List.of();
        }
        List<String> members = new ArrayList<>();
        for (Object value : stored.getResult()) {
            if (value instanceof String s) {
                members.add(s);
            }
        }
        return members;
    }
}
