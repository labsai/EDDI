/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.HandoffPolicies;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.GroupHandoffConfig;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.HandoffTarget;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.TeamHandoffConfig;
import ai.labs.eddi.configs.groups.model.HandoffRunState;
import ai.labs.eddi.configs.groups.model.SharedArtifact;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.SourceKind;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.internal.GroupConversationService;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffRequest;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffResult;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.ApproverRule;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproval;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRule;
import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTeamAddTool;
import ai.labs.eddi.modules.llm.tools.impl.TeamHandoffFiles;
import ai.labs.eddi.modules.llm.tools.impl.TeamHandoffFiles.Prepared;
import ai.labs.eddi.modules.llm.tools.impl.TeamHandoffTool;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Contributes {@code handoff_to_team} when, and only when, a handoff policy
 * applies to this turn.
 * <p>
 * <b>Absence is off.</b> No policy means no tool: it costs no prompt tokens and
 * cannot be argued with, whereas a tool that exists and always refuses invites
 * retries. Every doubt resolves to "no tool":
 * <ul>
 * <li>{@code enableBuiltInTools} must be true, and a non-empty
 * {@code builtInToolsWhitelist} must name {@value #WHITELIST_SLUG} — the group
 * or the agent config cannot widen what the agent's own switches narrowed;</li>
 * <li><b>Inside a group turn the GROUP's policy governs.</b> The agent's own
 * {@code teamHandoff} is ignored there, so a member cannot hand off as itself
 * to get around the group. An unverified group conversation id (it arrives as a
 * client-suppliable context variable) yields no tool at all, rather than
 * falling back to the agent's own policy;</li>
 * <li>an unreadable group config withholds the tool: "could not read the
 * policy" is not "there is no policy".</li>
 * </ul>
 * The source identity (agent id, or the live discussion's group id) is read
 * from the engine's own state here, never from a tool argument.
 * <p>
 * <b>Files (WP-7.4).</b> In a 1:1 conversation whose effective
 * {@code documents.sharing.handoff} is on, {@link HandoffFileSupport} decides
 * which targets may take files; when any may, the tool gains an
 * {@code attachments} argument and {@link #mandatoryApprovals} gates every call
 * that carries files to such a target for the conversation user's own
 * confirmation (reason {@value LibraryTeamAddTool#REASON_TEAM_LIBRARY_ADD},
 * {@code CONVERSATION_USER}) — whatever the agent's {@code exempt} patterns
 * say. The approval is pinned to the receiving group, its team and the files
 * themselves ({@link #resolveFiles}): a resume whose names now mean other files
 * hands nothing off. A group member's turn never pauses for a person, so a
 * handoff from a discussion carries no files.
 *
 * @since 6.7.0
 */
class TeamHandoffToolsProvider implements ToolSourceProvider {

    private static final Logger LOGGER = Logger.getLogger(TeamHandoffToolsProvider.class);

    /** The {@code builtInToolsWhitelist} slug that admits this tool. */
    public static final String WHITELIST_SLUG = "team_handoff";
    /** Step-data key counting a standalone conversation's filed handoffs. */
    static final String FILED_KEY = "handoff:filed";

    /** How the approver's preview spells a handoff that carries files. */
    private static final String REQUEST_METHOD = "HANDOFF";
    private static final String REQUEST_URI = "eddi:team-handoff";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final LiveDiscussionRegistry liveDiscussionRegistry;
    private final IAgentGroupStore groupStore;
    private final TeamHandoffService service;
    private final HandoffFileSupport fileSupport;

    /**
     * The handoff tool's files and targets this instance offered on its last
     * {@link #contribute}, for {@link #mandatoryApprovals}.
     */
    private volatile FilesOffer filesOffer;

    /**
     * @param prepared
     *            the files each call named, looked up once per call, so the
     *            approver's sentence and the pinned fingerprint are one resolution.
     *            An instance lives for one assembly: a resume resolves anew, and
     *            compares
     */
    record FilesOffer(TeamHandoffFiles files, List<HandoffTarget> targets, Map<CallKey, Prepared> prepared) {

        Prepared prepare(ToolExecutionRequest request, List<String> names) {
            return prepared.computeIfAbsent(new CallKey(request.id(), request.arguments()), key -> files.preview(names));
        }
    }

    private record CallKey(String callId, String arguments) {
    }

    /**
     * Pins the files of a call, and says why files approved earlier can no longer
     * move.
     *
     * @param offer
     *            {@code null} when no target may take files this turn
     */
    private record FilesResolver(FilesOffer offer, TeamHandoffFiles files, List<HandoffTarget> targets) implements ToolRequestResolver {

        @Override
        public ResolvedRequest resolve(ToolExecutionRequest request) {
            return offer == null ? null : resolveFiles(offer, request);
        }

        @Override
        public String refusalReason(ToolExecutionRequest request) {
            HandoffTarget target = HandoffPolicies.findTarget(targets, aliasOf(request.arguments()));
            String refusal = target == null || files.spaceFor(target).isPresent() ? null : files.refusalFor(target);
            return refusal == null ? null : "no file can go to that team now, so nothing was handed off: " + refusal;
        }
    }

    TeamHandoffToolsProvider(LiveDiscussionRegistry liveDiscussionRegistry, IAgentGroupStore groupStore, TeamHandoffService service) {
        this(liveDiscussionRegistry, groupStore, service, null);
    }

    /**
     * @param fileSupport
     *            decides which targets may take files; {@code null} means handoffs
     *            carry no files
     */
    TeamHandoffToolsProvider(LiveDiscussionRegistry liveDiscussionRegistry, IAgentGroupStore groupStore, TeamHandoffService service,
            HandoffFileSupport fileSupport) {
        this.liveDiscussionRegistry = liveDiscussionRegistry;
        this.groupStore = groupStore;
        this.service = service;
        this.fileSupport = fileSupport;
    }

    @Override
    public String source() {
        return TeamHandoffTool.SOURCE_TAG;
    }

    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        if (service == null) {
            return ToolContribution.empty();
        }
        Boolean enableBuiltInTools = ctx.task() != null ? ctx.task().getEnableBuiltInTools() : null;
        if (enableBuiltInTools == null || !enableBuiltInTools) {
            return ToolContribution.empty();
        }
        if (!ctx.hasNoWhitelist() && !ctx.isWhitelisted(WHITELIST_SLUG)) {
            LOGGER.debugf("Handoff tool withheld from agent '%s': its builtInToolsWhitelist does not name '%s'", sanitize(ctx.agentId()),
                    WHITELIST_SLUG);
            return ToolContribution.empty();
        }
        TeamHandoffTool.Context toolContext = ctx.groupConversationId() != null ? groupContext(ctx) : standaloneContext(ctx);
        if (toolContext == null || toolContext.targets().isEmpty()) {
            return ToolContribution.empty();
        }
        TeamHandoffTool tool = new TeamHandoffTool(service, toolContext);
        if (toolContext.files() != null && toolContext.files().offered()) {
            filesOffer = new FilesOffer(toolContext.files(), toolContext.targets(), new ConcurrentHashMap<>());
        }
        // Also when no target may take files now: a call approved while one could is
        // told what changed.
        Map<String, ToolRequestResolver> resolvers = toolContext.files() == null
                ? Map.of()
                : Map.of(TeamHandoffTool.TOOL_NAME, new FilesResolver(filesOffer, toolContext.files(), toolContext.targets()));
        return new ToolContribution(List.of(tool.specification()), Map.of(TeamHandoffTool.TOOL_NAME, tool.executor()),
                Map.of(TeamHandoffTool.TOOL_NAME, TeamHandoffTool.SOURCE_TAG), Map.of(), List.of(),
                Map.of(TeamHandoffTool.TOOL_NAME, TeamHandoffTool.TOOL_NAME), resolvers);
    }

    /**
     * What an approval of a call that carries files is pinned to: the conversation,
     * the receiving group, its team and the files' roots. The preview names the
     * team and the files, never a reference. {@code null} for a call that moves no
     * file (none named, or a target that takes none): nothing to pin. <b>Never
     * throws</b>: files that cannot be resolved get a fixed fingerprint, so the
     * call is pinned all the same and never matches a file that appears later.
     */
    static ResolvedRequest resolveFiles(FilesOffer offer, ToolExecutionRequest request) {
        try {
            List<String> names = TeamHandoffTool.fileNames(request.arguments());
            if (names.isEmpty()) {
                return null;
            }
            HandoffTarget target = HandoffPolicies.findTarget(offer.targets(), aliasOf(request.arguments()));
            Optional<TeamSpace> space = offer.files().spaceFor(target);
            if (space.isEmpty()) {
                return null;
            }
            Prepared prepared = offer.prepare(request, names);
            if (prepared.refusal() == null) {
                Map<String, String> shown = new LinkedHashMap<>();
                shown.put("Team", LibraryToolsProvider.bounded(target.alias()));
                shown.put("Library", space.get().path());
                int number = 1;
                for (ConversationListing.Entry root : prepared.roots()) {
                    shown.put("File " + number++, LibraryToolsProvider.bounded(root.displayName()) + " (" + root.sizeBytes() + " bytes)");
                }
                return new ResolvedRequest(REQUEST_METHOD, REQUEST_URI, Map.of(), shown, null, HandoffFileSupport
                        .fingerprint(offer.files().conversationId(), target.groupId(), space.get(), prepared.rootRefs()));
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not resolve a handoff's files: %s", e.getClass().getSimpleName());
        }
        return new ResolvedRequest(REQUEST_METHOD, REQUEST_URI, Map.of(), Map.of(), null, LibraryToolsProvider.fingerprint("unresolved"));
    }

    /**
     * Every {@code handoff_to_team} call that carries files to a target that may
     * take them needs the conversation user's own confirmation — whatever the
     * agent's {@code exempt} patterns say (WP-0.2). A call whose files cannot be
     * read is gated too (fail closed); one whose target takes no files is not: no
     * file can move, and the tool says why.
     */
    @Override
    public List<MandatoryApprovalRule> mandatoryApprovals(ToolAssemblyContext ctx) {
        FilesOffer offer = filesOffer;
        if (offer == null) {
            return List.of();
        }
        return List.of(request -> filesApproval(offer, request));
    }

    private static Optional<MandatoryApproval> filesApproval(FilesOffer offer, ToolExecutionRequest request) {
        if (request == null || !TeamHandoffTool.TOOL_NAME.equals(request.name())) {
            return Optional.empty();
        }
        List<String> names;
        try {
            names = TeamHandoffTool.fileNames(request.arguments());
        } catch (IllegalArgumentException e) {
            return Optional.of(approval(null, null, List.of(), 0));
        }
        if (names.isEmpty()) {
            return Optional.empty();
        }
        HandoffTarget target = HandoffPolicies.findTarget(offer.targets(), aliasOf(request.arguments()));
        Optional<TeamSpace> space = offer.files().spaceFor(target);
        if (space.isEmpty()) {
            return Optional.empty();
        }
        Prepared prepared = offer.prepare(request, names);
        if (offer.files().waitsForReading(prepared)) {
            // The tool hands off nothing then, so there is no add to confirm yet. Should
            // the
            // reading end in between, it refuses the unconfirmed call all the same, and
            // the call made again asks.
            return Optional.empty();
        }
        return Optional.of(approval(target.alias(), space.get(), prepared.roots().stream().map(ConversationListing.Entry::displayName).toList(),
                prepared.notFound().size()));
    }

    /**
     * The approver's sentence, from server-resolved values only: the target as the
     * agent's configuration names it, the team its group is filed in, the files as
     * this conversation lists them. Model text never reaches it.
     */
    static MandatoryApproval approval(String alias, TeamSpace team, List<String> resolvedFiles, int unresolved) {
        String targetText = alias != null ? "'" + LibraryToolsProvider.bounded(alias) + "'" : "another team";
        String teamText = team != null ? "the team " + team.path() : "a team";
        String fileText;
        if (resolvedFiles.isEmpty()) {
            fileText = "files of this conversation";
        } else {
            fileText = resolvedFiles.stream().map(name -> "'" + LibraryToolsProvider.bounded(name) + "'").collect(Collectors.joining(", "));
            if (unresolved > 0) {
                fileText += " (and " + unresolved + " name(s) that match no file here)";
            }
        }
        return new MandatoryApproval(LibraryTeamAddTool.REASON_TEAM_LIBRARY_ADD, ApproverRule.CONVERSATION_USER,
                "Hands work off to " + targetText + " and adds " + fileText + " to the document library of " + teamText + ", where every "
                        + "member of the team can read them. Only the user of this conversation can confirm this, signed in themselves: "
                        + "nothing is handed off unless their own membership of the team can be read.");
    }

    private static String aliasOf(String arguments) {
        try {
            JsonNode args = JSON.readTree(arguments == null || arguments.isBlank() ? "{}" : arguments);
            JsonNode team = args != null ? args.get("team") : null;
            // Read as the executor reads it, so the rule and the tool resolve one target.
            return team == null || team.isNull() ? null : team.asText();
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------- standalone

    private TeamHandoffTool.Context standaloneContext(ToolAssemblyContext ctx) {
        IConversationMemory memory = ctx.memory();
        TeamHandoffConfig policy = ctx.task() != null ? ctx.task().getTeamHandoff() : null;
        if (policy == null || memory == null || memory.getAgentId() == null) {
            return null;
        }
        List<HandoffTarget> targets = usable(policy.targets());
        int alreadyFiled = countFiled(memory);
        var quota = new ConversationRunQuota(alreadyFiled, policy.maxPerConversation());
        TeamHandoffFiles files = fileSupport != null && !targets.isEmpty() ? fileSupport.bind(memory, ctx.task(), targets) : null;
        return new TeamHandoffTool.Context(SourceKind.AGENT, memory.getAgentId(), memory.getAgentVersion(), memory.getConversationId(), null,
                memory.getUserId(), targets, policy.maxPerTurn(), policy.maxDescriptionChars(), 0, List.of(), quota, null, outcome -> {
                    if (outcome.result().outcome() == HandoffResult.Outcome.FILED
                            || outcome.result().outcome() == HandoffResult.Outcome.QUEUED_FOR_REVIEW) {
                        recordFiled(memory, outcome.result().handoffId());
                    }
                }, files);
    }

    static int countFiled(IConversationMemory memory) {
        var allSteps = memory.getAllSteps();
        if (allSteps == null) {
            return 0;
        }
        List<IData<Object>> entries = allSteps.getAllLatestData(FILED_KEY);
        int count = 0;
        if (entries != null) {
            for (IData<Object> entry : entries) {
                if (entry != null && entry.getResult() instanceof List<?> ids) {
                    count += ids.size();
                }
            }
        }
        return count;
    }

    private static void recordFiled(IConversationMemory memory, String handoffId) {
        var step = memory.getCurrentStep();
        if (step == null || handoffId == null) {
            return;
        }
        List<String> ids = new ArrayList<>();
        IData<Object> existing = step.getLatestData(FILED_KEY);
        if (existing != null && existing.getResult() instanceof List<?> previous) {
            previous.forEach(id -> ids.add(String.valueOf(id)));
        }
        ids.add(handoffId);
        step.storeData(new Data<>(FILED_KEY, ids));
    }

    /**
     * A per-conversation cap that holds under concurrent tool calls: the count
     * already filed in earlier steps plus the slots reserved this turn.
     */
    static final class ConversationRunQuota implements HandoffRequest.RunQuota {
        private final int alreadyFiled;
        private final int cap;
        private final AtomicInteger reservedThisTurn = new AtomicInteger();

        ConversationRunQuota(int alreadyFiled, int cap) {
            this.alreadyFiled = alreadyFiled;
            this.cap = cap;
        }

        @Override
        public boolean tryReserve() {
            if (alreadyFiled + reservedThisTurn.incrementAndGet() > cap) {
                reservedThisTurn.decrementAndGet();
                return false;
            }
            return true;
        }

        @Override
        public void release() {
            reservedThisTurn.decrementAndGet();
        }
    }

    // ------------------------------------------------------------------ group

    private TeamHandoffTool.Context groupContext(ToolAssemblyContext ctx) {
        if (liveDiscussionRegistry == null || groupStore == null) {
            return null;
        }
        // Membership, not existence: groupConversationId is a client-suppliable context
        // variable, so get(id).isPresent() would authorize nothing.
        String callerConversationId = ctx.memory() != null ? ctx.memory().getConversationId() : null;
        var live = liveDiscussionRegistry.getForMember(ctx.groupConversationId(), callerConversationId);
        if (live.isEmpty()) {
            return null;
        }
        GroupConversation gc = live.get();
        AgentGroupConfiguration group = resolveGroup(gc.getGroupId());
        GroupHandoffConfig policy = group != null ? group.getHandoffConfig() : null;
        if (policy == null || !policy.sends() || !participates(policy, group, gc, ctx.agentId())) {
            return null;
        }
        HandoffRunState state = gc.handoffStateOrCreate();
        HandoffRequest.RunQuota quota = new HandoffRequest.RunQuota() {
            @Override
            public boolean tryReserve() {
                return state.tryReserve(policy.maxPerDiscussion());
            }

            @Override
            public void release() {
                state.release();
            }
        };
        return new TeamHandoffTool.Context(SourceKind.GROUP, gc.getGroupId(), null, gc.getId(), ctx.agentId(), gc.getUserId(),
                usable(policy.targets()),
                policy.maxPerTurn(), policy.maxDescriptionChars(), state.getHop(), state.getLineage(), quota,
                reference -> artifactIdByName(gc, reference),
                outcome -> {
                    state.recordFiled(
                            new HandoffRunState.FiledHandoff(outcome.result().handoffId(), outcome.target().alias(), outcome.target().groupId(),
                                    outcome.result().outcome().name(), outcome.subject()));
                    state.queueEvent(
                            new HandoffRunState.PendingEvent(outcome.result().handoffId(), outcome.target().alias(), outcome.target().groupId(),
                                    outcome.result().outcome().name(), null, "TOOL", outcome.subject()));
                });
    }

    /** Who gets the tool inside a discussion, per {@code toolParticipants}. */
    static boolean participates(GroupHandoffConfig policy, AgentGroupConfiguration group, GroupConversation gc, String agentId) {
        String participants = policy.toolParticipants();
        if (HandoffPolicies.PARTICIPANTS_ALL.equals(participants)) {
            return true;
        }
        if (agentId == null) {
            return false;
        }
        if (HandoffPolicies.PARTICIPANTS_MODERATOR.equals(participants)) {
            return agentId.equals(group.getModeratorAgentId());
        }
        if (participants.startsWith(HandoffPolicies.PARTICIPANTS_ROLE_PREFIX)) {
            String role = participants.substring(HandoffPolicies.PARTICIPANTS_ROLE_PREFIX.length()).strip();
            for (GroupMember member : GroupConversationService.rosterWithRecruits(group, gc)) {
                if (agentId.equals(member.agentId()) && member.role() != null && member.role().strip().equalsIgnoreCase(role)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String artifactIdByName(GroupConversation gc, String reference) {
        List<SharedArtifact> artifacts = gc.getArtifacts();
        if (artifacts == null || reference == null) {
            return null;
        }
        for (SharedArtifact artifact : artifacts) {
            if (artifact != null && reference.equalsIgnoreCase(artifact.getName())) {
                return artifact.getId();
            }
        }
        return null;
    }

    /**
     * Targets that can still be resolved: a missing group id is dropped with one
     * WARN, so a ZIP that named a team this instance does not have still imports
     * and the model is simply not offered a dead alias.
     */
    private List<HandoffTarget> usable(List<HandoffTarget> declared) {
        List<HandoffTarget> out = new ArrayList<>();
        for (HandoffTarget target : declared) {
            if (target == null || target.groupId() == null || target.groupId().isBlank()) {
                continue;
            }
            try {
                if (groupStore != null && groupStore.getCurrentResourceId(target.groupId()) == null) {
                    LOGGER.warnf("Handoff target '%s' (group '%s') does not exist — not offered to the model", sanitize(target.alias()),
                            sanitize(target.groupId()));
                    continue;
                }
            } catch (Exception e) {
                LOGGER.warnf("Handoff target '%s' (group '%s') could not be resolved — not offered to the model: %s", sanitize(target.alias()),
                        sanitize(target.groupId()), e.getMessage());
                continue;
            }
            out.add(target);
        }
        return out;
    }

    private AgentGroupConfiguration resolveGroup(String groupId) {
        if (groupId == null) {
            return null;
        }
        try {
            var resourceId = groupStore.getCurrentResourceId(groupId);
            return resourceId == null ? null : groupStore.read(groupId, resourceId.getVersion());
        } catch (Exception e) {
            LOGGER.warnf("Could not read handoff policy for group '%s' — withholding the handoff tool: %s", sanitize(groupId), e.getMessage());
            return null;
        }
    }
}
