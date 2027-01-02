/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.AssignmentMode;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskAttachmentRef;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskDefinition;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.api.IGroupConversationService.DiscussionRefusedException;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople.GroupLookup;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople.Ruling;
import ai.labs.eddi.engine.internal.groups.DocumentSplitEstimator.Estimate;
import ai.labs.eddi.engine.internal.groups.DocumentSplitEstimator.MemberPriceLookup;
import ai.labs.eddi.engine.internal.groups.DocumentSplitEstimator.UnitCall;
import ai.labs.eddi.engine.internal.groups.DocumentSplitPlanner.Plan;
import ai.labs.eddi.engine.internal.groups.DocumentSplitPlanner.PlannedUnit;
import ai.labs.eddi.engine.internal.groups.EffectiveDocumentSplit.AssignmentKind;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.utils.LogSanitizer;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * The {@code documentSplit} task source (WP 3.2): when a group's split runs,
 * one task per chapter of the discussion's single stored PDF, in document
 * order, with no LLM planning — or a refusal before any model call.
 * <ol>
 * <li>The discussion must hold <b>exactly one stored PDF</b>. Zero or several:
 * a note, and the split contributes nothing (the group behaves as without
 * it).</li>
 * <li>A file owned by a personal or team library is refused when the discussion
 * reaches a person outside its owner ({@link DiscussionPeople}): a USER file's
 * people must be its owner; a TEAM file refuses anybody until team membership
 * can be verified (fail closed).</li>
 * <li>The manifest under the group's split ({@link StructureAvailability}); its
 * leaf chapters are fitted to the team ({@link DocumentSplitPlanner}).</li>
 * <li>Each task's description is the author's {@code perUnitInstruction}
 * rendered on the runtime engine with the chapter's title, its pages and the
 * file name as <em>values</em> — never as template source. Its file part is the
 * chapter's pages (with the chapter id when not merged), resolved when the task
 * is created like any configured task's part.</li>
 * <li>The cost of the chapter turns is estimated
 * ({@link DocumentSplitEstimator}); above {@code protocol.maxCostPerDiscussion}
 * (minus what was already spent) the run is refused with both numbers.</li>
 * </ol>
 * Nothing from the document (titles, the file name) is written to a log line.
 *
 * @since 6.7.0
 */
public class DocumentSplitSource {

    private static final Logger LOGGER = Logger.getLogger(DocumentSplitSource.class);

    static final String PDF = "application/pdf";

    /** Who owns a stored file; the seam the HUMAN-member rule reads. */
    @FunctionalInterface
    public interface OwnerLookup {
        OwnerRef ownerOf(String storageRef, String conversationId) throws AttachmentStoreException;
    }

    /**
     * What the split contributes to a discussion's task list.
     *
     * @param tasks
     *            the chapter tasks, in document order; empty when the split did not
     *            run or contributed nothing
     * @param notes
     *            what the transcript says about it (why it did not run, what was
     *            merged, the estimate)
     * @param ran
     *            whether the split produced tasks
     * @param chapters
     *            where each task's chapter sits in the document, aligned with
     *            {@code tasks} (WP 3.3: the ordered merge reads it); empty when the
     *            split produced no tasks
     */
    public record Outcome(List<TaskDefinition> tasks, List<String> notes, boolean ran, List<Chapter> chapters) {

        public Outcome {
            tasks = List.copyOf(tasks);
            notes = List.copyOf(notes);
            chapters = chapters != null ? List.copyOf(chapters) : List.of();
            if (!chapters.isEmpty() && chapters.size() != tasks.size()) {
                throw new IllegalArgumentException("one chapter per task");
            }
        }

        public Outcome(List<TaskDefinition> tasks, List<String> notes, boolean ran) {
            this(tasks, notes, ran, List.of());
        }

        static final Outcome OFF = new Outcome(List.of(), List.of(), false);

        static Outcome note(String note) {
            return new Outcome(List.of(), List.of(note), false);
        }
    }

    /**
     * Where a chapter task's chapter sits in the document (WP 3.3).
     *
     * @param order
     *            its position, 0 = first
     * @param label
     *            {@code u3}, or {@code u3–u5} for merged chapters
     * @param title
     *            the title as shown to members, already made safe
     * @param pages
     *            the authoritative page range, {@code "12-19"}
     */
    public record Chapter(int order, String label, String title, String pages) {
    }

    private final Supplier<DocumentStructureService> structure;
    private final Supplier<DocumentSettings> settings;
    private final StructureAvailability availability;
    private final OwnerLookup owners;
    private final GroupLookup nestedGroups;
    private final MemberPriceLookup prices;
    private final ITemplatingEngine templatingEngine;

    /**
     * @param structure
     *            the document structure service, read lazily; may supply
     *            {@code null}
     * @param settings
     *            the operator's document settings, read lazily; may supply
     *            {@code null} (the built-in defaults)
     * @param availability
     *            where manifests come from
     * @param owners
     *            who owns a file; {@code null} treats every owner as unknown
     * @param nestedGroups
     *            reads a nested group, for its HUMAN members; {@code null} reads
     *            none
     * @param prices
     *            the members' model prices; {@code null} knows none
     * @param templatingEngine
     *            the runtime template engine the instruction is rendered on
     */
    public DocumentSplitSource(Supplier<DocumentStructureService> structure, Supplier<DocumentSettings> settings,
            StructureAvailability availability, OwnerLookup owners, GroupLookup nestedGroups, MemberPriceLookup prices,
            ITemplatingEngine templatingEngine) {
        this.structure = Objects.requireNonNull(structure, "structure");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.availability = Objects.requireNonNull(availability, "availability");
        this.owners = owners;
        this.nestedGroups = nestedGroups;
        this.prices = prices != null ? prices : MemberPriceLookup.NONE;
        this.templatingEngine = templatingEngine;
    }

    /** The group's {@code documentSplit}, resolved. */
    public EffectiveDocumentSplit effective(AgentGroupConfiguration config) {
        DocumentSettings current;
        try {
            current = settings.get();
        } catch (RuntimeException e) {
            current = null;
        }
        return EffectiveDocumentSplit.resolve(config == null ? null : config.getDocumentSplit(),
                current != null ? current : DocumentSettings.none());
    }

    /**
     * The split the group's own file parts are resolved under: its
     * {@code documentSplit.split}, or {@code null} when the group has no
     * {@code documentSplit} block — the caller then keeps the deployment's split,
     * exactly as before the block existed.
     */
    public SplitConfig groupSplit(AgentGroupConfiguration config) {
        var block = config == null ? null : config.getDocumentSplit();
        // A block that neither runs nor names a split leaves the configured tasks'
        // numbering alone.
        if (block == null || (!Boolean.TRUE.equals(block.enabled()) && block.split() == null)) {
            return null;
        }
        return effective(config).split();
    }

    /**
     * The chapter tasks for {@code gc}, or why there are none.
     *
     * @throws GroupDiscussionException
     *             when the run is refused: a HUMAN member outside the file's owner,
     *             no member that can take a chapter, a team too small for the
     *             document, or an estimate above the cost ceiling. Thrown before
     *             any task is filed and before any model call
     */
    public Outcome plan(GroupConversation gc, AgentGroupConfiguration config) throws GroupDiscussionException {
        return plan(gc, config, config == null ? null : config.getProtocol());
    }

    /**
     * As {@link #plan(GroupConversation, AgentGroupConfiguration)}, with the
     * protocol the discussion runs under — its {@code maxCostPerDiscussion} is the
     * effective ceiling (a nested discussion's is the tighter of its own and what
     * its parent had left).
     */
    public Outcome plan(GroupConversation gc, AgentGroupConfiguration config, ProtocolConfig protocol) throws GroupDiscussionException {
        EffectiveDocumentSplit split = effective(config);
        if (!split.runs()) {
            return Outcome.OFF;
        }
        for (String warning : split.warnings()) {
            LOGGER.warnf("Group conversation '%s': %s", LogSanitizer.sanitize(gc.getId()), warning);
        }

        List<Attachment> attachments = gc.getAttachments() != null ? gc.getAttachments() : List.of();
        List<Integer> pdfs = new ArrayList<>();
        for (int i = 0; i < attachments.size(); i++) {
            if (isStoredPdf(attachments.get(i))) {
                pdfs.add(i);
            }
        }
        if (pdfs.size() != 1) {
            return Outcome.note("Document split did not run: it needs exactly one stored PDF among the discussion's files, and there "
                    + (pdfs.isEmpty() ? "is none" : "are " + pdfs.size()) + ".");
        }
        int index = pdfs.getFirst();
        Attachment file = attachments.get(index);

        // A file a parent task passed down with a page range is already a part: its
        // chapters, titles and estimate would be derived from the whole document, so
        // the split steps aside and the part is handled by the ordinary task path.
        AttachmentSelector handedDown = AttachmentSelector.fromAttachment(file);
        if (handedDown != null && handedDown.pages() != null) {
            return Outcome.note("Document split did not run: the file was handed down as a part of a larger document.");
        }

        refuseHumanOutsideOwner(gc, config, file);

        List<String> takers = takers(config, split);
        if (takers.isEmpty()) {
            throw new GroupDiscussionException("Document split refused: " + (split.assignment().kind() == AssignmentKind.ROLE
                    ? "no member other than a HUMAN one has the role '" + split.assignment().role() + "'"
                    : "the group has no member other than HUMAN ones to take a chapter"));
        }

        DocumentManifest manifest;
        try {
            manifest = availability.manifest(file.getStorageRef(), gc.getId(), split.split(), split.waitForStructure());
        } catch (SelectorException e) {
            // Model-safe: names no reference and quotes nothing from the document.
            LOGGER.infof("Document split of group conversation '%s' did not run: %s", LogSanitizer.sanitize(gc.getId()), e.reason().tag());
            return Outcome.note("Document split did not run: the document's structure could not be read (" + e.getMessage() + ").");
        } catch (RuntimeException e) {
            LOGGER.warnf("Document split of group conversation '%s' did not run: %s", LogSanitizer.sanitize(gc.getId()),
                    e.getClass().getSimpleName());
            return Outcome.note("Document split did not run: the document's structure could not be read.");
        }
        List<DocumentUnit> leaves = manifest == null ? List.of() : manifest.leaves();
        if (leaves.isEmpty()) {
            return Outcome.note("Document split did not run: the document has no chapters to split by.");
        }

        Plan plan = DocumentSplitPlanner.plan(leaves, takers, split.maxUnitsPerMember(), split.split().maxUnitTokens());
        if (plan.refused()) {
            throw new GroupDiscussionException("Document split refused: " + plan.refusal());
        }

        String documentName = documentName(file);
        List<TaskDefinition> tasks = new ArrayList<>(plan.units().size());
        List<UnitCall> calls = new ArrayList<>(plan.units().size());
        List<Chapter> chapters = new ArrayList<>(plan.units().size());
        for (PlannedUnit unit : plan.units()) {
            chapters.add(new Chapter(unit.order(), unit.label(), unit.title(), unit.pages()));
            String description = render(split.perUnitInstruction(), unit, documentName, gc);
            // The planner assigns: the member id is the assignee, the mode is ROLE so a
            // group whose default is BID does not put chapters up for auction.
            tasks.add(new TaskDefinition(unit.label() + " — " + unit.title(), description, unit.assigneeId(), List.of(), unit.order(),
                    AssignmentMode.ROLE, List.of(new TaskAttachmentRef(index, unit.unit(), unit.pages())), null));
            calls.add(new UnitCall(unit.assigneeId(), unit.estimatedTokens(), description.length()));
        }

        List<String> notes = new ArrayList<>();
        notes.add(plan.merged()
                ? "Document split: merged %d chapters into %d tasks to fit the team (%d members × maxUnitsPerMember %d)."
                        .formatted(plan.chapters(), plan.units().size(), takers.size(), split.maxUnitsPerMember())
                : "Document split: %d chapter tasks, one per chapter.".formatted(plan.units().size()));

        Estimate estimate = DocumentSplitEstimator.estimate(calls, prices);
        notes.add(estimateNote(estimate, protocol));
        refuseOverCeiling(gc, protocol, estimate, plan.units().size());

        LOGGER.infof("Document split of group conversation '%s': %d chapters, %d tasks", LogSanitizer.sanitize(gc.getId()), plan.chapters(),
                plan.units().size());
        return new Outcome(tasks, notes, true, chapters);
    }

    /** Whether {@code attachment} is a stored PDF — the only kind with chapters. */
    static boolean isStoredPdf(Attachment attachment) {
        if (attachment == null || attachment.getStorageRef() == null || attachment.getStorageRef().isBlank()) {
            return false;
        }
        String mime = attachment.getMimeType();
        if (mime == null) {
            return false;
        }
        int params = mime.indexOf(';');
        return (params >= 0 ? mime.substring(0, params) : mime).strip().toLowerCase(Locale.ROOT).equals(PDF);
    }

    /**
     * The members that take chapters, in member order: for {@code ROUND_ROBIN}
     * every member that is not HUMAN, without the moderator unless no one else is
     * left (as configured tasks are handed out); for {@code ROLE:<name>} the
     * non-HUMAN members of that role.
     */
    static List<String> takers(AgentGroupConfiguration config, EffectiveDocumentSplit split) {
        List<GroupMember> agents = GroupHumanTasks.nonHuman(config.getMembers());
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        if (split.assignment().kind() == AssignmentKind.ROLE) {
            String role = split.assignment().role();
            agents.stream().filter(m -> m.agentId() != null && role.equalsIgnoreCase(m.role())).forEach(m -> ids.add(m.agentId()));
        } else {
            String moderator = config.getModeratorAgentId();
            agents.stream().filter(m -> m.agentId() != null && !m.agentId().equals(moderator)).forEach(m -> ids.add(m.agentId()));
            if (ids.isEmpty()) {
                agents.stream().filter(m -> m.agentId() != null).forEach(m -> ids.add(m.agentId()));
            }
        }
        return List.copyOf(ids);
    }

    /**
     * B6 of the design: a file in a personal or team library does not reach a
     * person outside its owner through a discussion. A file the discussion owns has
     * no such rule, so the nested groups are not read for it.
     */
    private void refuseHumanOutsideOwner(GroupConversation gc, AgentGroupConfiguration config, Attachment file)
            throws GroupDiscussionException {
        OwnerRef owner = ownerOf(gc, file);
        if (owner != null && owner.scope() == OwnerScope.CONVERSATION) {
            return;
        }
        Ruling ruling = DiscussionPeople.of(config, gc.getGroupId(), nestedGroups, gc.runsAsMembersTurn()).with(gc)
                .mayReceiveLibraryFile(() -> owner);
        // Only a member of this group is named: its readers may not know who is in a
        // nested group or who may be asked.
        String who = ruling.person() != null && ruling.person().displayName() != null
                ? "HUMAN member '" + ruling.person().displayName() + "'"
                : "a person the discussion includes or may ask";
        switch (ruling.verdict()) {
            case ALLOWED -> {
                // Nobody outside its owner.
            }
            case PEOPLE_UNKNOWN -> throw new GroupDiscussionException(
                    "Document split refused: the document is in a library or its owner could not be determined, and a nested group could not be "
                            + "read to see whom the document would reach");
            // Fail closed: without knowing the owner, a person cannot be shown to be it.
            case OWNER_UNKNOWN -> throw new GroupDiscussionException(
                    "Document split refused: the owner of the document could not be determined, and the discussion includes or may ask a person");
            case TEAM_FILE -> throw new GroupDiscussionException(
                    "Document split refused: the document is in a team library, and team membership of " + who
                            + " cannot be verified in this version");
            case NOT_THE_OWNER -> throw new GroupDiscussionException(
                    "Document split refused: the document is in a personal library, and " + who + " is not its owner");
        }
    }

    /** The file's owner, or {@code null} when it cannot be read. */
    private OwnerRef ownerOf(GroupConversation gc, Attachment file) {
        try {
            return owners != null ? owners.ownerOf(file.getStorageRef(), gc.getId()) : null;
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("The owner of a document could not be read: %s", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * The instruction with the chapter's values filled in. Rendered on the runtime
     * engine with the values as data; the author's text is the only template
     * source, and it was checked at save time to use only the three placeholders.
     */
    private String render(String instruction, PlannedUnit unit, String documentName, GroupConversation gc) {
        Map<String, Object> unitData = new LinkedHashMap<>();
        unitData.put("title", unit.title());
        unitData.put("pages", unit.pages());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("unit", unitData);
        data.put("document", Map.of("name", documentName));
        if (templatingEngine != null) {
            try {
                String rendered = templatingEngine.processTemplate(instruction, data, ITemplatingEngine.TemplateMode.TEXT);
                if (rendered != null && !rendered.isBlank()) {
                    return rendered;
                }
            } catch (ITemplatingEngine.TemplateEngineException | RuntimeException e) {
                LOGGER.warnf("Group conversation '%s': the documentSplit instruction could not be rendered (%s); the plain text is used",
                        LogSanitizer.sanitize(gc.getId()), e.getClass().getSimpleName());
            }
        }
        // Plain substitution, values as text: nothing is evaluated.
        return instruction.replace("{unit.title}", unit.title()).replace("{unit.pages}", unit.pages()).replace("{document.name}", documentName);
    }

    /**
     * The file name, made safe to show like a title; "the document" without one.
     */
    static String documentName(Attachment file) {
        String name = DocumentSplitPlanner.safeTitle(file.getFileName());
        return name != null ? name : "the document";
    }

    private static String estimateNote(Estimate estimate, ProtocolConfig protocol) {
        Double ceiling = ceiling(protocol);
        String limit = ceiling != null ? " (protocol.maxCostPerDiscussion " + DocumentSplitEstimator.formatUsd(ceiling) + ")" : "";
        if (estimate.complete()) {
            return "Estimated cost of the chapter turns: " + estimate.formatted() + limit + ".";
        }
        return "Estimated cost of the chapter turns: unknown for " + estimate.unpricedMembers().size() + " member(s) whose model is not "
                + "priced" + (estimate.usd() > 0 ? "; " + estimate.formatted() + " for the rest" : "") + limit + ". The run proceeds.";
    }

    private static void refuseOverCeiling(GroupConversation gc, ProtocolConfig protocol, Estimate estimate, int tasks)
            throws GroupDiscussionException {
        Double ceiling = ceiling(protocol);
        if (ceiling == null) {
            return;
        }
        double spent = Math.max(0.0, gc.getTotalCost());
        if (spent + estimate.usd() > ceiling) {
            // Typed: a deterministic refusal the caller is answered with (409 + the id),
            // not a crash.
            throw new DiscussionRefusedException(gc.getId(),
                    ("Document split refused before any model call: the %d chapter tasks are estimated at %s, "
                            + "above protocol.maxCostPerDiscussion of %s%s").formatted(tasks, estimate.formatted(),
                                    DocumentSplitEstimator.formatUsd(ceiling),
                                    spent > 0 ? " with " + DocumentSplitEstimator.formatUsd(spent) + " already spent" : ""));
        }
    }

    /** The ceiling, as the engine reads it: a non-positive value is none. */
    private static Double ceiling(ProtocolConfig protocol) {
        Double ceiling = protocol != null ? protocol.maxCostPerDiscussion() : null;
        return ceiling != null && ceiling > 0 && Double.isFinite(ceiling) ? ceiling : null;
    }
}
