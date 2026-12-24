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
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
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
        if (groupConversationId == null || groupConversationId.isBlank() || groupConversations == null
                || !groupConversations.isResolvable()) {
            return Optional.empty();
        }
        try {
            GroupConversation discussion = groupConversations.get().read(groupConversationId);
            if (discussion == null) {
                return Optional.empty();
            }
            Roster roster = roster(groupConversationId, discussion);
            return Optional.of(new GroupFacts(discussion.getUserId(), spaceOf(discussion.getGroupId()).orElse(null), roster.humans(),
                    discussion.isRequiresGroupLease(), roster.unreadable()));
        } catch (Exception e) {
            LOGGER.debugf("Could not read a group discussion for the team library check: %s", e.getClass().getSimpleName());
            return Optional.empty();
        }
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

    private record Roster(List<String> humans, boolean unreadable) {
    }

    /**
     * Every HUMAN member of the discussion: those its group configuration declares
     * (the principal ids in {@code agentId}), as it is stored now and as the
     * running discussion was started with, those recruited into it at runtime, and
     * those recorded as having been asked for a turn. A configuration that cannot
     * be read marks the roster unreadable: the discussion is then treated as having
     * a member outside the team.
     */
    private Roster roster(String groupConversationId, GroupConversation discussion) {
        Set<String> humans = new LinkedHashSet<>();
        boolean unreadable = false;
        try {
            AgentGroupConfiguration config = null;
            if (groups != null && groups.isResolvable() && discussion.getGroupId() != null) {
                IAgentGroupStore store = groups.get();
                var current = store.getCurrentResourceId(discussion.getGroupId());
                config = current == null ? null : store.read(current.getId(), current.getVersion());
            }
            if (config == null) {
                unreadable = true;
            } else {
                addHumans(humans, config.getMembers());
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not read a group configuration for the team library check: %s", e.getClass().getSimpleName());
            unreadable = true;
        }
        addJoined(humans, discussion);
        // The running discussion knows of a member who joined since it was stored, and
        // of one it was started with who was taken out of the configuration since.
        if (liveDiscussions != null && liveDiscussions.isResolvable()) {
            liveDiscussions.get().get(groupConversationId).ifPresent(running -> {
                addJoined(humans, running);
                if (running.getGoverningConfig() != null) {
                    addHumans(humans, running.getGoverningConfig().getMembers());
                }
            });
        }
        return new Roster(new ArrayList<>(humans), unreadable);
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
