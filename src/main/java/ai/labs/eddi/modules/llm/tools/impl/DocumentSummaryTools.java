/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService.Assembled;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService.Estimate;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService.Requested;
import ai.labs.eddi.engine.documents.summary.SummaryModel;
import ai.labs.eddi.engine.documents.summary.SummaryPrompts;
import ai.labs.eddi.engine.documents.summary.SummaryRequest;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Plan;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.PlanException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.StringUtilities;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code summarizeDocument} (WP 4b.2): the summary of a PDF in the
 * conversation, or of some of its units, made in the background by a document
 * job ({@code SummaryStage}) and cached on the document.
 * <p>
 * The tool answers in one of four ways: the cached summary; a partial summary
 * with the pages it covers, when a run stopped early; "not started" with the
 * estimate, the ceiling and the options, when the estimate is above
 * {@code documents.large.summary.maxCostPerDocument}; or that the summary was
 * started (or is being made), with its estimate, in one sentence. Before the
 * document's structure is stored the estimate is rough —
 * {@code pages × eddi.documents.estimate.tokens-per-page} — and says so.
 * <p>
 * A per-turn object, assembled only for a task whose
 * {@code documents.large.summary.llm} is set (a task without it is never
 * offered the tool). It names files through the task's {@link DocumentTools},
 * so files are found exactly as the other document tools find them. The model's
 * {@code instruction} is data in a fixed slot of the summary prompts, never a
 * template; the summary itself comes back behind the data header, because it
 * was made from the document (I11). At most
 * {@code eddi.documents.summary.max-calls-per-turn} calls per turn
 * ({@link TurnCounter}).
 *
 * @since 6.8.0
 */
@Vetoed
public class DocumentSummaryTools {

    private static final Logger LOGGER = Logger.getLogger(DocumentSummaryTools.class);

    /**
     * Step-data key prefix of an LLM task's {@code summarizeDocument} count this
     * turn; the task id follows.
     */
    public static final String KEY_SUMMARIES_PREFIX = "documents:summaries:";

    // Possessive, so a long run of parts is matched in a loop, not by recursion.
    private static final Pattern UNIT = Pattern.compile("u[0-9]++(?:\\.[0-9]++)*+");

    /**
     * The most characters of a partial summary one answer carries, as much as one
     * read of a unit returns by default
     * ({@code eddi.attachments.extraction.max-chars}).
     */
    static final int MAX_PARTIAL_CHARS = 50_000;

    private final IConversationMemory memory;
    private final IAttachmentStore store;
    private final DocumentStructureService structure;
    private final DocumentTools documentTools;
    private final DocumentSummaryService summaries;
    private final SummaryRequest template;
    private final TurnCounter calls;
    private final int maxCallsPerTurn;

    /**
     * @param template
     *            the task's summary settings, with no instruction and no units
     * @param calls
     *            the task's {@code summarizeDocument} count this turn
     * @param maxCallsPerTurn
     *            {@code eddi.documents.summary.max-calls-per-turn}
     */
    public DocumentSummaryTools(IConversationMemory memory, IAttachmentStore store, DocumentStructureService structure, DocumentTools documentTools,
            DocumentSummaryService summaries, SummaryRequest template, TurnCounter calls, int maxCallsPerTurn) {
        this.memory = Objects.requireNonNull(memory, "memory");
        this.store = Objects.requireNonNull(store, "store");
        this.structure = Objects.requireNonNull(structure, "structure");
        this.documentTools = Objects.requireNonNull(documentTools, "documentTools");
        this.summaries = Objects.requireNonNull(summaries, "summaries");
        this.template = Objects.requireNonNull(template, "template");
        this.calls = calls != null ? calls : TurnCounter.local();
        this.maxCallsPerTurn = maxCallsPerTurn;
    }

    @Tool("Summarizes a PDF in this conversation, or some of its chapters (units), in the background. Returns the summary when it "
            + "is ready. Otherwise it starts the summary, says what it is estimated to cost, and you ask again in a later turn. "
            + "If a summary stopped early, returns the finished parts with the pages they cover.")
    public String summarizeDocument(@P("File name or number from listAttachments") String file,
                                    @P(value = "What the summary should focus on; leave empty for a general summary",
                                       required = false) String instruction,
                                    @P(value = "Unit ids from describeDocument to summarize, comma-separated (e.g. u2,u3); empty for the whole document",
                                       required = false) String units) {
        DocumentTools.Lookup lookup = documentTools.lookup(file);
        if (lookup.refusal() != null) {
            return lookup.refusal();
        }
        ConversationListing.Entry root = lookup.root();
        String name = root.displayName();
        if (instruction != null && instruction.strip().length() > SummaryRequest.MAX_INSTRUCTION_CHARS) {
            return "Not summarized: the focus has " + instruction.strip().length() + " characters, and at most "
                    + SummaryRequest.MAX_INSTRUCTION_CHARS
                    + " are allowed. Say it in fewer words.";
        }
        List<String> unitIds = new ArrayList<>();
        String unitText = units;
        if ((unitText == null || unitText.isBlank()) && lookup.partText() != null) {
            unitText = lookup.partText();
        }
        if (unitText != null && !unitText.isBlank()) {
            Set<String> parsed = new LinkedHashSet<>();
            for (String raw : unitText.split("[,\\s]+")) {
                String unit = raw.strip().toLowerCase(Locale.ROOT);
                if (unit.startsWith("#")) {
                    unit = unit.substring(1);
                }
                if (unit.isEmpty()) {
                    continue;
                }
                if (!UNIT.matcher(unit).matches()) {
                    return "Not summarized: '" + DocumentTools.echo(raw) + "' is not a unit id. Use the unit ids describeDocument shows "
                            + "(for example u2,u3), or leave units empty for the whole document.";
                }
                parsed.add(unit);
            }
            if (parsed.isEmpty()) {
                return "Not summarized: '" + DocumentTools.echo(unitText) + "' names no unit. Use the unit ids describeDocument shows "
                        + "(for example u2,u3), or leave units empty for the whole document.";
            }
            if (parsed.size() > SummaryRequest.MAX_UNITS) {
                return "Not summarized: at most " + SummaryRequest.MAX_UNITS + " units can be named; name a parent unit instead of its parts.";
            }
            unitIds.addAll(parsed);
        }
        if (calls.get() >= maxCallsPerTurn) {
            return "Not summarized: at most " + maxCallsPerTurn + " summary request(s) can be made per turn. Ask again in a later turn.";
        }
        // Counted before anything is looked up: a refusal below still cost a call.
        calls.increment();
        SummaryRequest asked = template.withFocus(instruction, unitIds);
        SummaryModel model;
        try {
            model = summaries.model(asked);
        } catch (SummaryModel.Unusable e) {
            return "Summaries are not available: " + StringUtilities.endSentence(e.getMessage());
        }
        // Pinned to the version read now: a new version of the configuration is a new
        // request, never a finished job whose cache entries no longer match.
        SummaryRequest request = asked.withLlm(model.pinnedReference());
        String conversationId = memory.getConversationId();
        Optional<DocumentManifest> manifest;
        try {
            manifest = structure.availableManifest(root.rootRef(), conversationId, request.split());
        } catch (RuntimeException e) {
            if (e instanceof SelectorException unread && unread.reason() == SelectorException.Reason.UNREADABLE) {
                return "Not summarized: " + documentTools.reason(root, unread);
            }
            manifest = Optional.empty();
        }
        Optional<DocumentJob> job = summaries.job(root.rootRef(), request);
        Estimate estimate;
        Assembled sofar = null;
        if (manifest.isPresent()) {
            Plan plan;
            try {
                plan = DocumentSummaryService.plan(manifest.get(), request);
            } catch (PlanException e) {
                return "Not summarized: " + StringUtilities.endSentence(e.getMessage());
            }
            sofar = DocumentSummaryService.assemble(store, root.rootRef(), conversationId, request, model, plan);
            if (sofar.complete()) {
                return complete(name, plan, request, sofar.text(),
                        DocumentParts.unreadPages(DocumentParts.unreadWindows(store, root.rootRef(), conversationId), plan.root().firstPage(),
                                plan.root().lastPage()));
            }
            if (job.isPresent() && !job.get().state().terminal()) {
                return withPartial("The summary of '" + name + "' is being made in the background (" + state(job.get())
                        + "). Ask again in a later turn.", name, sofar);
            }
            estimate = DocumentSummaryService.estimate(plan, model, request.leafOutputTokens(),
                    node -> !DocumentSummaryService.isCached(store, root.rootRef(), conversationId,
                            DocumentSummaryService.key(request, model, plan, node)),
                    false);
        } else {
            if (job.isPresent() && !job.get().state().terminal()) {
                return "The summary of '" + name + "' is being made in the background (" + state(job.get()) + "). Ask again in a later turn.";
            }
            Integer pages = pageCount(root);
            if (pages == null) {
                String unknown = "Not summarized: the number of pages of '" + name + "' is not known yet, so its cost cannot be estimated. ";
                String processing = documentTools.pagesNotReadYet(root);
                return unknown + (processing != null ? processing : "Call describeDocument first, then ask again.");
            }
            estimate = summaries.roughEstimate(pages, request, model);
        }
        // A re-opened job keeps what it spent, and the stage counts it against the
        // ceiling.
        double prior = job.map(found -> found.progress().costUsd()).orElse(0.0);
        if (prior + estimate.usd() > request.maxCostPerDocument()) {
            return withPartial(
                    "Not started: the summary of '" + name + "' is estimated at " + estimate.formatted() + (estimate.rough() ? " (rough)" : "")
                            + (prior > 0 ? " on top of " + DocumentSummaryService.formatUsd(prior) + " already spent on it" : "")
                            + forCalls(estimate) + ", above the per-document ceiling of "
                            + DocumentSummaryService.formatUsd(request.maxCostPerDocument())
                            + ". Summarize fewer units (describeDocument lists them), or ask for the ceiling "
                            + "(documents.large.summary.maxCostPerDocument) to be raised.",
                    name, sofar);
        }
        String previous = job.isPresent() && job.get().state() == DocumentJob.State.FAILED && job.get().reason() != null
                ? " The last attempt ended: " + job.get().reason()
                : "";
        Requested requested = summaries.request(root.rootRef(), conversationId, memory.getUserId(), request);
        if (requested.refusal() != null) {
            return withPartial("Not started: " + requested.refusal() + previous, name, sofar);
        }
        if (requested.job().state().terminal()) {
            // A finished job whose summary is not all there (its files were removed). The
            // same request is the same job, which is not run again.
            return withPartial(
                    "The summary job of '" + name + "' has finished, but its summary is not complete in storage, and asking for the same "
                            + "summary again cannot rebuild it. Ask with another focus or other units to have a new one made.",
                    name, sofar);
        }
        String cost = estimate.priced()
                ? "estimated at " + estimate.formatted() + (estimate.rough() ? " (rough, before the document is read)" : "")
                        + forCalls(estimate)
                : "its cost is not known (the summary model has no price)";
        return withPartial("The summary of '" + name + "' was started in the background (" + state(requested.job()) + "), " + cost
                + "; ask again in a later turn to get it." + previous, name, sofar);
    }

    /**
     * {@code " for 47 model calls"}; nothing for a rough estimate. Before the
     * document is read its units are not known, and the fewest it could have (what
     * a rough estimate is priced with) is not how many calls the run will make.
     */
    private static String forCalls(Estimate estimate) {
        return estimate.rough() ? "" : " for " + DocumentSummaryService.modelCalls(estimate.calls());
    }

    private Integer pageCount(ConversationListing.Entry root) {
        try {
            Integer recorded = store.pageCount(root.rootRef(), memory.getConversationId());
            if (recorded != null) {
                return recorded;
            }
            return DocumentParts.outline(store, root.rootRef(), memory.getConversationId()).map(PdfStructureExtractor.OutlinePart::pageCount)
                    .orElse(null);
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("summarizeDocument could not read a page count in conversation '%s': %s",
                    LogSanitizer.sanitize(memory.getConversationId()), e.getClass().getSimpleName());
            return null;
        }
    }

    private static String state(DocumentJob job) {
        return switch (job.state()) {
            case QUEUED -> job.delayed() ? "delayed: " + DocumentProcessing.delay(job) : "queued";
            case RUNNING -> "running";
            default -> job.state().name().toLowerCase(Locale.ROOT);
        };
    }

    private static String complete(String name, Plan plan, SummaryRequest request, String text, String unreadPages) {
        StringBuilder out = new StringBuilder("Summary of '").append(name).append("', pages ").append(plan.root().pages());
        if (!request.units().isEmpty()) {
            out.append(" (units ").append(String.join(", ", request.units())).append(')');
        }
        out.append(".\n").append(DocumentTools.DATA_HEADER).append('\n');
        out.append("<<<summary>>>\n").append(SummaryPrompts.neutralized(text)).append("\n<<<end of summary>>>");
        if (unreadPages != null) {
            out.append("\nPages ").append(unreadPages).append(" could not be read from the PDF, so the summary does not cover them.");
        }
        return out.toString();
    }

    /** {@code head}, followed by the partial summary when anything is cached. */
    private static String withPartial(String head, String name, Assembled sofar) {
        if (sofar == null || !sofar.any()) {
            return head;
        }
        return head + "\nPartial summary of '" + name + "' so far: it covers pages " + String.join(", ", sofar.covered())
                + (sofar.missing().isEmpty() ? "" : "; not yet covered: pages " + String.join(", ", sofar.missing())) + ".\n"
                + DocumentTools.DATA_HEADER + "\n<<<summary>>>\n" + SummaryPrompts.neutralized(capped(sofar.text())) + "\n<<<end of summary>>>";
    }

    /** A partial summary cut at {@link #MAX_PARTIAL_CHARS}, saying so. */
    static String capped(String text) {
        if (text.length() <= MAX_PARTIAL_CHARS) {
            return text;
        }
        return text.substring(0, MAX_PARTIAL_CHARS) + "\n(The partial summary was cut at " + MAX_PARTIAL_CHARS
                + " characters; summarize fewer units to see the rest.)";
    }
}
