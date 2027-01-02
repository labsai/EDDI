/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.index.DocumentIndexing;
import ai.labs.eddi.engine.documents.search.LexicalDocumentSearch;
import ai.labs.eddi.engine.documents.search.SemanticDocumentSearch;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService;
import ai.labs.eddi.engine.documents.summary.SummaryRequest;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.FileHandOn;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.DocumentImageTools;
import ai.labs.eddi.modules.llm.tools.impl.DocumentSummaryTools;
import ai.labs.eddi.modules.llm.tools.impl.DocumentTableTools;
import ai.labs.eddi.modules.llm.tools.impl.DocumentTools;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * {@code describeDocument}, {@code readDocumentUnit} and {@code searchDocument}
 * — the document tools of an LLM task whose {@code documents.structure} is not
 * {@code OFF} — and {@code extractDocumentImages} when it also takes images
 * from documents: its {@code documents.images.mode} is set, or
 * {@code images.pageRender} or {@code tables.image} is other than
 * {@code NEVER}.
 * <p>
 * <b>Gated by absence (I8).</b> The tools are assembled only when the task's
 * effective {@code documents.structure} is not {@code OFF} <em>and</em> the
 * conversation's memory shows a stored PDF on this turn or an earlier one, or
 * the turn can open a library document ({@link #withOpenableFiles}): a file
 * opened while the turn runs is read on the same turn, and a run with a single
 * turn has no other. The gate reads configuration and memory only — a turn
 * without a PDF never reaches the attachment store or the structure service.
 * Like {@code readAttachment}, the tools are part of document support, not a
 * configurable built-in: neither {@code enableBuiltInTools} nor the whitelist
 * governs them.
 * <p>
 * A per-turn provider like {@link AttachmentToolsProvider}, not an entry of
 * {@link BuiltinToolsProvider}'s catalog: that catalog holds stateless
 * singletons, and these tools are bound to one conversation. Assembled just
 * before {@link AttachmentToolsProvider}, which stays the last of the
 * conversation-file sources. Its source tag is {@code builtin}, so a tool of
 * the same name from an httpcall, MCP or A2A source — merged later — is dropped
 * with a WARN by the registry's first-wins rule.
 * <p>
 * The unit ids the tools show belong to the task's split configuration, the
 * same {@link DocumentStructureService#splitConfig} that
 * {@code converseWithAgent} shares parts under.
 *
 * @since 6.7.0
 */
class DocumentToolsProvider implements ToolSourceProvider {

    private static final Logger LOGGER = Logger.getLogger(DocumentToolsProvider.class);

    private static final String PDF = "application/pdf";

    private final IAttachmentStore attachmentStore;
    private final DocumentStructureService structureService;
    private final AttachmentTextExtractor textExtractor;
    private final DocumentSettings settings;
    /**
     * Where the background reading of a large document stands; {@code null}: the
     * tools read every document in the turn, as before large documents.
     */
    private DocumentProcessing processing;
    /** {@code searchDocument}'s search; {@code null}: unmetered. */
    private LexicalDocumentSearch search;
    /** Semantic search; {@code null}: every search is lexical. */
    private SemanticDocumentSearch semanticSearch;
    private DocumentIndexing indexing;
    /** The background summary; {@code null}: no {@code summarizeDocument}. */
    private DocumentSummaryService summaries;
    /** Whether a file can arrive while the turn runs. */
    private boolean openableFiles;

    /**
     * Any {@code null} collaborator means no document tools: direct construction in
     * tests, or a deployment without an attachment store.
     */
    DocumentToolsProvider(IAttachmentStore attachmentStore, DocumentStructureService structureService,
            AttachmentTextExtractor textExtractor, DocumentSettings settings) {
        this.attachmentStore = attachmentStore;
        this.structureService = structureService;
        this.textExtractor = textExtractor;
        this.settings = settings;
    }

    /** The processing of large documents. Returns this provider. */
    DocumentToolsProvider withProcessing(DocumentProcessing processing) {
        this.processing = processing;
        return this;
    }

    /**
     * The search behind {@code searchDocument}; {@code null} searches unmetered.
     * Returns this provider.
     */
    DocumentToolsProvider withSearch(LexicalDocumentSearch search) {
        this.search = search;
        return this;
    }

    /**
     * Semantic search for documents indexed in the task's document index;
     * {@code null} keeps every search lexical. Returns this provider.
     */
    DocumentToolsProvider withSemanticSearch(SemanticDocumentSearch semanticSearch, DocumentIndexing indexing) {
        this.semanticSearch = semanticSearch;
        this.indexing = indexing;
        return this;
    }

    /**
     * The background summary behind {@code summarizeDocument}; {@code null} offers
     * no summary tool. Returns this provider.
     */
    DocumentToolsProvider withSummaries(DocumentSummaryService summaries) {
        this.summaries = summaries;
        return this;
    }

    /**
     * Whether the turn is offered {@code openLibraryDocument}: the tools are then
     * assembled before there is a PDF. They look the file up when they are called.
     * Returns this provider.
     */
    DocumentToolsProvider withOpenableFiles(boolean openableFiles) {
        this.openableFiles = openableFiles;
        return this;
    }

    @Override
    public String source() {
        return "builtin";
    }

    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        List<Object> tools = new ArrayList<>();
        addDocumentToolsIfEnabled(tools, ctx.task(), ctx.memory());
        if (tools.isEmpty()) {
            return ToolContribution.empty();
        }
        var reflected = ToolObjectReflector.reflect(tools);
        return new ToolContribution(reflected.specs(), reflected.executors(), reflected.toolSources(), Map.of(),
                List.of(), reflected.toolCanonicalNames());
    }

    /**
     * Adds the document tools when the gate holds; otherwise adds nothing.
     */
    void addDocumentToolsIfEnabled(List<Object> tools, LlmConfiguration.Task task, IConversationMemory memory) {
        if (attachmentStore == null || structureService == null || textExtractor == null || task == null || memory == null
                || memory.getCurrentStep() == null) {
            return;
        }
        EffectiveDocumentsConfig effective;
        try {
            effective = EffectiveDocumentsConfig.resolve(task.getDocuments(), settings != null ? settings : DocumentSettings.none())
                    .withContextLimit(task.getMaxContextTokens());
        } catch (RuntimeException e) {
            LOGGER.warnf("The documents block of LLM task '%s' could not be resolved (%s); no document tools this turn",
                    sanitize(String.valueOf(task.getId())), e.getClass().getSimpleName());
            return;
        }
        if (effective.structure() == EffectiveDocumentsConfig.Structure.OFF || !openableFiles && !hasPdf(memory)) {
            return;
        }
        int maxReads = settings != null ? settings.toolsMaxReadsPerTurn() : DocumentSettings.DEFAULT_TOOLS_MAX_READS_PER_TURN;
        String taskId = task.getId() != null ? task.getId() : "default";
        var split = DocumentStructureService.splitConfig(effective.split());
        var documentTools = new DocumentTools(memory, attachmentStore, structureService, textExtractor, split,
                TurnCounter.onStep(memory, DocumentTools.KEY_READS_PREFIX + taskId), maxReads)
                .withFileHandOn(FileHandOn.of(memory, task.getId()));
        documentTools.withLargeDocuments(processing, effective.large(),
                settings != null ? settings.attachmentMaxSizeBytes() : DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES);
        documentTools.withSearch(search, TurnCounter.onStep(memory, DocumentTools.KEY_SEARCHES_PREFIX + taskId),
                settings != null ? settings.toolsMaxSearchesPerTurn() : DocumentSettings.DEFAULT_TOOLS_MAX_SEARCHES_PER_TURN,
                settings != null ? settings.searchMaxScanBytes() : DocumentSettings.DEFAULT_SEARCH_MAX_SCAN_BYTES);
        if (semanticSearch != null && indexing != null) {
            documentTools.withSemanticSearch(semanticSearch, indexing,
                    indexing.indexFor(effective.index() != null ? effective.index().rag() : null, memory.getAgentId()).orElse(null));
        }
        tools.add(documentTools);
        // summarizeDocument exists only for a task that names a summary model, and
        // only where summary jobs can run.
        if (summaries != null && processing != null && effective.large() != null && effective.large().summary() != null
                && effective.large().summary().llm() != null) {
            int maxSummaries = settings != null ? settings.summaryMaxCallsPerTurn() : DocumentSettings.DEFAULT_SUMMARY_MAX_CALLS_PER_TURN;
            tools.add(new DocumentSummaryTools(memory, attachmentStore, structureService, documentTools, summaries,
                    summaryTemplate(effective, memory.getAgentId()), TurnCounter.onStep(memory, DocumentSummaryTools.KEY_SUMMARIES_PREFIX + taskId),
                    maxSummaries));
        }
        // extractDocumentImages exists only for a task that takes images from
        // documents: without images.mode, pageRender or tables.image the blocks hold
        // no image to extract.
        if (DocumentForwardPlanner.withImages(effective)) {
            int maxExtractions = settings != null
                    ? settings.toolsMaxImageExtractionsPerTurn()
                    : DocumentSettings.DEFAULT_TOOLS_MAX_IMAGE_EXTRACTIONS_PER_TURN;
            tools.add(new DocumentImageTools(memory, attachmentStore, structureService, documentTools, split, effective.images(),
                    effective.tables(), TurnCounter.onStep(memory, DocumentImageTools.KEY_EXTRACTIONS_PREFIX + taskId), maxExtractions));
        }
        // exportTable exists only where tables are detected: the operator has not
        // turned them off and the task has a table format.
        DocumentSettings resolved = settings != null ? settings : DocumentSettings.none();
        if (effective.tables() != null && effective.tables().format() != null && resolved.tablesEnabled()) {
            tools.add(new DocumentTableTools(memory, structureService, documentTools, split, effective.tables(),
                    TurnCounter.onStep(memory, DocumentTableTools.KEY_EXPORTS_PREFIX + taskId), resolved.toolsMaxTableExportsPerTurn()));
        }
    }

    /**
     * The task's summary settings as a request without a focus or units: the model,
     * the task's split (whose units the summary follows) and the limits.
     */
    static SummaryRequest summaryTemplate(EffectiveDocumentsConfig effective, String agentId) {
        var summary = effective.large().summary();
        var split = DocumentStructureService.splitConfig(effective.split());
        return new SummaryRequest(SummaryRequest.VERSION, summary.llm(), agentId, split.strategy().name(), split.pagesPerUnit(),
                split.maxUnitTokens(), split.minUnitTokens(), split.maxUnits(), summary.leafOutputTokens(), summary.reduceFanIn(),
                summary.maxLevels(), summary.maxParallelUnits(), summary.maxCostPerDocument(), null, List.of());
    }

    /**
     * Whether memory shows a stored PDF on this turn or an earlier one — the
     * memory-only scan {@code readAttachment} uses, narrowed to PDFs. Files of a
     * turn an input guardrail refused do not count.
     */
    static boolean hasPdf(IConversationMemory memory) {
        var currentStep = memory.getCurrentStep();
        if (currentStep != null) {
            // Exact-match read: "attachments" is a prefix of attachments:extracts etc.
            IData<List<?>> current = currentStep.getData(MemoryKeys.ATTACHMENTS);
            if (current != null && AttachmentContextExtractor.attachmentsFrom(current.getResult()).stream()
                    .anyMatch(DocumentToolsProvider::isStoredPdf)) {
                return true;
            }
        }
        return AttachmentContextExtractor.attachmentsFromPreviousTurns(memory).stream().anyMatch(DocumentToolsProvider::isStoredPdf);
    }

    private static boolean isStoredPdf(Attachment attachment) {
        return attachment.getStorageRef() != null && attachment.getMimeType() != null
                && attachment.getMimeType().strip().toLowerCase(Locale.ROOT).startsWith(PDF);
    }
}
