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
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.TeamRun;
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
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.AttachmentListings;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.modules.llm.tools.impl.LibrarySaveTool;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTeamAddTool;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTools;
import ai.labs.eddi.modules.llm.tools.impl.TeamRunLibraryTools;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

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
 * library tool at all. A member turn of a standing team's scheduled run has no
 * library user, whoever its conversation belongs to: it gets
 * {@link TeamRunLibraryTools}, which only list and open the documents of the
 * team that admits it, or nothing. The gate reads configuration and memory
 * only; assembling never reaches the attachment store.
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
 * Listing, opening and adding all need the user's <em>current</em> membership,
 * which only their own token shows. A turn that is not the user's own — resumed
 * after somebody else's approval or without a token, a schedule, a self
 * continuation — has no team library; the personal library is not affected. (A
 * standing team's cadence run is admitted by {@code TeamAdmission} without a
 * token, by the teams known of the cadence's creator.) The membership of the
 * user's own turn is also kept as a step snapshot
 * ({@link TeamLibraryTurn#KEY_MEMBERSHIP}), which only keeps the add tool
 * offered across the approval pause.
 * <p>
 * <b>The approval is bound to one file.</b> The call gets a
 * {@link ToolRequestResolver} whose fingerprint names the conversation, the
 * team and the file's root: the resume refuses a call whose argument now names
 * another file, and the tool adds only a root whose fingerprint is the one the
 * approved call carries ({@link ApprovedCallScope#approvedCall}).
 *
 * @since 6.8.0
 */
class LibraryToolsProvider implements ToolSourceProvider {

    private static final Logger LOGGER = Logger.getLogger(LibraryToolsProvider.class);

    private final IAttachmentStore attachmentStore;
    private final DocumentLibraryService library;
    private final DocumentSettings settings;
    private final TeamLibraryEnvironment teamEnvironment;

    /**
     * What {@link #offersOpening} assembled, for the {@link #contribute} after it.
     */
    private ToolAssemblyContext assembledFor;
    private List<Object> assembled;

    /** The team add this instance offered on its last {@link #contribute}. */
    private TeamAddOffer teamAddOffer;

    /**
     * The file each team add call of this assembly named, looked up once, so the
     * approver's sentence and the pinned fingerprint of one call are one
     * resolution, whichever is asked first. Kept per call: another call of the same
     * batch with the same arguments looks up for itself. An instance lives for one
     * assembly: a resume resolves anew, and compares.
     */
    private final Map<AddKey, Optional<AddFile>> addFiles = new ConcurrentHashMap<>();

    private record AddKey(String callId, String arguments) {
    }

    private record AddFile(String rootRef, String displayName, long sizeBytes) {
    }

    record TeamAddOffer(TeamLibraryTurn teams, IConversationMemory memory, Caller caller) {
    }

    /**
     * The teams the agent works with that the conversation's user was no member of
     * when this instance last contributed.
     */
    private List<TeamSpace> notMemberOf = List.of();

    /** Pins an add, and says why one approved earlier is no longer possible. */
    private final class TeamAddResolver implements ToolRequestResolver {

        private final TeamAddOffer offer;
        private final List<TeamSpace> notMemberOf;

        TeamAddResolver(TeamAddOffer offer, List<TeamSpace> notMemberOf) {
            this.offer = offer;
            this.notMemberOf = notMemberOf;
        }

        @Override
        public ResolvedRequest resolve(ToolExecutionRequest request) {
            return offer == null ? null : resolveTeamAdd(offer, request);
        }

        @Override
        public String refusalReason(ToolExecutionRequest request) {
            try {
                Optional<TeamSpace> named = TeamSpace.parse(JSON.readTree(request.arguments()).path("team").asText(""));
                return named.flatMap(team -> notMemberOf.stream().filter(t -> t.ownerKey().equals(team.ownerKey())).findFirst())
                        .map(team -> "the user of this conversation is not a verified member of team " + team.path()
                                + " now, so nothing was added")
                        .orElse(null);
            } catch (JsonProcessingException e) {
                return null;
            }
        }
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

    /**
     * Whether this turn is offered {@code openLibraryDocument}, so a file may
     * arrive while it runs: the tools that read files are then assembled although
     * the conversation has none yet. Assembles the library tools, and
     * {@link #contribute} for the same context hands out those. A failure means no,
     * and is reported by {@code contribute}.
     */
    boolean offersOpening(ToolAssemblyContext ctx) {
        List<Object> tools = new ArrayList<>();
        try {
            addLibraryToolsIfEnabled(tools, ctx.task(), ctx.memory(), ctx.groupConversationId());
        } catch (RuntimeException e) {
            LOGGER.debugf("The library tools could not be assembled: %s", e.getClass().getSimpleName());
            return false;
        }
        assembledFor = ctx;
        assembled = tools;
        return opensDocuments(tools);
    }

    /** Whether {@code tools} hold {@code openLibraryDocument}. */
    static boolean opensDocuments(List<Object> tools) {
        return tools.stream().anyMatch(tool -> tool instanceof LibraryTools || tool instanceof TeamRunLibraryTools);
    }

    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        List<Object> tools = assembledFor == ctx ? assembled : new ArrayList<>();
        if (assembledFor != ctx) {
            addLibraryToolsIfEnabled(tools, ctx.task(), ctx.memory(), ctx.groupConversationId());
        }
        if (tools.isEmpty()) {
            return ToolContribution.empty();
        }
        var reflected = ToolObjectReflector.reflect(tools);
        TeamAddOffer offer = teamAddOffer;
        // Without the tool too: an add approved before the user left the team is told
        // so.
        Map<String, ToolRequestResolver> resolvers = offer == null && notMemberOf.isEmpty()
                ? Map.of()
                : Map.of(LibraryTeamAddTool.TOOL_NAME, new TeamAddResolver(offer, notMemberOf));
        return new ToolContribution(reflected.specs(), reflected.executors(), reflected.toolSources(), Map.of(),
                List.of(), reflected.toolCanonicalNames(), resolvers);
    }

    /**
     * What an approval of the add is pinned to: the conversation, the team and the
     * file's root. The preview names the file and the team and never a reference.
     * <b>Never throws</b>: a call that cannot be resolved gets a fixed fingerprint,
     * so it is pinned all the same and a file that appears later does not match.
     */
    ResolvedRequest resolveTeamAdd(TeamAddOffer offer, ToolExecutionRequest request) {
        try {
            JsonNode args = JSON.readTree(request.arguments());
            Optional<TeamLibraryTurn.Team> team = offer.teams().find(args.path("team").asText("")).filter(TeamLibraryTurn.Team::addable);
            JsonNode file = args.get("file");
            if (team.isPresent() && file != null && file.isTextual()) {
                TeamSpace space = team.get().space();
                Optional<AddFile> resolved = addFileOf(offer, request, file.asText());
                if (resolved.isPresent()) {
                    AddFile add = resolved.get();
                    Map<String, String> shown = new LinkedHashMap<>();
                    shown.put("File", bounded(add.displayName()));
                    shown.put("Size", add.sizeBytes() + " bytes");
                    shown.put("Team", space.path());
                    return new ResolvedRequest("ADD", "eddi:team-library", Map.of(), shown, null,
                            fingerprint(offer.memory().getConversationId(), space.ownerKey(), add.rootRef()));
                }
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not resolve a team add: %s", e.getClass().getSimpleName());
        }
        return new ResolvedRequest("ADD", "eddi:team-library", Map.of(), Map.of(), null, fingerprint("unresolved"));
    }

    /** The file of this call: the one lookup its sentence and its pin share. */
    private Optional<AddFile> addFileOf(TeamAddOffer offer, ToolExecutionRequest request, String file) {
        return addFiles.computeIfAbsent(new AddKey(request.id(), request.arguments()), key -> lookupAddFile(offer, file));
    }

    /** The tool's own lookup, so the approver confirms the file that is added. */
    private Optional<AddFile> lookupAddFile(TeamAddOffer offer, String file) {
        if (attachmentStore == null) {
            return Optional.empty();
        }
        WithheldFiles withheld = AttachmentContextExtractor.withheldFiles(offer.memory(), attachmentStore);
        if (withheld.unresolved()) {
            // Not known to be clear of a refused turn: no file is named to the approver.
            return Optional.empty();
        }
        ConversationListing listing = AttachmentListings.current(offer.memory(), attachmentStore, withheld.refs());
        ConversationListing.Entry root = LibrarySaveTool.lookup(null, file, listing, "Not added").root();
        return root == null ? Optional.empty() : Optional.of(new AddFile(root.rootRef(), root.displayName(), root.sizeBytes()));
    }

    /**
     * SHA-256 over the length-prefixed {@code fields}; also what a handoff's files
     * are pinned by.
     */
    static String fingerprint(String... fields) {
        StringBuilder canonical = new StringBuilder();
        for (String field : fields) {
            String safe = field == null ? "" : field;
            canonical.append(safe.length()).append(':').append(safe);
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * Every call of {@code addToTeamLibrary}, when this instance offered it, needs
     * the conversation user's own confirmation — whatever the agent's
     * {@code exempt} patterns say (WP-0.2). Only a file that is still to be read
     * asks for none: the tool refuses it whoever confirms.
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
        if (waitsForReading(offer, request)) {
            // The tool refuses it, so there is no add to confirm yet. Should the reading
            // end
            // in between, it refuses the unconfirmed add all the same, and the call made
            // again asks.
            return Optional.empty();
        }
        return Optional.of(new MandatoryApproval(LibraryTeamAddTool.REASON_TEAM_LIBRARY_ADD, ApproverRule.CONVERSATION_USER,
                teamAddSummary(offer, request)));
    }

    /** Whether the call names a file that cannot be added before it is read. */
    private boolean waitsForReading(TeamAddOffer offer, ToolExecutionRequest request) {
        try {
            JsonNode args = JSON.readTree(request.arguments() == null ? "" : request.arguments());
            JsonNode file = args == null ? null : args.get("file");
            return file != null && file.isTextual()
                    && addFileOf(offer, request, file.asText()).filter(f -> library.waitsForReading(f.rootRef(), offer.caller())).isPresent();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * The approver's sentence, from server-resolved values only: the team as the
     * turn admitted it, the file as the conversation lists it. Model text never
     * reaches it — an argument that resolves to nothing is described generically.
     */
    String teamAddSummary(TeamAddOffer offer, ToolExecutionRequest request) {
        String teamText = "a team";
        String fileText = "a file of this conversation";
        try {
            String arguments = request.arguments();
            JsonNode args = arguments == null || arguments.isBlank() ? null : JSON.readTree(arguments);
            if (args != null && args.isObject()) {
                Optional<TeamLibraryTurn.Team> target = offer.teams().find(args.path("team").asText(""))
                        .filter(TeamLibraryTurn.Team::addable);
                if (target.isPresent()) {
                    teamText = "the team " + target.get().space().path();
                }
                JsonNode file = args.get("file");
                if (file != null && file.isTextual()) {
                    Optional<AddFile> resolved = addFileOf(offer, request, file.asText());
                    if (resolved.isPresent()) {
                        fileText = "the file '" + bounded(resolved.get().displayName()) + "'";
                    }
                }
            }
        } catch (Exception e) {
            // Unreadable arguments: the generic sentence; the call is gated all the same.
        }
        return "Adds " + fileText + " to the document library of " + teamText
                + ", where every member of the team can read it. Only the user of this conversation can confirm this, signed in "
                + "themselves: the file is added only while their own membership of the team can be read.";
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
        if (memory.isCadenceTurn()
                || (teamEnvironment != null && teamEnvironment.isCadenceMember(groupConversationId, memory.getConversationId()))) {
            // Asked before the user is: a standing team's scheduled run has no library
            // user, although its conversations carry the id of the cadence's creator, and
            // count as theirs, verified, when they approved the phase before. The run may
            // read its team's documents and never anybody's own. A turn the run started
            // may outlive it (a timeout that skips the member); the run is no longer
            // running then, so such a turn is offered nothing.
            addTeamRunToolsIfAdmitted(tools, config, effectiveSettings, memory, groupConversationId);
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
        // A turn that answers into a discussion somebody other than its user reads (a
        // member's turn, or work handed over from one) gets none of the user's own
        // library: what it lists or opens ends up in front of the other people. Nor a
        // team's, which such a discussion is outside of anyway. The tools ask again
        // when they run, for a person who joins while the turn does.
        if (TeamLibraryEnvironment.sharedAtStart(teamEnvironment, memory)) {
            return;
        }
        BooleanSupplier sharedNow = () -> TeamLibraryEnvironment.sharedNow(teamEnvironment, memory);
        Caller caller = new Caller(user.get(), agentId, conversationId);
        // Computed here, on the turn's thread, like the memory tool's: a memory card
        // the
        // tools write carries the conversation's taint (UserMemoryEntry#origin).
        String origin = TurnOrigin.ofConversation(memory.getOrigin(), memory.getUserId());
        TurnCounter changes = TurnCounter.onStep(memory, LibraryTools.KEY_CHANGES);
        int maxChanges = effectiveSettings.libraryMaxChangesPerTurn();
        Memberships members = memberships(config, memory);
        // The discussion whose participants read this turn's answer: the one it is a
        // member's turn of, or the one its work was handed over from (an agent a member
        // conversed with, a sub-agent). Team documents are judged by that roster.
        String audienceId = groupConversationId != null && !groupConversationId.isBlank() ? groupConversationId : DiscussionAudience.idOf(memory);
        Supplier<TeamLibraryTurn> decideTeams = teamTurns(config, effectiveSettings, memory, audienceId, members.current());
        TeamLibraryTurn teams = decideTeams.get();
        // A discussion's roster can change while the turn runs (a HUMAN member joins),
        // so
        // its listing and opening ask again; a 1:1 turn's facts are its own token's.
        Supplier<TeamLibraryTurn> readTeams = audienceId != null && !audienceId.isBlank() ? decideTeams : () -> teams;
        tools.add(new LibraryTools(memory, attachmentStore, library, caller, changes, maxChanges, TurnCounter.onStep(memory, LibraryTools.KEY_OPENS),
                effectiveSettings.libraryMaxOpensPerTurn(), config.memoryCard(), origin, readTeams).refuseWhen(sharedNow));
        if (config.promote() == EffectiveDocumentsConfig.Promote.TOOL) {
            Set<Scope> offered = DocumentLibraryService.offeredScopes(config, effectiveSettings.libraryAllowedScopes());
            if (!offered.isEmpty()) {
                tools.add(new LibrarySaveTool(memory, attachmentStore, library, caller, offered, changes, maxChanges, config.memoryCard(),
                        origin, effectiveSettings.libraryRetentionFor(config.retentionDays())).refuseWhen(sharedNow));
            }
            // The add stays offered on a resume, so that the approved call finds its tool
            // and is told why; the tool itself needs the current membership.
            TeamLibraryTurn adding = members.offered().equals(members.current())
                    ? teams
                    : teamTurns(config, effectiveSettings, memory, audienceId, members.offered()).get();
            notMemberOf = members.missing();
            if (!adding.addable().isEmpty()) {
                tools.add(new LibraryTeamAddTool(memory, attachmentStore, library, caller, adding, changes, maxChanges,
                        new LibraryTeamAddTool.AddAuthority() {
                            @Override
                            public boolean isApprovedFile(TeamSpace team, String rootRef) {
                                ApprovedCallScope.ApprovedCall call = ApprovedCallScope.approvedCall(memory.getConversationId());
                                return call != null && call.requestFingerprint() != null && call.requestFingerprint()
                                        .equals(fingerprint(memory.getConversationId(), team.ownerKey(), rootRef));
                            }

                            @Override
                            public boolean contributorIsMember(TeamSpace team) {
                                return teamEnvironment.isCurrentMember(memory, team);
                            }
                        }));
                teamAddOffer = new TeamAddOffer(adding, memory, caller);
            }
        }
    }

    /**
     * The library of a member's turn in a cadence run: only listing and opening,
     * and only the teams the token-less rule admits. A turn the run did not start
     * itself (a rerun) and an A2A peer's add nothing.
     */
    private void addTeamRunToolsIfAdmitted(List<Object> tools, EffectiveDocumentsConfig.Library config, DocumentSettings effectiveSettings,
                                           IConversationMemory memory, String groupConversationId) {
        String conversationId = memory.getConversationId();
        if (memory.isA2aPeer() || groupConversationId == null || groupConversationId.isBlank() || conversationId == null
                || conversationId.isBlank() || !library.available()) {
            return;
        }
        Supplier<TeamLibraryTurn> teams = teamTurns(config, effectiveSettings, memory, groupConversationId, List.of());
        if (teams.get().readable().isEmpty()) {
            return;
        }
        tools.add(new TeamRunLibraryTools(memory, attachmentStore, library, new TeamRun(groupConversationId, conversationId),
                TurnCounter.onStep(memory, LibraryTools.KEY_OPENS), effectiveSettings.libraryMaxOpensPerTurn(), teams));
    }

    /**
     * The turn's team libraries for a user who is a member of
     * {@code memberSpaceIds}, as a question that can be asked again:
     * {@link TeamLibraryTurn#none()} without a team environment, with team
     * libraries off, or when the agent names no team and is filed in none. A group
     * turn's discussion is read on every call.
     *
     * @param groupConversationId
     *            the discussion whose participants read the turn's answer
     *            ({@code DiscussionAudience}): the one the turn is a member's turn
     *            of, or the one its work was handed over from; {@code null} for a
     *            conversation only its user reads
     */
    private Supplier<TeamLibraryTurn> teamTurns(EffectiveDocumentsConfig.Library config, DocumentSettings effectiveSettings,
                                                IConversationMemory memory, String groupConversationId, List<String> memberSpaceIds) {
        if (teamEnvironment == null || !teamEnvironment.enabled()) {
            return TeamLibraryTurn::none;
        }
        String agentSpace = teamEnvironment.spaceOf(memory.getAgentId()).orElse(null);
        if (TeamLibraryTurn.candidates(config.teams(), agentSpace).isEmpty()) {
            return TeamLibraryTurn::none;
        }
        boolean teamScope = config.scopes().contains("team") && effectiveSettings.libraryAllowedScopes().contains("team");
        return () -> {
            GroupFacts group = null;
            if (groupConversationId != null && !groupConversationId.isBlank()) {
                // A discussion that cannot be read has a roster nobody can vouch for.
                group = teamEnvironment.group(groupConversationId, memory).orElse(GroupFacts.unreadable());
            }
            // A cadence run is admitted by where its group is filed, not by anybody's
            // membership: the only way into the library of a team that is gone.
            if (group != null && group.cadenceRun() && teamEnvironment.orphaned(group.groupSpaceId())) {
                return TeamLibraryTurn.none();
            }
            return TeamLibraryTurn.of(new TeamLibraryTurn.Facts(true, teamScope, config.teams(), agentSpace, memory.getUserId(),
                    memory.getResolutionProvenance(), memberSpaceIds, group));
        };
    }

    /**
     * The candidate teams of the conversation's user.
     *
     * @param current
     *            from the token bound to this turn; empty when the turn is not the
     *            user's own. The only memberships team documents are listed, opened
     *            and added by
     * @param offered
     *            {@code current}, or on a turn that is not the user's own the
     *            snapshot the user's turn wrote; it decides only whether
     *            {@code addToTeamLibrary} is still assembled
     * @param missing
     *            the candidate teams that are not in {@code offered}
     */
    private record Memberships(List<String> current, List<String> offered, List<TeamSpace> missing) {

        static final Memberships NONE = new Memberships(List.of(), List.of(), List.of());
    }

    /**
     * On the user's own turn — the identity bound is theirs and no approver is —
     * from the current token's team subjects, kept as the step's snapshot. On any
     * other turn (resumed by somebody else or without a token, a schedule, a
     * continuation) there is no current membership. Never the directory.
     */
    private Memberships memberships(EffectiveDocumentsConfig.Library config, IConversationMemory memory) {
        if (teamEnvironment == null || !teamEnvironment.enabled()) {
            return Memberships.NONE;
        }
        List<TeamSpace> candidates = TeamLibraryTurn.candidates(config.teams(),
                teamEnvironment.spaceOf(memory.getAgentId()).orElse(null));
        if (candidates.isEmpty()) {
            return Memberships.NONE;
        }
        List<String> offered = teamEnvironment.memberSpaceIds(candidates, memory, TeamLibraryTurn.KEY_MEMBERSHIP);
        return new Memberships(teamEnvironment.isUsersOwnTurn(memory) ? offered : List.of(), offered,
                candidates.stream().filter(team -> !offered.contains(team.spaceId())).toList());
    }
}
