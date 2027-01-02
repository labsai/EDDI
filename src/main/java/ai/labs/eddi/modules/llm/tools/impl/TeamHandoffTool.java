/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.configs.groups.model.HandoffPolicies;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.HandoffTarget;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.SourceKind;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.Trigger;
import ai.labs.eddi.configs.groups.model.SharedTaskList.Bet;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffRequest;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffResult;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.service.tool.ToolExecutor;
import jakarta.enterprise.inject.Vetoed;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The {@code handoff_to_team} tool: one tool whose {@code team} argument is an
 * ENUM of the aliases the source's own config declared, so a model cannot
 * address a team nobody listed. Everything else (consent, caps, loops, text
 * hygiene) is enforced by {@link TeamHandoffService}; this class only maps one
 * tool call onto one {@link HandoffRequest}.
 * <p>
 * Built by hand rather than reflected: a reflected {@code @Tool} method cannot
 * carry an alias enum that differs per agent, and the reflector would tag it
 * {@code builtin}, which an {@code exempt: ["builtin:*"]} approval config would
 * silently un-gate. The tool is tagged {@code team}.
 * <p>
 * An instance serves ONE turn: the whole tool set is rebuilt per turn, so the
 * per-turn counter below is correctly scoped by construction.
 * <p>
 * <b>Files (WP-7.4).</b> With a {@link TeamHandoffFiles} binding that can add
 * to at least one target ({@code documents.sharing.handoff}, a 1:1
 * conversation, the {@code addToTeamLibrary} conditions), the spec gains an
 * {@value #ARG_ATTACHMENTS} argument; without one the spec is exactly the
 * pre-7.4 spec. A file goes with a handoff only into the receiving team's
 * library, with the user's own confirmation (the provider's mandatory approval,
 * checked again here together with the user's current membership and the files
 * the approval was pinned to); to any other target the handoff is filed without
 * it and the result says why.
 *
 * @since 6.7.0
 */
@Vetoed
public class TeamHandoffTool {

    public static final String TOOL_NAME = "handoff_to_team";
    /** The approval-pattern source tag: {@code team:handoff_to_team}. */
    public static final String SOURCE_TAG = "team";
    /** Attempts, successful or not, one turn may make: keeps a loop cheap. */
    static final int MAX_ATTEMPTS_PER_TURN = 20;
    static final int MAX_REFERENCE_CHARS = 200;

    static final String ARG_TEAM = "team";
    static final String ARG_SUBJECT = "subject";
    static final String ARG_DESCRIPTION = "description";
    static final String ARG_PRIORITY = "priority";
    static final String ARG_REFERENCE = "reference";
    static final String ARG_HYPOTHESIS = "hypothesis";
    static final String ARG_METRIC = "metric";
    static final String ARG_TARGET = "target";
    static final String ARG_REVIEW_DATE = "reviewDate";
    /** The files argument, offered only with a {@link TeamHandoffFiles} binding. */
    public static final String ARG_ATTACHMENTS = "attachments";
    /**
     * Every argument the executor reads, in spec order — the spec declares exactly
     * these (plus {@value #ARG_ATTACHMENTS} when files are offered), so the two
     * cannot drift apart.
     */
    static final List<String> ARGUMENTS = List.of(ARG_TEAM, ARG_SUBJECT, ARG_DESCRIPTION, ARG_PRIORITY, ARG_REFERENCE, ARG_HYPOTHESIS,
            ARG_METRIC, ARG_TARGET, ARG_REVIEW_DATE);

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectMapper STRICT = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    /**
     * Everything the tool needs that is not a model argument.
     *
     * @param sourceKind
     *            derived by the engine
     * @param sourceId
     *            derived by the engine
     * @param targets
     *            the aliases the source may use, already resolved
     * @param maxPerTurn
     *            accepted handoffs one turn may make
     * @param maxDescriptionChars
     *            the policy's description cap
     * @param hop
     *            how many team boundaries the source's work already crossed
     * @param lineage
     *            source keys that work passed through
     * @param runQuota
     *            per-conversation or per-discussion cap
     * @param artifactResolver
     *            maps the model's free-text {@code reference} to a shared-artifact
     *            id, or {@code null}
     * @param onOutcome
     *            called with every attempt's outcome, for the run record and the
     *            SSE queue
     * @param files
     *            what lets a handoff carry files (WP-7.4), or {@code null}: no
     *            {@value #ARG_ATTACHMENTS} argument, and no file goes with any
     *            handoff
     */
    public record Context(SourceKind sourceKind, String sourceId, Integer sourceVersion, String sourceConversationId, String sourceMemberAgentId,
            String userId, List<HandoffTarget> targets, int maxPerTurn, int maxDescriptionChars, int hop, List<String> lineage,
            HandoffRequest.RunQuota runQuota, Function<String, String> artifactResolver, Consumer<Outcome> onOutcome, TeamHandoffFiles files) {

        /** A context whose handoffs carry no files. */
        public Context(SourceKind sourceKind, String sourceId, Integer sourceVersion, String sourceConversationId, String sourceMemberAgentId,
                String userId, List<HandoffTarget> targets, int maxPerTurn, int maxDescriptionChars, int hop, List<String> lineage,
                HandoffRequest.RunQuota runQuota, Function<String, String> artifactResolver, Consumer<Outcome> onOutcome) {
            this(sourceKind, sourceId, sourceVersion, sourceConversationId, sourceMemberAgentId, userId, targets, maxPerTurn,
                    maxDescriptionChars, hop, lineage, runQuota, artifactResolver, onOutcome, null);
        }
    }

    /** What happened to one attempt. */
    public record Outcome(HandoffTarget target, HandoffResult result, String subject) {
    }

    private final TeamHandoffService service;
    private final Context ctx;
    private final AtomicInteger acceptedThisTurn = new AtomicInteger();
    private final AtomicInteger attemptsThisTurn = new AtomicInteger();

    public TeamHandoffTool(TeamHandoffService service, Context ctx) {
        this.service = service;
        this.ctx = ctx;
    }

    /**
     * The spec the model sees: {@code team} is an enum of exactly the usable
     * aliases.
     */
    public ToolSpecification specification() {
        List<String> aliases = ctx.targets().stream().map(HandoffTarget::alias).toList();
        StringBuilder description = new StringBuilder("Hand a piece of work off to another team. The team's people review it before anyone acts, "
                + "so give the subject and enough context to act on without asking you; never include secrets. "
                + "Hand off once per piece of work: repeating it files nothing new. Teams you may use:");
        for (HandoffTarget target : ctx.targets()) {
            description.append("\n- ").append(target.alias());
            if (target.description() != null && !target.description().isBlank()) {
                description.append(": ").append(target.description());
            }
        }
        JsonObjectSchema.Builder schema = JsonObjectSchema.builder()
                .addEnumProperty(ARG_TEAM, aliases, "Which team to hand off to")
                .addStringProperty(ARG_SUBJECT, "Short title, under 200 characters")
                .addStringProperty(ARG_DESCRIPTION, "What needs doing and the context to do it, under " + ctx.maxDescriptionChars() + " characters")
                .addIntegerProperty(ARG_PRIORITY, "0 = highest priority, 10 = lowest. Omit to use the team's default")
                .addStringProperty(ARG_REFERENCE, "Optional: the name of the shared artifact or decision this comes from")
                .addStringProperty(ARG_HYPOTHESIS, "Optional, to file the work as a bet: what you believe it will achieve")
                .addStringProperty(ARG_METRIC, "Optional, with hypothesis: what is measured to judge the bet")
                .addStringProperty(ARG_TARGET, "Optional, with hypothesis: the value that counts as success")
                .addStringProperty(ARG_REVIEW_DATE, "Optional, with hypothesis: ISO date the bet is judged, e.g. 2026-12-01");
        TeamHandoffFiles files = ctx.files();
        if (files != null && files.offered()) {
            List<String> withFiles = ctx.targets().stream().filter(t -> files.spaceFor(t).isPresent()).map(HandoffTarget::alias).toList();
            description.append("\nFiles of this conversation can go with a handoff to: ").append(String.join(", ", withFiles))
                    .append(". They are moved into that team's document library, which waits for the user's own confirmation.");
            schema.addProperty(ARG_ATTACHMENTS, JsonArraySchema.builder().items(new JsonStringSchema())
                    .description("Optional: names of files of this conversation (from listAttachments) that go with the handoff, at most "
                            + files.maxFiles() + ". They are moved into the receiving team's document library, so its people and "
                            + "agents can open them; the call waits for the user's confirmation. Only for the teams named above.")
                    .build());
        }
        return ToolSpecification.builder().name(TOOL_NAME).description(description.toString())
                .parameters(schema.required(ARG_TEAM, ARG_SUBJECT, ARG_DESCRIPTION).build()).build();
    }

    /**
     * The file names a call carries — <em>the one parse</em> both the provider's
     * mandatory approval rule and the executor use, so the call that is paused and
     * the call that is executed cannot be read differently. Empty when it carries
     * none.
     *
     * @throws IllegalArgumentException
     *             when the arguments are not a JSON object, repeat a key, or the
     *             {@value #ARG_ATTACHMENTS} value is not a list of strings — a
     *             caller treats that as "carries files": the rule gates the call,
     *             the executor refuses it
     */
    public static List<String> fileNames(String arguments) {
        JsonNode root;
        try {
            root = STRICT.readTree(arguments == null || arguments.isBlank() ? "{}" : arguments);
        } catch (Exception e) {
            throw new IllegalArgumentException("the handoff arguments are not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("the handoff arguments are not a JSON object");
        }
        JsonNode value = root.get(ARG_ATTACHMENTS);
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new IllegalArgumentException("'" + ARG_ATTACHMENTS + "' must be a list of file names");
        }
        List<String> names = new ArrayList<>(value.size());
        for (JsonNode element : value) {
            if (!element.isTextual()) {
                throw new IllegalArgumentException("'" + ARG_ATTACHMENTS + "' must be a list of file names");
            }
            names.add(element.asText());
        }
        return names;
    }

    /** The executor for {@link #specification()}. */
    public ToolExecutor executor() {
        return (ToolExecutionRequest request, Object memoryId) -> execute(request.arguments());
    }

    String execute(String arguments) {
        JsonNode args;
        try {
            args = MAPPER.readTree(arguments == null || arguments.isBlank() ? "{}" : arguments);
        } catch (Exception e) {
            return "The handoff arguments were not valid JSON. Nothing was handed off.";
        }
        String alias = text(args, ARG_TEAM);
        HandoffTarget target = HandoffPolicies.findTarget(ctx.targets(), alias);
        if (target == null) {
            return "Unknown team '" + abbreviate(alias, 60) + "'. Choose one of: "
                    + ctx.targets().stream().map(HandoffTarget::alias).collect(Collectors.joining(", ")) + ".";
        }
        if (attemptsThisTurn.incrementAndGet() > MAX_ATTEMPTS_PER_TURN) {
            return "Too many handoff attempts this turn. Stop and tell the user what is left.";
        }
        if (acceptedThisTurn.get() >= ctx.maxPerTurn()) {
            return "You have already handed off " + ctx.maxPerTurn()
                    + " piece(s) of work this turn, which is the limit. Hand off the rest next turn.";
        }
        String subject = text(args, ARG_SUBJECT);
        String description = text(args, ARG_DESCRIPTION);
        String reference = abbreviate(text(args, ARG_REFERENCE), MAX_REFERENCE_CHARS);
        Integer priority = args.hasNonNull(ARG_PRIORITY) && args.get(ARG_PRIORITY).canConvertToInt() ? args.get(ARG_PRIORITY).asInt() : null;
        if (priority == null) {
            priority = target.defaultPriority();
        }
        String artifactId = reference != null && ctx.artifactResolver() != null ? ctx.artifactResolver().apply(reference) : null;
        Bet bet;
        try {
            bet = Bet.of(text(args, ARG_HYPOTHESIS), text(args, ARG_METRIC), text(args, ARG_TARGET), text(args, ARG_REVIEW_DATE));
        } catch (IllegalArgumentException e) {
            return e.getMessage() + ". Nothing was handed off.";
        }

        // Files: into the receiving team's library with the user's confirmation, or not
        // at all.
        TeamHandoffFiles.Attacher attacher = null;
        String filesNote = "";
        TeamHandoffFiles files = ctx.files();
        if (files != null && files.offered()) {
            List<String> names;
            try {
                names = fileNames(arguments);
            } catch (IllegalArgumentException e) {
                return "Nothing was handed off: " + e.getMessage() + ".";
            }
            if (!names.isEmpty()) {
                Optional<TeamSpace> space = files.spaceFor(target);
                if (space.isEmpty()) {
                    filesNote = " No file went with it: " + files.refusalFor(target);
                } else {
                    TeamHandoffFiles.Prepared prepared = files.prepare(names);
                    if (prepared.refusal() != null) {
                        return prepared.refusal() + " Nothing was handed off.";
                    }
                    // Before the confirmation: the add of such a file asks for none.
                    Map<String, String> unread = files.unread(prepared);
                    if (!unread.isEmpty()) {
                        return "Nothing was handed off." + notAttached(unread);
                    }
                    String notMoved = files.refusalToMove(target, space.get(), prepared);
                    if (notMoved != null) {
                        return "Nothing was handed off: " + notMoved;
                    }
                    filesNote = notFoundNote(prepared.notFound());
                    if (!prepared.roots().isEmpty()) {
                        attacher = files.attacher(space.get(), prepared, ApprovedCallScope.attribution().orElseThrow());
                    }
                }
            }
        } else if (mentionsFiles(args)) {
            filesNote = " No file went with it: " + (files != null ? files.refusalFor(target) : "files cannot go with a handoff here.");
        }

        HandoffRequest request = new HandoffRequest(ctx.sourceKind(), ctx.sourceId(), ctx.sourceVersion(), ctx.sourceConversationId(),
                ctx.sourceMemberAgentId(), ctx.userId(), target.groupId(), subject, description, priority, Trigger.TOOL, null, artifactId, reference,
                ctx.hop(), ctx.lineage(), null, ctx.maxDescriptionChars(), ctx.runQuota(), bet, attacher);
        HandoffResult result = service.file(request);
        boolean filed = result.outcome() == HandoffResult.Outcome.FILED || result.outcome() == HandoffResult.Outcome.QUEUED_FOR_REVIEW;
        if (filed) {
            acceptedThisTurn.incrementAndGet();
        }
        if (attacher != null) {
            if (filed) {
                attacher.recordSharedOnward(result.handoffId(), target.groupId());
            }
            filesNote = filesReport(attacher, filed) + filesNote;
        }
        if (ctx.onOutcome() != null) {
            try {
                ctx.onOutcome().accept(new Outcome(target, result, subject));
            } catch (RuntimeException e) {
                // Bookkeeping must never turn a filed handoff into a tool failure.
            }
        }
        return result.message() + filesNote;
    }

    /** Whether the arguments carry a non-empty {@value #ARG_ATTACHMENTS} value. */
    private static boolean mentionsFiles(JsonNode args) {
        JsonNode value = args.get(ARG_ATTACHMENTS);
        return value != null && !value.isNull() && !(value.isArray() && value.isEmpty()) && !(value.isTextual() && value.asText().isBlank());
    }

    private static String notFoundNote(Map<String, String> notFound) {
        StringBuilder note = new StringBuilder();
        for (String refusal : notFound.values()) {
            note.append(' ').append(refusal);
        }
        return note.toString();
    }

    /**
     * What happened to the files: named in the handoff; or, when the handoff was
     * not filed, whether any of them moved into the team library all the same.
     */
    private static String filesReport(TeamHandoffFiles.Attacher attacher, boolean filed) {
        StringBuilder report = new StringBuilder();
        String team = attacher.team().path();
        if (!attacher.called()) {
            return " No file was moved.";
        }
        List<TeamHandoffFiles.Attached> added = attacher.attached().stream().filter(a -> !a.before()).toList();
        List<TeamHandoffFiles.Attached> before = attacher.attached().stream().filter(TeamHandoffFiles.Attached::before).toList();
        if (!added.isEmpty()) {
            report.append(filed
                    ? " Added to the document library of team " + team + " and named in the handoff: "
                    : " These files were added to the document library of team " + team + " all the same, and stay there: ").append(names(added));
        }
        if (filed && !before.isEmpty()) {
            report.append(" In the document library of team " + team + " since an earlier add, and named in the handoff: ").append(names(before));
        }
        return report.append(notAttached(attacher.refused())).toString();
    }

    private static String names(List<TeamHandoffFiles.Attached> files) {
        return files.stream().map(a -> "'" + a.displayName() + "' as " + a.name()).collect(Collectors.joining(", ")) + ".";
    }

    private static String notAttached(Map<String, String> refused) {
        StringBuilder note = new StringBuilder();
        refused.forEach((file, why) -> note.append(" Not attached: '").append(file).append("' — ").append(why)
                .append(why.endsWith(".") ? "" : "."));
        return note.toString();
    }

    private static String text(JsonNode args, String field) {
        JsonNode node = args.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }

    private static String abbreviate(String value, int max) {
        if (value == null) {
            return null;
        }
        String single = value.replaceAll("[\\p{Cntrl}]", " ").strip();
        return single.length() <= max ? single : single.substring(0, max);
    }
}
