/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Scope;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.LibraryIdentity.LibraryUser;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.ApproverRule;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproval;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRule;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.modules.llm.tools.impl.LibrarySaveTool;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTeamAddTool;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The library tools of an LLM task whose {@code documents.library.enabled} is
 * on: {@code listLibraryDocuments}, {@code openLibraryDocument},
 * {@code removeFromLibrary} and — with {@code library.promote: TOOL} —
 * {@code saveToLibrary}.
 * <p>
 * <b>Gated by absence on the library, not on files (I8, B7).</b> The tools are
 * assembled when the task's effective {@code library.enabled} is on and the
 * conversation's user may have a library ({@link LibraryIdentity}: verified, or
 * self-asserted only with {@code eddi.documents.library.allow-self-asserted}) —
 * in any conversation, with or without files, because opening a saved document
 * is how a file gets into a new conversation. A self-asserted user gets no
 * library tool at all. The gate reads configuration and memory only; assembling
 * never reaches the attachment store.
 * <p>
 * A per-turn provider like {@link DocumentToolsProvider}: the tools are bound
 * to one conversation and its verified user, never cached, never taking a
 * conversation, a user or a reference from the model. Assembled just before
 * {@link AttachmentToolsProvider}. Its source tag is {@code builtin}, so
 * {@code requireApproval: ["removeFromLibrary"]} (or
 * {@code builtin:removeFromLibrary}) puts removals behind a HITL approval, and
 * a tool of the same name from an httpcall, MCP or A2A source is dropped with a
 * WARN by the registry's first-wins rule.
 * <p>
 * <b>Team libraries (WP-5b.2).</b> With a {@link TeamLibraryEnvironment}, the
 * turn's team libraries are decided once here ({@link TeamLibraryTurn}): the
 * listing and opening tools see the admitted teams, and — when the agent may
 * add to a team (a 1:1 conversation, {@code library.teams} naming it,
 * {@code library.scopes} offering {@code team}, {@code promote: TOOL}) —
 * {@code addToTeamLibrary} is assembled, every call of which
 * {@link #mandatoryApprovals} gates for the conversation user's own
 * confirmation (reason {@value LibraryTeamAddTool#REASON_TEAM_LIBRARY_ADD}).
 * Membership is read from the current token on the user's own turn and kept as
 * a step snapshot ({@link TeamLibraryTurn#KEY_MEMBERSHIP}) for the resume after
 * the approval, when the identity bound is the approver's and never counts.
 *
 * @since 6.8.0
 */
class LibraryToolsProvider implements ToolSourceProvider {

    private static final Logger LOGGER = Logger.getLogger(LibraryToolsProvider.class);

    private final IAttachmentStore attachmentStore;
    private final DocumentLibraryService library;
    private final DocumentSettings settings;
    private final TeamLibraryEnvironment teamEnvironment;

    /** The team add this instance offered on its last {@link #contribute}. */
    private TeamAddOffer teamAddOffer;

    record TeamAddOffer(TeamLibraryTurn teams, IConversationMemory memory) {
    }

    /**
     * A file name as the approver reads it: no control characters, at most 120
     * characters.
     */
    static String bounded(String name) {
        String cleaned = name == null ? "" : name.replaceAll("[\\p{Cc}\\p{Cf}]", "").strip();
        return cleaned.length() > 120 ? cleaned.substring(0, 119) + "…" : cleaned;
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Any {@code null} collaborator, or a library service without a store, means no
     * library tools.
     */
    LibraryToolsProvider(IAttachmentStore attachmentStore, DocumentLibraryService library, DocumentSettings settings) {
        this(attachmentStore, library, settings, null);
    }

    /**
     * @param teamEnvironment
     *            the team library's environment; {@code null} means no team
     *            libraries
     */
    LibraryToolsProvider(IAttachmentStore attachmentStore, DocumentLibraryService library, DocumentSettings settings,
            TeamLibraryEnvironment teamEnvironment) {
        this.attachmentStore = attachmentStore;
        this.library = library;
        this.settings = settings;
        this.teamEnvironment = teamEnvironment;
    }

    @Override
    public String source() {
        return "builtin";
    }

    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        List<Object> tools = new ArrayList<>();
        addLibraryToolsIfEnabled(tools, ctx.task(), ctx.memory(), ctx.groupConversationId());
        if (tools.isEmpty()) {
            return ToolContribution.empty();
        }
        var reflected = ToolObjectReflector.reflect(tools);
        return new ToolContribution(reflected.specs(), reflected.executors(), reflected.toolSources(), Map.of(),
                List.of(), reflected.toolCanonicalNames());
    }

    /**
     * Every call of {@code addToTeamLibrary}, when this instance offered it, needs
     * the conversation user's own confirmation — whatever the agent's
     * {@code exempt} patterns say (WP-0.2).
     */
    @Override
    public List<MandatoryApprovalRule> mandatoryApprovals(ToolAssemblyContext ctx) {
        TeamAddOffer offer = teamAddOffer;
        if (offer == null) {
            return List.of();
        }
        return List.of(request -> teamAddApproval(offer, request));
    }

    private Optional<MandatoryApproval> teamAddApproval(TeamAddOffer offer, ToolExecutionRequest request) {
        if (request == null || !LibraryTeamAddTool.TOOL_NAME.equals(request.name())) {
            return Optional.empty();
        }
        return Optional.of(new MandatoryApproval(LibraryTeamAddTool.REASON_TEAM_LIBRARY_ADD, ApproverRule.CONVERSATION_USER,
                teamAddSummary(offer, request.arguments())));
    }

    /**
     * The approver's sentence, from server-resolved values only: the team as the
     * turn admitted it, the file as the conversation lists it. Model text never
     * reaches it — an argument that resolves to nothing is described generically.
     */
    String teamAddSummary(TeamAddOffer offer, String arguments) {
        String teamText = "a team";
        String fileText = "a file of this conversation";
        try {
            JsonNode args = arguments == null || arguments.isBlank() ? null : JSON.readTree(arguments);
            if (args != null && args.isObject()) {
                JsonNode team = args.get("team");
                if (team != null && team.isTextual()) {
                    teamText = offer.teams().find(team.asText()).filter(TeamLibraryTurn.Team::addable)
                            .map(t -> "the team " + t.space().path()).orElse(teamText);
                }
                JsonNode file = args.get("file");
                if (file != null && file.isTextual() && attachmentStore != null) {
                    Set<String> withheld = AttachmentContextExtractor.withheldStorageRefsIncludingCurrentStep(offer.memory());
                    ConversationListing listing = ConversationListing.of(offer.memory().getConversationId(), attachmentStore, withheld,
                            AttachmentContextExtractor.recordedDerived(offer.memory()));
                    String name = file.asText().strip();
                    Optional<ConversationListing.Entry> entry = listing.entries().stream().filter(e -> e.displayName().equals(name))
                            .findFirst();
                    if (entry.isPresent()) {
                        fileText = "the file '" + bounded(entry.get().displayName()) + "'";
                    }
                }
            }
        } catch (Exception e) {
            // Unreadable arguments: the generic sentence; the call is gated all the same.
        }
        return "Adds " + fileText + " to the document library of " + teamText
                + ", where every member of the team can read it. Only the user of this conversation (or an administrator for them, "
                + "with a reason) can confirm this.";
    }

    /** Adds the library tools when the gate holds; otherwise adds nothing. */
    void addLibraryToolsIfEnabled(List<Object> tools, LlmConfiguration.Task task, IConversationMemory memory) {
        addLibraryToolsIfEnabled(tools, task, memory, null);
    }

    /**
     * Adds the library tools when the gate holds; otherwise adds nothing.
     *
     * @param groupConversationId
     *            the discussion of a group member turn; {@code null} for a 1:1
     *            conversation
     */
    void addLibraryToolsIfEnabled(List<Object> tools, LlmConfiguration.Task task, IConversationMemory memory, String groupConversationId) {
        if (attachmentStore == null || library == null || task == null || memory == null || memory.getCurrentStep() == null) {
            return;
        }
        DocumentSettings effectiveSettings = settings != null ? settings : DocumentSettings.none();
        EffectiveDocumentsConfig effective;
        try {
            effective = EffectiveDocumentsConfig.resolve(task.getDocuments(), effectiveSettings);
        } catch (RuntimeException e) {
            LOGGER.warnf("The documents block of LLM task '%s' could not be resolved (%s); no library tools this turn",
                    sanitize(String.valueOf(task.getId())), e.getClass().getSimpleName());
            return;
        }
        EffectiveDocumentsConfig.Library config = effective.library();
        if (!config.enabled()) {
            return;
        }
        Optional<LibraryUser> user = LibraryIdentity.verifiedUser(memory, effectiveSettings.libraryAllowSelfAsserted());
        if (user.isEmpty()) {
            // I2: a self-asserted user id never reaches anyone's library.
            return;
        }
        String agentId = memory.getAgentId();
        String conversationId = memory.getConversationId();
        if (agentId == null || agentId.isBlank() || conversationId == null || conversationId.isBlank() || !library.available()) {
            return;
        }
        Caller caller = new Caller(user.get(), agentId, conversationId);
        // Computed here, on the turn's thread, like the memory tool's: a memory card
        // the
        // tools write carries the conversation's taint (UserMemoryEntry#origin).
        String origin = TurnOrigin.ofConversation(memory.getOrigin(), memory.getUserId());
        TurnCounter changes = TurnCounter.onStep(memory, LibraryTools.KEY_CHANGES);
        int maxChanges = effectiveSettings.libraryMaxChangesPerTurn();
        TeamLibraryTurn teams = teamTurn(config, effectiveSettings, memory, groupConversationId);
        tools.add(new LibraryTools(memory, library, caller, changes, maxChanges, TurnCounter.onStep(memory, LibraryTools.KEY_OPENS),
                effectiveSettings.libraryMaxOpensPerTurn(), config.memoryCard(), origin, teams));
        if (config.promote() == EffectiveDocumentsConfig.Promote.TOOL) {
            Set<Scope> offered = DocumentLibraryService.offeredScopes(config, effectiveSettings.libraryAllowedScopes());
            if (!offered.isEmpty()) {
                tools.add(new LibrarySaveTool(memory, attachmentStore, library, caller, offered, changes, maxChanges, config.memoryCard(),
                        origin));
            }
            if (!teams.addable().isEmpty()) {
                tools.add(new LibraryTeamAddTool(memory, attachmentStore, library, caller, teams, changes, maxChanges));
                teamAddOffer = new TeamAddOffer(teams, memory);
            }
        }
    }

    /**
     * The turn's team libraries; {@link TeamLibraryTurn#none()} without a team
     * environment, with team libraries off, or when the agent names no team and is
     * filed in none.
     */
    TeamLibraryTurn teamTurn(EffectiveDocumentsConfig.Library config, DocumentSettings effectiveSettings, IConversationMemory memory,
                             String groupConversationId) {
        if (teamEnvironment == null || !teamEnvironment.enabled()) {
            return TeamLibraryTurn.none();
        }
        String agentSpace = teamEnvironment.spaceOf(memory.getAgentId()).orElse(null);
        List<TeamSpace> candidates = TeamLibraryTurn.candidates(config.teams(), agentSpace);
        if (candidates.isEmpty()) {
            return TeamLibraryTurn.none();
        }
        GroupFacts group = null;
        if (groupConversationId != null && !groupConversationId.isBlank()) {
            // A discussion that cannot be read is unverifiable: an unknown HUMAN member.
            group = teamEnvironment.group(groupConversationId).orElse(new GroupFacts(null, null, List.of("unverifiable"), false));
        }
        boolean teamScope = config.scopes().contains("team") && effectiveSettings.libraryAllowedScopes().contains("team");
        return TeamLibraryTurn.of(new TeamLibraryTurn.Facts(true, teamScope, config.teams(), agentSpace, memory.getUserId(),
                memory.getResolutionProvenance(), memberSpaceIds(candidates, memory), group));
    }

    /**
     * The candidate teams the conversation's user is a member of. On the user's own
     * turn — the identity bound is theirs and no approver is — from the current
     * token's team subjects, kept as the step's snapshot; on a resumed turn, the
     * snapshot the user's turn wrote. Never the directory.
     */
    private List<String> memberSpaceIds(List<TeamSpace> candidates, IConversationMemory memory) {
        IWritableConversationStep step = memory.getCurrentStep();
        CallerIdentity identity = teamEnvironment.identity();
        boolean ownTurn = !teamEnvironment.approverBound() && identity != null && identity.userId() != null
                && Objects.equals(identity.userId(), memory.getUserId());
        if (ownTurn) {
            Set<String> members = new LinkedHashSet<>();
            for (TeamSpace team : candidates) {
                if (TeamSpace.memberTeamFor(identity.teamSubjects(), team.ownerKey()).isPresent()) {
                    members.add(team.spaceId());
                }
            }
            List<String> snapshot = List.copyOf(members);
            if (step != null) {
                Data<List<String>> data = new Data<>(TeamLibraryTurn.KEY_MEMBERSHIP, snapshot);
                data.setPublic(false);
                step.storeData(data);
            }
            return snapshot;
        }
        if (step == null) {
            return List.of();
        }
        IData<List<String>> stored = step.getData(TeamLibraryTurn.KEY_MEMBERSHIP);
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
