/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.groups.model.HandoffPolicies.HandoffTarget;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.LibraryIdentity.LibraryUser;
import ai.labs.eddi.engine.documents.library.QualifiedName;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTools;
import ai.labs.eddi.modules.llm.tools.impl.TeamHandoffFiles;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Decides, for one turn of a 1:1 conversation, which handoff targets may take
 * files (WP-7.4) and builds the {@link TeamHandoffFiles} binding the
 * {@code handoff_to_team} tool carries.
 * <p>
 * <b>No second admission rule.</b> A target takes files exactly when this turn
 * could {@code addToTeamLibrary} the team its group is filed in: the effective
 * {@code documents.sharing.handoff} is on, and on top of it everything the
 * library tools require for a team add — the library on with
 * {@code promote: TOOL}, a verified user, team libraries enabled, the receiving
 * group filed in a team space, and {@link TeamLibraryTurn#addable()} for that
 * team (the user a verified member by the token of their own turn, the agent's
 * {@code library.teams} naming the team, the {@code team} scope offered and
 * allowed). Anything less yields a refusal per target, which the tool reports.
 * <p>
 * <b>What holds when the approved call runs</b> is the same as for
 * {@code addToTeamLibrary}: the user's <em>current</em> membership, which only
 * their own token shows (the step snapshot keeps the argument offered across
 * the pause and admits nothing), and the approval's pin — this conversation,
 * the receiving group, its team and exactly the files the user was shown
 * ({@link #fingerprint}).
 * <p>
 * Reads configuration, memory, the token and descriptors — never the attachment
 * store: the files are looked up only when a call names them.
 *
 * @since 6.8.0
 */
final class HandoffFileSupport {

    private static final Logger LOGGER = Logger.getLogger(HandoffFileSupport.class);

    /**
     * Step-data key of the turn's membership snapshot for handoff files: written on
     * the user's own turn, read back when the turn resumes without the user's
     * token, only so that the approved call finds its argument and is told why it
     * cannot run. Its own key — the library tools snapshot theirs, and run later in
     * the same turn.
     */
    static final String KEY_MEMBERSHIP = "documents:handoff:teamMembership";

    private final IAttachmentStore attachmentStore;
    private final DocumentLibraryService library;
    private final DocumentSettings settings;
    private final TeamLibraryEnvironment teamEnvironment;

    HandoffFileSupport(IAttachmentStore attachmentStore, DocumentLibraryService library, DocumentSettings settings,
            TeamLibraryEnvironment teamEnvironment) {
        this.attachmentStore = attachmentStore;
        this.library = library;
        this.settings = settings;
        this.teamEnvironment = teamEnvironment;
    }

    /**
     * The turn's binding, or {@code null} when the effective
     * {@code documents.sharing.handoff} is off (or nothing to add with is wired) —
     * the tool then has no {@code attachments} argument at all.
     */
    TeamHandoffFiles bind(IConversationMemory memory, LlmConfiguration.Task task, List<HandoffTarget> targets) {
        if (attachmentStore == null || library == null || teamEnvironment == null || task == null || memory == null
                || memory.getCurrentStep() == null || targets == null || targets.isEmpty()) {
            return null;
        }
        DocumentSettings effectiveSettings = settings != null ? settings : DocumentSettings.none();
        EffectiveDocumentsConfig effective;
        try {
            effective = EffectiveDocumentsConfig.resolve(task.getDocuments(), effectiveSettings);
        } catch (RuntimeException e) {
            LOGGER.warnf("The documents block of LLM task '%s' could not be resolved (%s); handoffs carry no files this turn",
                    sanitize(String.valueOf(task.getId())), e.getClass().getSimpleName());
            return null;
        }
        if (!effective.sharing().handoff()) {
            return null;
        }
        EffectiveDocumentsConfig.Library config = effective.library();
        if (!teamEnvironment.enabled()) {
            return TeamHandoffFiles.refused("team document libraries are not enabled on this deployment.");
        }
        if (!config.enabled() || config.promote() != EffectiveDocumentsConfig.Promote.TOOL) {
            return TeamHandoffFiles.refused("this agent may not add files to a document library.");
        }
        Optional<LibraryUser> user = LibraryIdentity.verifiedUser(memory, effectiveSettings.libraryAllowSelfAsserted());
        String agentId = memory.getAgentId();
        String conversationId = memory.getConversationId();
        if (user.isEmpty()) {
            return TeamHandoffFiles.refused("the user of this conversation is not verified, so no file can go into a team library.");
        }
        if (agentId == null || agentId.isBlank() || conversationId == null || conversationId.isBlank() || !library.available()) {
            return TeamHandoffFiles.refused("the document library is not available right now.");
        }

        String agentSpace = teamEnvironment.spaceOf(agentId).orElse(null);
        List<TeamSpace> candidates = TeamLibraryTurn.candidates(config.teams(), agentSpace);
        List<String> memberSpaceIds = candidates.isEmpty() ? List.of() : teamEnvironment.memberSpaceIds(candidates, memory, KEY_MEMBERSHIP);
        boolean teamScope = config.scopes().contains("team") && effectiveSettings.libraryAllowedScopes().contains("team");
        TeamLibraryTurn turn = TeamLibraryTurn.of(new TeamLibraryTurn.Facts(true, teamScope, config.teams(), agentSpace, memory.getUserId(),
                memory.getResolutionProvenance(), memberSpaceIds, null));
        List<TeamSpace> named = TeamLibraryTurn.candidates(config.teams(), null);

        Map<String, TeamSpace> eligible = new LinkedHashMap<>();
        Map<String, String> refusals = new LinkedHashMap<>();
        for (HandoffTarget target : targets) {
            if (target == null || target.groupId() == null) {
                continue;
            }
            Optional<TeamSpace> space = teamEnvironment.spaceOf(target.groupId()).filter(s -> s.startsWith(QualifiedName.TEAM_PREFIX))
                    .flatMap(TeamSpace::parse);
            if (space.isEmpty()) {
                refusals.put(target.groupId(), "that team's group is not filed in a team space, so there is no team library for a file to go into.");
                continue;
            }
            TeamSpace team = space.get();
            if (team.path().length() > WorkspaceHandoffs.MAX_DOCUMENT_TEAM_PATH) {
                // The task names each document by team path and slug, and that list is never
                // cut.
                refusals.put(target.groupId(), "that team's path is too long for the names of its documents to fit a task.");
                continue;
            }
            if (turn.find(team.spaceId()).filter(TeamLibraryTurn.Team::addable).isPresent()) {
                eligible.put(target.groupId(), team);
            } else {
                refusals.put(target.groupId(), reason(team, named, memberSpaceIds, teamScope));
            }
        }
        return new TeamHandoffFiles(memory, attachmentStore, library, new Caller(user.get(), agentId, conversationId), eligible, refusals,
                effective.sharing().maxFilesPerShare(), TurnCounter.onStep(memory, LibraryTools.KEY_CHANGES),
                effectiveSettings.libraryMaxChangesPerTurn(), new TeamHandoffFiles.Authority() {
                    @Override
                    public boolean isApproved(String targetGroupId, TeamSpace team, List<String> rootRefs) {
                        ApprovedCallScope.ApprovedCall call = ApprovedCallScope.approvedCall(conversationId);
                        return call != null && call.requestFingerprint() != null
                                && call.requestFingerprint().equals(fingerprint(conversationId, targetGroupId, team, rootRefs));
                    }

                    @Override
                    public boolean contributorIsMember(TeamSpace team) {
                        return teamEnvironment.isCurrentMember(memory, team);
                    }
                });
    }

    /**
     * What an approval of files with a handoff is pinned to: the conversation, the
     * receiving group, the team whose library the files go into, and the files'
     * roots in any order.
     */
    static String fingerprint(String conversationId, String targetGroupId, TeamSpace team, List<String> rootRefs) {
        List<String> fields = new ArrayList<>(List.of("handoff", conversationId, targetGroupId, team.ownerKey()));
        rootRefs.stream().sorted().forEach(fields::add);
        return LibraryToolsProvider.fingerprint(fields.toArray(String[]::new));
    }

    /** The most specific reason {@code team} cannot take files this turn. */
    private static String reason(TeamSpace team, List<TeamSpace> named, List<String> memberSpaceIds, boolean teamScope) {
        boolean agentNames = named.stream().anyMatch(t -> t.ownerKey().equals(team.ownerKey()));
        if (!agentNames) {
            return "this agent's library.teams does not name team " + team.path() + ", so it cannot add files to that team's library.";
        }
        if (!teamScope) {
            return "this agent does not offer the team library scope.";
        }
        boolean member = memberSpaceIds.stream().map(TeamSpace::parse).flatMap(Optional::stream)
                .anyMatch(t -> t.ownerKey().equals(team.ownerKey()));
        if (!member) {
            return "the user of this conversation is not a verified member of team " + team.path() + ".";
        }
        return "files cannot be added to the library of team " + team.path() + " from this conversation.";
    }
}
