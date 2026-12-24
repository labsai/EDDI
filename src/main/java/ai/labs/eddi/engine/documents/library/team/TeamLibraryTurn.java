/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.documents.library.LibraryAccessCheck;
import ai.labs.eddi.engine.documents.library.team.TeamAdmission.Action;
import ai.labs.eddi.engine.documents.library.team.TeamAdmission.Situation;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The team libraries one turn of one conversation may use, and how: decided
 * once, when the library tools are assembled, from facts the provider
 * collected. Pure: nothing here reads a token, a store or the directory.
 * <p>
 * A team is a <b>candidate</b> when the agent's {@code library.teams} names it,
 * or when the agent is filed in its space. A candidate is <b>readable</b> when
 * {@link TeamAdmission#admit} admits the conversation and
 * {@link TeamAdmission#agentMay} lets the agent read; <b>addable</b> when, on
 * top, the agent's {@code library.teams} names it, the agent offers the
 * {@code team} scope, and the conversation is a 1:1 conversation — only there
 * can the user's own confirmation be asked for (a group member's turn never
 * pauses for a human, D§12.2 / WP-0.2).
 *
 * @since 6.8.0
 */
public final class TeamLibraryTurn {

    /**
     * Step-data key of the turn's membership snapshot: the space ids of the
     * candidate teams the conversation's user is a member of, by the token of the
     * request that started the turn. Written on the user's own turn only, and read
     * back when the turn resumes without that token, only to keep
     * {@code addToTeamLibrary} offered. It never admits a listing, an opening or an
     * add: the user may have left the team since.
     */
    public static final String KEY_MEMBERSHIP = "documents:library:teamMembership";

    /** One team the turn may use. */
    public record Team(TeamSpace space, boolean readable, boolean addable) {
    }

    /**
     * The discussion a group member turn belongs to.
     *
     * @param starterUserId
     *            who started the discussion
     * @param groupSpaceId
     *            the space the group configuration is filed in, or {@code null}
     * @param humanMemberIds
     *            the HUMAN members' user ids; {@code null} counts as none
     * @param cadenceRun
     *            whether the discussion is a standing team's cadence run
     * @param rosterUnreadable
     *            whether the roster could not be read in full; the discussion then
     *            counts as having a member outside the team, whatever the ids
     * @param cadenceLibrarySpaceId
     *            the team space a cadence run's creator was found to belong to when
     *            the run was started; {@code null} for any other discussion, and
     *            for a run whose creator belongs to none
     */
    public record GroupFacts(String starterUserId, String groupSpaceId, List<String> humanMemberIds, boolean cadenceRun,
            boolean rosterUnreadable, String cadenceLibrarySpaceId) {

        /** A discussion no cadence's creator opens a library to. */
        public GroupFacts(String starterUserId, String groupSpaceId, List<String> humanMemberIds, boolean cadenceRun,
                boolean rosterUnreadable) {
            this(starterUserId, groupSpaceId, humanMemberIds, cadenceRun, rosterUnreadable, null);
        }

        /** A discussion whose roster was read in full. */
        public GroupFacts(String starterUserId, String groupSpaceId, List<String> humanMemberIds, boolean cadenceRun) {
            this(starterUserId, groupSpaceId, humanMemberIds, cadenceRun, false);
        }

        /** A discussion that could not be read at all. */
        public static GroupFacts unreadable() {
            return new GroupFacts(null, null, List.of(), false, true);
        }
    }

    /**
     * What the provider knows about the turn.
     *
     * @param teamLibraryEnabled
     *            whether team libraries exist on this deployment (workspaces
     *            enforced and {@code eddi.documents.team-library.enabled})
     * @param teamScopeOffered
     *            whether the agent's {@code library.scopes} offers {@code team} and
     *            the operator allows it
     * @param configuredTeams
     *            the agent's effective {@code library.teams}, as written
     * @param agentSpaceId
     *            the space the agent is filed in, or {@code null}
     * @param userId
     *            the conversation's user
     * @param provenance
     *            the conversation's identity provenance
     * @param memberSpaceIds
     *            the space ids of the teams the user is a member of, by the current
     *            token; never the directory
     * @param group
     *            the discussion of a group member turn; {@code null} for a 1:1
     *            conversation
     */
    public record Facts(boolean teamLibraryEnabled, boolean teamScopeOffered, List<String> configuredTeams, String agentSpaceId,
            String userId, Provenance provenance, Collection<String> memberSpaceIds, GroupFacts group) {
    }

    private static final TeamLibraryTurn NONE = new TeamLibraryTurn(List.of());

    private final List<Team> teams;

    private TeamLibraryTurn(List<Team> teams) {
        this.teams = List.copyOf(teams);
    }

    /** No team library this turn. */
    public static TeamLibraryTurn none() {
        return NONE;
    }

    /**
     * The candidate teams of {@code configuredTeams} and the agent's own space, in
     * that order, each once.
     */
    public static List<TeamSpace> candidates(List<String> configuredTeams, String agentSpaceId) {
        Map<String, TeamSpace> byKey = new LinkedHashMap<>();
        if (configuredTeams != null) {
            for (String configured : configuredTeams) {
                TeamSpace.parse(configured).ifPresent(team -> byKey.putIfAbsent(team.ownerKey(), team));
            }
        }
        agentTeam(agentSpaceId).ifPresent(team -> byKey.putIfAbsent(team.ownerKey(), team));
        return List.copyOf(byKey.values());
    }

    private static Optional<TeamSpace> agentTeam(String agentSpaceId) {
        if (agentSpaceId == null || !agentSpaceId.startsWith("team:")) {
            return Optional.empty();
        }
        return TeamSpace.parse(agentSpaceId);
    }

    /** The turn's teams, decided from {@code facts}. */
    public static TeamLibraryTurn of(Facts facts) {
        if (facts == null || !facts.teamLibraryEnabled()) {
            return NONE;
        }
        List<Team> decided = new ArrayList<>();
        Optional<TeamSpace> agentTeam = agentTeam(facts.agentSpaceId());
        List<TeamSpace> named = candidates(facts.configuredTeams(), null);
        // The user as LibraryAccessCheck sees them: verified or not, in the teams
        // given.
        // Never an administrator here - inside a conversation an administrator is a
        // user
        // like any other.
        CallerSpaces caller = CallerSpaces.of(facts.userId(), groupPaths(facts.memberSpaceIds()));
        for (TeamSpace team : candidates(facts.configuredTeams(), facts.agentSpaceId())) {
            boolean agentNames = named.stream().anyMatch(t -> t.ownerKey().equals(team.ownerKey()));
            boolean agentFiled = agentTeam.isPresent() && agentTeam.get().ownerKey().equals(team.ownerKey());
            AccessLevel level = LibraryAccessCheck.levelForTeam(caller, facts.provenance(), false, team.ownerKey());
            boolean member = LibraryAccessCheck.allows(level, AccessLevel.VIEW);
            Situation situation = situation(facts, team, member);
            boolean readable = TeamAdmission.admit(situation).admitted() && TeamAdmission.agentMay(Action.READ, agentNames, agentFiled);
            boolean addable = readable && facts.group() == null && facts.teamScopeOffered() && LibraryAccessCheck.allows(level, AccessLevel.EDIT)
                    && TeamAdmission.agentMay(Action.ADD, agentNames, agentFiled);
            if (readable) {
                decided.add(new Team(team, true, addable));
            }
        }
        return decided.isEmpty() ? NONE : new TeamLibraryTurn(decided);
    }

    private static Set<String> groupPaths(Collection<String> spaceIds) {
        Set<String> paths = new LinkedHashSet<>();
        if (spaceIds != null) {
            for (String spaceId : spaceIds) {
                TeamSpace.parse(spaceId).ifPresent(team -> paths.add(team.path()));
            }
        }
        return paths;
    }

    private static Situation situation(Facts facts, TeamSpace team, boolean member) {
        GroupFacts group = facts.group();
        if (group == null) {
            return Situation.oneToOne(facts.provenance(), member);
        }
        boolean filed = group.groupSpaceId() != null
                && TeamSpace.parse(group.groupSpaceId()).map(s -> s.ownerKey().equals(team.ownerKey())).orElse(false);
        // A HUMAN member other than the starter cannot be verified (we hold no token of
        // theirs): outside the team, fail closed.
        boolean outside = group.rosterUnreadable() || (group.humanMemberIds() != null
                && group.humanMemberIds().stream().anyMatch(id -> id == null || !id.equals(group.starterUserId())));
        if (group.cadenceRun()) {
            // A cadence run is started by a schedule, not by a token: only a standing
            // team filed in the space, and only for a creator the server knows to be in
            // that team, since the creator owns the run's transcript. A HUMAN member
            // is inside only when verified: the creator a cadence runs under is a stored
            // id, not a signed-in user.
            boolean unverified = group.humanMemberIds() != null && !group.humanMemberIds().isEmpty()
                    && !(member && group.humanMemberIds().stream().allMatch(id -> id != null && id.equals(facts.userId())));
            boolean creatorInTeam = group.cadenceLibrarySpaceId() != null
                    && TeamSpace.parse(group.cadenceLibrarySpaceId()).map(s -> s.ownerKey().equals(team.ownerKey())).orElse(false);
            return Situation.tokenless(true, creatorInTeam, filed, outside || unverified);
        }
        boolean starterIsUser = group.starterUserId() != null && group.starterUserId().equals(facts.userId());
        return Situation.groupDiscussion(facts.provenance(), starterIsUser && member, filed, outside);
    }

    /** Whether no team library is open to the turn. */
    public boolean isEmpty() {
        return teams.isEmpty();
    }

    /** The teams the turn may read. */
    public List<Team> readable() {
        return teams.stream().filter(Team::readable).toList();
    }

    /** The teams the turn may add to (with the user's confirmation). */
    public List<Team> addable() {
        return teams.stream().filter(Team::addable).toList();
    }

    /**
     * The team {@code text} names ({@code team:<path>} or the path), among the
     * turn's teams; empty when it names none of them.
     */
    public Optional<Team> find(String text) {
        Optional<TeamSpace> named = TeamSpace.parse(text);
        if (named.isEmpty()) {
            return Optional.empty();
        }
        String key = named.get().ownerKey();
        return teams.stream().filter(t -> t.space().ownerKey().equals(key)).findFirst();
    }
}
