/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.StoredFileProblem;
import ai.labs.eddi.engine.documents.DocumentCard;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.ReadTime;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.documents.SelectorResolver;
import ai.labs.eddi.engine.documents.UnitBlocks;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.OutlinePart;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.PagesTooLargeException;
import ai.labs.eddi.modules.ingestion.extract.PdfSliceBuilder;
import ai.labs.eddi.modules.ingestion.extract.PdfSliceBuilder.SliceTooLargeException;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.EmbeddedFileInfo;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.llm.capability.ModelCapabilityService;
import ai.labs.eddi.modules.llm.governance.ToolResultProvenance;
import ai.labs.eddi.modules.llm.impl.DocumentContentAssembler.ForwardBudget;
import ai.labs.eddi.modules.llm.impl.DocumentContentAssembler.LoadedImage;
import ai.labs.eddi.modules.llm.impl.DocumentContentAssembler.UnitHeader;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Form;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Sizes;
import ai.labs.eddi.modules.llm.tools.UnreachableTargetException;
import ai.labs.eddi.modules.llm.tools.UrlValidationUtils.HostResolver;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor.AttachmentExtractionException;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.StringUtilities;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;

import static ai.labs.eddi.engine.memory.MemoryKeys.ATTACHMENTS;
import static ai.labs.eddi.engine.memory.MemoryKeys.ATTACHMENT_ERRORS;
import static ai.labs.eddi.engine.memory.MemoryKeys.ATTACHMENT_EXTRACTS;
import static ai.labs.eddi.engine.memory.MemoryKeys.ATTACHMENTS_PROCESSING;
import static ai.labs.eddi.modules.llm.tools.UrlValidationUtils.validateUrl;

/**
 * The single place attachments become langchain4j {@link Content} on the
 * outgoing user message. Replaces the image-only
 * {@code MultimodalMessageEnhancer} and the divergent handling in
 * {@code convertMessage}.
 * <p>
 * Per attachment it resolves bytes from any source (stored blob, URL, inline
 * base64) under uniform per-file and aggregate byte caps, gates on
 * {@link ModelCapabilityService}, and emits the right content:
 * <ul>
 * <li>{@code image/*} → {@link ImageContent} when the model has vision (URL
 * kept as-is when the provider fetches URLs, otherwise downloaded and inlined),
 * else a metadata note.</li>
 * <li>{@code application/pdf} → native {@link PdfFileContent} when the model
 * supports documents, else PDFBox text extraction inlined as
 * {@link TextContent}. A stored PDF that names a page range (an
 * {@link AttachmentSelector} part) sends only those pages: a PDF of them built
 * by {@link PdfSliceBuilder} (cached as a {@code PDF_SLICE} derived blob),
 * preceded by a header naming the file and pages, or — for a model without
 * document support, or a slice too large to send — those pages' text under the
 * same header. {@link DocumentForwardPlanner} decides which. A part of a
 * document whose agent asks for ordered blocks (or takes images and the model
 * reads no PDFs) becomes text and figures in reading order
 * ({@link DocumentContentAssembler}); a whole stored PDF that cannot go
 * natively, for an agent with {@code documents.structure: AUTO_EXPAND}, becomes
 * its units in that form. A whole stored PDF too large to send — above
 * {@code eddi.attachments.max-size-bytes} for any agent, or over the task's
 * large-document threshold for an agent with the document tools — becomes a
 * {@link DocumentCard}, and is never loaded
 * ({@link DocumentForwardPlanner#card}).</li>
 * <li>text-like ({@code text/*}, JSON, XML, CSV, YAML) → decoded and inlined
 * (no capability required).</li>
 * <li>{@code audio/*} → {@link AudioContent} when supported, else a note.</li>
 * <li>anything else → a metadata note pointing at the {@code readAttachment}
 * tool.</li>
 * </ul>
 * Extracted text is persisted to {@code attachments:extracts} (for history
 * stitching) and every drop/skip/gate is appended to {@code attachments:errors}
 * — never silent.
 *
 * @since 6.1.0
 */
@ApplicationScoped
public class AttachmentForwarder {

    private static final Logger LOGGER = Logger.getLogger(AttachmentForwarder.class);

    private final IAttachmentStore attachmentStore;
    private final ModelCapabilityService capabilityService;
    private final AttachmentTextExtractor textExtractor;
    private final OutboundHttp http;
    private final PdfSliceBuilder sliceBuilder;
    private final Path workDir;
    private final long maxForwardBytes;
    private final long maxAggregateBytes;
    private final Counter forwardedCounter;
    private final Counter reinlinedCounter;
    private final Counter errorsCounter;
    private final MeterRegistry meterRegistry;

    /**
     * Reads a part of a PDF as blocks, for {@link Form#BLOCKS} and
     * {@link Form#EXPAND}. Field-injected so that the many direct constructions are
     * unaffected; {@code null} there means those forms fall back to text.
     */
    @Inject
    DocumentStructureService documentStructureService;

    /**
     * The per-provider image cap and the image token estimate. {@code null} means
     * no operator setting.
     */
    @Inject
    DocumentSettings documentSettings;

    /**
     * The modality bridge: descriptions and transcripts for a medium the model
     * cannot take ({@code documents.bridge}). Field-injected like the two above;
     * {@code null} there means no bridge.
     */
    @Inject
    DocumentModalityBridge modalityBridge;

    /**
     * Resolves the host of an attachment URL for the address check. Replaceable
     * only so unit tests need no DNS.
     */
    HostResolver hostResolver = InetAddress::getAllByName;

    /**
     * Where the background reading of a large document stands, for its card; and
     * the request a card makes when the task asks for processing on upload.
     * {@code null}: cards carry no state.
     */
    @Inject
    DocumentProcessing documentProcessing;

    @Inject
    public AttachmentForwarder(IAttachmentStore attachmentStore,
            ModelCapabilityService capabilityService,
            AttachmentTextExtractor textExtractor,
            OutboundHttp http,
            PdfSliceBuilder sliceBuilder,
            MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.attachments.max-forward-bytes",
                            defaultValue = "10485760") long maxForwardBytes,
            @ConfigProperty(name = "eddi.attachments.max-forward-aggregate-bytes",
                            defaultValue = "20971520") long maxAggregateBytes) {
        this(attachmentStore, capabilityService, textExtractor, http, sliceBuilder, defaultWorkDir(), meterRegistry,
                maxForwardBytes, maxAggregateBytes);
    }

    /** With a default slice builder. */
    public AttachmentForwarder(IAttachmentStore attachmentStore,
            ModelCapabilityService capabilityService,
            AttachmentTextExtractor textExtractor,
            OutboundHttp http,
            MeterRegistry meterRegistry,
            long maxForwardBytes,
            long maxAggregateBytes) {
        this(attachmentStore, capabilityService, textExtractor, http, new PdfSliceBuilder(), defaultWorkDir(), meterRegistry,
                maxForwardBytes, maxAggregateBytes);
    }

    /** For tests: slices are built in {@code workDir}. */
    AttachmentForwarder(IAttachmentStore attachmentStore,
            ModelCapabilityService capabilityService,
            AttachmentTextExtractor textExtractor,
            OutboundHttp http,
            PdfSliceBuilder sliceBuilder,
            Path workDir,
            MeterRegistry meterRegistry,
            long maxForwardBytes,
            long maxAggregateBytes) {
        this.attachmentStore = attachmentStore;
        this.capabilityService = capabilityService;
        this.textExtractor = textExtractor;
        this.http = http;
        this.sliceBuilder = sliceBuilder != null ? sliceBuilder : new PdfSliceBuilder();
        this.workDir = workDir != null ? workDir : defaultWorkDir();
        this.forwardedCounter = meterRegistry != null ? meterRegistry.counter("eddi.attachment.forwarded") : null;
        // Separate from `forwarded`: a re-inline repeats every attachment-free
        // turn, so folding it into the first-time counter would quietly turn one
        // screenshot in a 20-turn conversation into ~20 "forwarded" attachments
        // for anyone alerting on that meter.
        this.reinlinedCounter = meterRegistry != null ? meterRegistry.counter("eddi.attachment.reinlined") : null;
        this.errorsCounter = meterRegistry != null ? meterRegistry.counter("eddi.attachment.errors") : null;
        this.meterRegistry = meterRegistry;
        this.maxForwardBytes = maxForwardBytes;
        this.maxAggregateBytes = maxAggregateBytes;
    }

    /**
     * The collaborators of the ordered-blocks forms, for code that builds the
     * forwarder by hand (tests). Returns this forwarder.
     */
    AttachmentForwarder withDocuments(DocumentStructureService structure, DocumentSettings settings) {
        this.documentStructureService = structure;
        this.documentSettings = settings;
        return this;
    }

    /**
     * The processing status of large documents, for tests. Returns this forwarder.
     */
    AttachmentForwarder withProcessing(DocumentProcessing processing) {
        this.documentProcessing = processing;
        return this;
    }

    /**
     * Where slices are written while they are built: the JVM's temporary directory.
     * A configurable work directory arrives with the file-backed processing of
     * large documents.
     */
    private static Path defaultWorkDir() {
        return Path.of(System.getProperty("java.io.tmpdir", "."));
    }

    /**
     * Enhance the last {@link UserMessage} in {@code messages} (modified in place)
     * with content for the current step's attachments, gated on the model's
     * capabilities. Extracted text and error notes are persisted to step data.
     *
     * @param messages
     *            the outgoing chat messages (modified in place)
     * @param memory
     *            conversation memory for the current turn
     * @param provider
     *            the resolved LLM provider (e.g. {@code openai})
     * @param model
     *            the resolved model name
     */
    public void forward(List<ChatMessage> messages, IConversationMemory memory, String provider, String model) {
        forward(messages, memory, provider, model,
                ModelCapabilityService.Support.AUTO,
                ModelCapabilityService.Support.AUTO,
                ModelCapabilityService.Support.AUTO);
    }

    /**
     * Overload honoring per-task multimodal overrides (from
     * {@code LlmConfiguration.Task.multimodal}). {@code AUTO} defers to the
     * capability service's deployment/built-in defaults.
     */
    public void forward(List<ChatMessage> messages, IConversationMemory memory, String provider, String model,
                        ModelCapabilityService.Support visionOverride,
                        ModelCapabilityService.Support documentsOverride,
                        ModelCapabilityService.Support audioOverride) {
        forward(messages, memory, provider, model, visionOverride, documentsOverride, audioOverride, true);
    }

    /**
     * As above; {@code record=false} builds the content without touching the step
     * data or the meters. A cascade step on a different endpoint re-forwards the
     * same attachments for its own prompt, and the turn's errors and counts were
     * already recorded once, by the task-level pass.
     */
    public void forward(List<ChatMessage> messages, IConversationMemory memory, String provider, String model,
                        ModelCapabilityService.Support visionOverride,
                        ModelCapabilityService.Support documentsOverride,
                        ModelCapabilityService.Support audioOverride, boolean record) {
        forward(messages, memory, provider, model, visionOverride, documentsOverride, audioOverride, record, null);
    }

    /**
     * As above, with the task's effective {@code documents} configuration for
     * {@link DocumentForwardPlanner} ({@code null}: the defaults, today's forms).
     * Its {@code structure}, {@code unitForm} and {@code images} decide whether a
     * PDF goes as ordered blocks; its {@code split} is the one the units are cut
     * by, and should already carry the task's context limit
     * ({@link EffectiveDocumentsConfig#withContextLimit}).
     */
    public void forward(List<ChatMessage> messages, IConversationMemory memory, String provider, String model,
                        ModelCapabilityService.Support visionOverride,
                        ModelCapabilityService.Support documentsOverride,
                        ModelCapabilityService.Support audioOverride, boolean record,
                        EffectiveDocumentsConfig documents) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        List<Attachment> attachments = readAttachments(memory);
        // Rows for attachments:processing: one per document carded or whose
        // processing changed state; the newest row per document wins.
        Map<String, Map<String, Object>> processing = new LinkedHashMap<>();
        if (attachments.isEmpty()) {
            noteAttachmentsFromEarlierTurns(messages, memory, provider, model, visionOverride, record);
            appendNotes(messages, processingChanges(memory, documents, Set.of(), processing, record));
            if (record) {
                persistProcessing(memory.getCurrentStep(), processing);
            }
            return;
        }
        int lastUserIdx = lastUserMessageIndex(messages);
        if (lastUserIdx < 0) {
            return;
        }

        UserMessage original = (UserMessage) messages.get(lastUserIdx);
        List<Content> contents = new ArrayList<>(original.contents());

        List<String> extracts = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        long[] aggregate = {0L};
        int added = 0;
        // Read only when a stored file is present, whole or in part: only those can
        // name a file an input guardrail withheld on an earlier turn.
        Withheld withheld = new Withheld(attachments.stream().anyMatch(a -> a.getStorageRef() != null && !a.getStorageRef().isBlank())
                ? AttachmentContextExtractor.withheldFiles(memory, attachmentStore)
                : new AttachmentContextExtractor.WithheldFiles(Set.of(), false));
        BlocksRequest blocks = new BlocksRequest(documents, new ForwardBudget(maxForwardBytes, maxAggregateBytes, aggregate,
                documentSettings != null ? documentSettings.maxImagesPerRequest(provider).orElse(0) : 0, maxImagesPerUnit(documents),
                maxAudioPerUnit(documents)).withAudioTokenCap(audioTokenCap(documents), audioTokensPerSecond(),
                        documents != null && documents.audio() != null ? documents.audio().maxDurationSeconds() : 0),
                capabilityService.supportsVision(provider, model, visionOverride),
                capabilityService.supportsAudio(provider, model, audioOverride), record,
                modalityBridge != null && documents != null ? modalityBridge.open(memory, documents.bridge(), record) : null,
                // One for the whole pass: every file's renderings together take at most half of
                // what the turn has left.
                ReadTime.of(memory));

        Set<String> carded = new HashSet<>();
        for (Attachment att : attachments) {
            // A document too large to send is a card, decided before any branch below
            // can load it.
            List<Content> produced = cardOrNull(att, memory, withheld, documents, errors, processing, record);
            if (produced != null) {
                carded.add(rootRefOf(att));
            } else {
                produced = process(att, memory.getConversationId(), provider, model, aggregate, extracts, errors,
                        visionOverride, documentsOverride, audioOverride, withheld, documents, blocks);
            }
            if (!produced.isEmpty()) {
                contents.addAll(produced);
                added++;
            }
        }
        for (String line : processingChanges(memory, documents, carded, processing, record)) {
            contents.add(TextContent.from(line));
        }

        if (contents.size() > original.contents().size()) {
            messages.set(lastUserIdx, UserMessage.from(contents));
            LOGGER.debugf("Forwarded %d attachment(s) to the LLM", added);
        }
        if (record) {
            recordMetrics(added, errors.size());
            persist(memory.getCurrentStep(), extracts, errors);
            persistProcessing(memory.getCurrentStep(), processing);
        }
    }

    // --- WP-4.4a: cards for documents too large to send ---

    /**
     * The card for a whole stored PDF that {@link DocumentForwardPlanner#card} says
     * may not be sent; {@code null} for anything else, which then takes its usual
     * path. Reads metadata only: the size the turn already resolved, and — for a
     * task with the document tools — the recorded page count, the job's state and
     * the outline a job already stored. The file is never loaded or opened. With
     * {@code record}, the card's state is recorded in
     * {@code attachments:processing}, sent as an {@code attachment_progress} event,
     * and — when the task sets {@code large.processOnUpload} — processing is
     * requested.
     */
    private List<Content> cardOrNull(Attachment att, IConversationMemory memory, Withheld withheld, EffectiveDocumentsConfig documents,
                                     List<String> errors, Map<String, Map<String, Object>> processing, boolean record) {
        if (att.getContentSource() != Attachment.ContentSource.STORED || att.getStorageRef() == null || att.getMimeType() == null
                || !att.getMimeType().toLowerCase(Locale.ROOT).startsWith("application/pdf")) {
            return null;
        }
        AttachmentSelector selector = AttachmentSelector.fromAttachment(att);
        if (DocumentForwardPlanner.isPart(selector)) {
            return null;
        }
        boolean tools = DocumentForwardPlanner.hasDocumentTools(documents);
        String ref = att.getStorageRef();
        String conversationId = memory.getConversationId();
        // The page count is asked only of a task with the document tools: an agent
        // that configured nothing makes no call it did not make before.
        Integer pages = tools ? recordedPageCount(ref, conversationId) : null;
        long guard = documentSettings != null ? documentSettings.attachmentMaxSizeBytes() : DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES;
        var facts = new DocumentForwardPlanner.Facts(att.getSizeBytes(), pages, guard);
        if (!DocumentForwardPlanner.card(selector, facts, documents)) {
            return null;
        }
        String name = safeName(att.getFileName());
        // A file an input guardrail withheld gets no card either: a card carries its
        // outline (text from the document) and may start its processing. The same
        // store-resolved set the other paths use, so a sibling view or the root of a
        // withheld file is caught too.
        if (isWithheld(att, withheld, conversationId)) {
            errors.add("Attachment '" + name + "' was not sent: the file was withheld earlier in this conversation.");
            return List.of();
        }
        DocumentCard card = DocumentCard.of(name, att.getMimeType(), att.getSizeBytes()).tools(tools);
        String reason = att.getSizeBytes() > guard
                ? "it is larger than the " + guard + " bytes a file may have to be loaded (eddi.attachments.max-size-bytes)"
                : "it is over the task's large-document threshold (documents.large)";
        if (tools) {
            card.pages(pages).outline(outline(ref, conversationId, documents));
            Status status = null;
            if (documentProcessing != null) {
                status = record && documents.large() != null && documents.large().processOnUpload()
                        ? documentProcessing.request(rootRefOf(att), conversationId, memory.getUserId())
                        : documentProcessing.status(rootRefOf(att));
                card.state(status.phase() == Phase.NOT_STARTED
                        ? "not started; describeDocument or readDocumentUnit starts it, and the document can be read once it is done."
                        : status.sentence());
            }
            if (record && status != null) {
                recordProcessing(memory, processing, rootRefOf(att), name, status);
            }
        }
        errors.add("Attachment '" + name + "' was sent as a document card, not as the document: " + reason + ".");
        return List.of(TextContent.from(card.text()));
    }

    /** The page count the store records for a root, or {@code null}. */
    private Integer recordedPageCount(String ref, String conversationId) {
        try {
            Integer known = attachmentStore.pageCount(ref, conversationId);
            return known != null && known > 0 ? known : null;
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("The page count of a stored PDF is not recorded: %s", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * The top-level outline for a card, from what is already stored: a manifest
     * under the task's split, else a job's outline. Never extracted from the file.
     */
    private List<DocumentCard.OutlineEntry> outline(String ref, String conversationId, EffectiveDocumentsConfig documents) {
        if (documentStructureService == null) {
            return List.of();
        }
        try {
            Optional<DocumentManifest> manifest = documentStructureService.availableManifest(ref, conversationId,
                    DocumentStructureService.splitConfig(documents.split()));
            if (manifest.isPresent()) {
                return manifest.get().units().stream().filter(unit -> unit.parentId() == null)
                        .map(unit -> new DocumentCard.OutlineEntry(unit.title(), unit.firstPage(), unit.lastPage())).toList();
            }
            Optional<OutlinePart> outline = documentStructureService.availableOutline(ref, conversationId);
            if (outline.isPresent() && outline.get().sections() != null) {
                return outline.get().sections().stream()
                        .map(section -> new DocumentCard.OutlineEntry(section.title(), section.firstPage(), section.lastPage())).toList();
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("No stored outline for a document card in conversation='%s': %s", LogSanitizer.sanitize(conversationId),
                    e.getClass().getSimpleName());
        }
        return List.of();
    }

    /**
     * Records a document's processing state in this turn's rows and sends it as an
     * {@code attachment_progress} event.
     */
    private static void recordProcessing(IConversationMemory memory, Map<String, Map<String, Object>> processing, String rootRef,
                                         String name, Status status) {
        processing.put(rootRef, DocumentProcessing.row(rootRef, name, status));
        ConversationEventSink sink = memory.getEventSink();
        if (sink != null) {
            try {
                sink.onAttachmentProgress(name, status.phase().label(), status.pagesDone(),
                        status.pagesTotal() != null ? status.pagesTotal() : 0);
            } catch (RuntimeException e) {
                LOGGER.debugf("An attachment_progress event could not be sent: %s", e.getClass().getSimpleName());
            }
        }
    }

    /** States a later turn still asks about: the job may yet finish. */
    private static final Set<String> PENDING = Set.of(Phase.QUEUED.label(), Phase.RUNNING.label());

    /**
     * For each document whose newest row on an earlier step says it was still
     * queued or being read: its state now. A document whose state changed gets a
     * new row; with {@code large.onReady: NOTE} (the default) one that finished
     * gets one line for the model, once — the new row ends the asking. Documents
     * carded this turn already carry their state. Reads memory first: a
     * conversation without such a row never reaches the job store.
     *
     * @return the lines for the model
     */
    private List<String> processingChanges(IConversationMemory memory, EffectiveDocumentsConfig documents, Set<String> carded,
                                           Map<String, Map<String, Object>> processing, boolean record) {
        if (documentProcessing == null) {
            return List.of();
        }
        Map<String, Map<String, Object>> newest = newestProcessingRows(memory);
        List<String> lines = new ArrayList<>();
        boolean note = documents == null || documents.large() == null
                || documents.large().onReady() == EffectiveDocumentsConfig.OnReady.NOTE;
        for (Map.Entry<String, Map<String, Object>> entry : newest.entrySet()) {
            String ref = entry.getKey();
            Object state = entry.getValue().get("state");
            if (carded.contains(ref) || !PENDING.contains(String.valueOf(state))) {
                continue;
            }
            Status now = documentProcessing.status(ref);
            if (now.phase() == Phase.UNAVAILABLE || now.phase().label().equals(state)
                    && Objects.equals(now.pagesDone(), number(entry.getValue().get("pagesDone")))) {
                continue;
            }
            String name = safeName(String.valueOf(entry.getValue().getOrDefault("fileName", "unnamed")));
            if (record) {
                recordProcessing(memory, processing, ref, name, now);
            }
            if (note && now.phase().terminal()) {
                lines.add(now.phase().readable()
                        ? "[The document " + name + " has been read in the background and is " + now.sentence()
                                + " Use describeDocument(\"" + name + "\") to see its chapters.]"
                        : "[Background reading of the document " + name + " " + now.sentence() + "]");
            }
        }
        return lines;
    }

    /**
     * The newest {@code attachments:processing} row per document across the earlier
     * steps.
     */
    static Map<String, Map<String, Object>> newestProcessingRows(IConversationMemory memory) {
        Map<String, Map<String, Object>> newest = new LinkedHashMap<>();
        // The current step first: a row an earlier forward call of this turn recorded
        // is newer than any row of an earlier step, so a later call sees it and adds no
        // second completion note.
        if (memory.getCurrentStep() != null) {
            collectNewest(memory.getCurrentStep().getData(ATTACHMENTS_PROCESSING.key()), newest);
        }
        IConversationMemory.IConversationStepStack previous = memory.getPreviousSteps();
        if (previous == null) {
            return newest;
        }
        for (int i = 0; i < previous.size(); i++) {
            collectNewest(previous.get(i).getData(ATTACHMENTS_PROCESSING.key()), newest);
        }
        return newest;
    }

    private static void collectNewest(IData<List<?>> data, Map<String, Map<String, Object>> newest) {
        if (data == null || data.getResult() == null) {
            return;
        }
        List<?> rows = data.getResult();
        // Within a step, a later row is newer; across steps, get(0) is the newest.
        for (int j = rows.size() - 1; j >= 0; j--) {
            if (rows.get(j) instanceof Map<?, ?> raw && raw.get("storageRef") instanceof String ref && !newest.containsKey(ref)) {
                Map<String, Object> row = new HashMap<>();
                raw.forEach((k, v) -> row.put(String.valueOf(k), v));
                newest.put(ref, row);
            }
        }
    }

    private static Integer number(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }

    /** Appends lines to the last user message. */
    private static void appendNotes(List<ChatMessage> messages, List<String> lines) {
        if (lines.isEmpty()) {
            return;
        }
        int lastUserIdx = lastUserMessageIndex(messages);
        if (lastUserIdx < 0) {
            return;
        }
        List<Content> contents = new ArrayList<>(((UserMessage) messages.get(lastUserIdx)).contents());
        lines.forEach(line -> contents.add(TextContent.from(line)));
        messages.set(lastUserIdx, UserMessage.from(contents));
    }

    /** Adds this turn's rows to {@code attachments:processing}. */
    private static void persistProcessing(IWritableConversationStep step, Map<String, Map<String, Object>> rows) {
        DocumentProcessing.recordRows(step, rows);
    }

    /**
     * Largest number of earlier-turn files named in the reminder note. Beyond this
     * the note says how many more there are and leaves finding them to
     * {@code listAttachments}.
     */
    private static final int MAX_EARLIER_ATTACHMENTS_NOTED = 10;

    /**
     * How many earlier-turn IMAGES are re-inlined for a vision model on a later
     * turn. Text documents have {@code readAttachment}; an image has no tool-shaped
     * fallback — there is no OCR — so without re-inlining, "attach a screenshot,
     * then ask about it" dead-ends in "no readable content". Most-recent-first, so
     * the cap keeps the flow (the screenshot just discussed) while an old
     * image-heavy conversation does not re-pay its whole gallery every turn.
     */
    private static final int MAX_EARLIER_IMAGES_REINLINED = 3;

    /**
     * On a turn that carries no attachments of its own, re-inline the most recent
     * earlier-turn images when the model has vision, and remind the model of the
     * remaining files with a pointer at the {@code readAttachment} tool.
     * <p>
     * A document is inlined only on the turn it arrives — re-sending it every turn
     * would burn the context window, and its text stays reachable through
     * {@code readAttachment}. Images are the exception (see
     * {@link #MAX_EARLIER_IMAGES_REINLINED}): a vision model gets the recent ones
     * again as real image content, because no tool can substitute for seeing them.
     * Everything else gets the one-line note: the content stays out of the prompt,
     * the knowledge that it exists does not.
     */
    private void noteAttachmentsFromEarlierTurns(List<ChatMessage> messages, IConversationMemory memory,
                                                 String provider, String model,
                                                 ModelCapabilityService.Support visionOverride, boolean record) {
        List<Attachment> earlier = AttachmentContextExtractor.attachmentsFromPreviousTurns(memory);
        if (earlier.isEmpty()) {
            return;
        }
        // A file an input guardrail withheld stays withheld when a later, accepted
        // turn attached it again: that turn's step still lists it, so without this
        // it would be re-inlined or named here. A file accepted before the refused
        // turn is not in the set and stays eligible.
        Withheld withheld = new Withheld(AttachmentContextExtractor.withheldFiles(memory, attachmentStore));
        if (!withheld.refs.isEmpty() || withheld.unresolved) {
            earlier = earlier.stream().filter(att -> !isWithheld(att, withheld, memory.getConversationId())).toList();
            if (earlier.isEmpty()) {
                return;
            }
        }
        int lastUserIdx = lastUserMessageIndex(messages);
        if (lastUserIdx < 0) {
            return;
        }

        boolean vision = capabilityService.supportsVision(provider, model, visionOverride);
        List<Attachment> reinline = new ArrayList<>();
        List<Attachment> noteOnly = new ArrayList<>();
        // The note names files, not parts: parts of one file sent on several turns are
        // distinct earlier attachments, but one file of the conversation.
        Set<String> notedFiles = new HashSet<>();
        for (Attachment att : earlier) {
            String mime = att.getMimeType() == null ? "" : att.getMimeType().toLowerCase(Locale.ROOT);
            if (vision && mime.startsWith("image/") && reinline.size() < MAX_EARLIER_IMAGES_REINLINED) {
                reinline.add(att);
            } else if (AttachmentContextExtractor.isRecordedDerived(att)) {
                // A part a tool recorded (readDocumentUnit) is not a file of its own: its
                // file is noted already, and readAttachment cannot read it by its part
                // name. A figure extractDocumentImages recorded and that is not shown
                // again is the same: it is listed by listAttachments, and noting dozens
                // of them would crowd real files out of the note.
                continue;
            } else if (notedFiles.add(att.getStorageRef())) {
                noteOnly.add(att);
            }
        }

        UserMessage original = (UserMessage) messages.get(lastUserIdx);
        List<Content> contents = new ArrayList<>(original.contents());

        List<String> errors = new ArrayList<>();
        long[] aggregate = {0L};
        int inlined = 0;
        for (Attachment att : reinline) {
            // Same caps, byte resolution and vision gating as a current-turn
            // image; a resolve failure degrades to the skip note, never a throw.
            List<Content> produced = process(att, memory.getConversationId(), provider, model, aggregate,
                    new ArrayList<>(), errors, visionOverride,
                    ModelCapabilityService.Support.AUTO, ModelCapabilityService.Support.AUTO, withheld, null, null);
            contents.addAll(produced);
            // Only an actual image counts as re-inlined: a failed store load
            // or cap skip comes back as a TextContent note — the model is
            // told, but counting it would claim "1 image re-inlined" (and
            // increment the counter) on every remaining turn of a
            // conversation whose blob is permanently gone.
            if (produced.stream().anyMatch(ImageContent.class::isInstance)) {
                inlined++;
            }
        }

        if (!noteOnly.isEmpty()) {
            StringBuilder note = new StringBuilder(
                    "[Files shared earlier in this conversation and still available: ");
            int named = Math.min(noteOnly.size(), MAX_EARLIER_ATTACHMENTS_NOTED);
            for (int i = 0; i < named; i++) {
                Attachment att = noteOnly.get(i);
                if (i > 0) {
                    note.append(", ");
                }
                note.append(safeName(att.getFileName()));
                if (att.getMimeType() != null) {
                    note.append(" (").append(safeMime(att.getMimeType())).append(')');
                }
            }
            if (noteOnly.size() > named) {
                note.append(", and ").append(noteOnly.size() - named).append(" more");
            }
            note.append(". Their content is not included in this message — use the readAttachment tool ")
                    .append("to read one, or listAttachments to see them all. Do not claim no file was shared.]");
            contents.add(TextContent.from(note.toString()));
        }

        // The message is updated whenever ANYTHING was added — including a
        // failure note for an image that could not be re-inlined.
        if (contents.size() > original.contents().size()) {
            messages.set(lastUserIdx, UserMessage.from(contents));
        }
        if (record) {
            if (reinlinedCounter != null && inlined > 0) {
                reinlinedCounter.increment(inlined);
            }
            if (errorsCounter != null && !errors.isEmpty()) {
                errorsCounter.increment(errors.size());
            }
            persist(memory.getCurrentStep(), List.of(), errors);
        }
        LOGGER.debugf("Earlier-turn attachments for conversation='%s': %d image(s) re-inlined, %d noted",
                LogSanitizer.sanitize(memory.getConversationId()), inlined, noteOnly.size());
    }

    private void recordMetrics(int forwarded, int errored) {
        if (forwardedCounter != null && forwarded > 0) {
            forwardedCounter.increment(forwarded);
        }
        if (errorsCounter != null && errored > 0) {
            errorsCounter.increment(errored);
        }
    }

    /**
     * The content one attachment becomes: usually one item, two for a page range
     * sent as a PDF (header, then the slice), none when it is dropped.
     */
    private List<Content> process(Attachment att, String conversationId, String provider, String model,
                                  long[] aggregate, List<String> extracts, List<String> errors,
                                  ModelCapabilityService.Support visionOverride,
                                  ModelCapabilityService.Support documentsOverride,
                                  ModelCapabilityService.Support audioOverride,
                                  Withheld withheld, EffectiveDocumentsConfig documents, BlocksRequest blocks) {
        String mime = att.getMimeType() == null ? "" : att.getMimeType().toLowerCase(Locale.ROOT);
        String name = safeName(att.getFileName());

        if (att.getContentSource() == Attachment.ContentSource.NONE) {
            errors.add("Attachment '" + name + "' has no content and was not forwarded.");
            return List.of();
        }

        // Fast path: an image the provider can fetch by URL — no download needed.
        boolean isImage = mime.startsWith("image/");
        boolean isAudio = mime.startsWith("audio/");
        boolean isPdf = mime.startsWith("application/pdf");

        if (isImage && att.getContentSource() == Attachment.ContentSource.URL
                && capabilityService.supportsVision(provider, model, visionOverride)
                && capabilityService.supportsImageUrl(provider, model)) {
            try {
                // The same check the download path makes: the URL came from a client,
                // and the model client that receives it may fetch it from where it
                // runs — inside this network when an operator turns image-url on for
                // a self-hosted provider. Only http(s) to a public address passes.
                validateUrl(att.getUrl(), hostResolver);
                return List.of(ImageContent.from(URI.create(att.getUrl())));
            } catch (Exception e) {
                errors.add("Image '" + name + "' URL could not be attached: " + UnreachableTargetException.reasonForCaller(e));
                LOGGER.infof("An image URL was not attached: %s", LogSanitizer.sanitize(UnreachableTargetException.reasonForLog(e)));
                // Told to the model as the download path tells it, so it does not answer
                // about an image it never received. Generic: the refusal's detail stays
                // in the error record.
                return List.of(TextContent.from("Image '" + name + "' could not be attached and was not sent."));
            }
        }

        // A part of a stored PDF is sent as that part, never as the whole file. Its
        // bytes are resolved and capped differently: the slice counts, not the file.
        AttachmentSelector selector = AttachmentSelector.fromAttachment(att);
        if (!isPdf && DocumentForwardPlanner.isPart(selector)) {
            // Only a PDF has pages to send. Intake refuses a part of anything else; a
            // part that arrives another way still never becomes the whole file.
            return List.of(partNote(errors, ConversationListing.partName(name, selector), "only a PDF can be sent in part"));
        }
        if (isPdf && DocumentForwardPlanner.isPart(selector)) {
            var capabilities = new DocumentForwardPlanner.Capabilities(
                    capabilityService.supportsDocuments(provider, model, documentsOverride), blocks != null && blocks.vision(),
                    blocks != null && blocks.audio());
            return processPart(att, selector, name, conversationId, capabilities, aggregate, extracts, errors, withheld,
                    documents, blocks);
        }
        Instant until = null;
        if (isPdf && blocks != null && expands(att, documents)) {
            // Decided before the bytes are charged: a file that expands is never sent
            // whole, so only what goes into the message counts against the budget.
            var capabilities = new DocumentForwardPlanner.Capabilities(
                    capabilityService.supportsDocuments(provider, model, documentsOverride), blocks.vision(), blocks.audio());
            List<Content> expanded = processExpandable(att, selector, name, conversationId, capabilities, aggregate, extracts, errors,
                    withheld, blocks);
            if (expanded != null) {
                return expanded;
            }
            // Reading its units failed: as for a part, its text is not read once the turn's
            // time is used, and else in what is left of it.
            if (!capabilities.documents() && blocks.time().turnTimeUsed()) {
                return List.of(note(errors, name, mime, att.getSizeBytes(), "this turn has no time left to read it"));
            }
            until = blocks.time().turnEnds();
        }

        if (isWithheld(att, withheld, conversationId)) {
            // The whole file, attached again after an input guardrail refused the turn
            // it arrived with, is not released by being attached again.
            errors.add("Attachment '" + name + "' was not sent: the file was withheld earlier in this conversation.");
            return List.of();
        }

        // Everything else needs the bytes in hand. A skip (cap/load/fetch failure)
        // still leaves a note the LLM can relay, in addition to the error record.
        byte[] bytes;
        try {
            bytes = resolveBytes(att, conversationId, aggregate);
        } catch (ForwardSkipException e) {
            errors.add(e.getMessage());
            return List.of(TextContent.from(e.getMessage()));
        }

        if (isImage) {
            if (!capabilityService.supportsVision(provider, model, visionOverride)) {
                return List.of(note(errors, name, mime, att.getSizeBytes(),
                        "model does not support images"));
            }
            return List.of(ImageContent.from(Base64.getEncoder().encodeToString(bytes), att.getMimeType()));
        }

        if (isPdf) {
            var capabilities = new DocumentForwardPlanner.Capabilities(
                    capabilityService.supportsDocuments(provider, model, documentsOverride));
            Form form = DocumentForwardPlanner.plan(selector, capabilities, null, documents);
            if (form == Form.WHOLE_NATIVE) {
                return List.of(PdfFileContent.from(Base64.getEncoder().encodeToString(bytes), att.getMimeType()));
            }
            return List.of(extractInline(bytes, att.getMimeType(), name, extracts, errors,
                    "PDF text-extracted (model has no native document support)", until));
        }

        if (textExtractor.canExtractText(att.getMimeType())) {
            return List.of(extractInline(bytes, att.getMimeType(), name, extracts, errors, "inlined as text", null));
        }

        if (isAudio) {
            if (!capabilityService.supportsAudio(provider, model, audioOverride)) {
                return List.of(note(errors, name, mime, att.getSizeBytes(), "model does not support audio"));
            }
            return List.of(AudioContent.from(Base64.getEncoder().encodeToString(bytes), att.getMimeType()));
        }

        return List.of(note(errors, name, mime, att.getSizeBytes(), "unsupported type"));
    }

    /**
     * A page range of a stored PDF: a PDF of those pages for a document-capable
     * model, else those pages' text, each behind a header naming the file and the
     * pages. Every failure ends in the pages' text or a note; none sends the whole
     * file.
     */
    private List<Content> processPart(Attachment att, AttachmentSelector selector, String name, String conversationId,
                                      DocumentForwardPlanner.Capabilities capabilities, long[] aggregate,
                                      List<String> extracts, List<String> errors, Withheld withheld,
                                      EffectiveDocumentsConfig documents, BlocksRequest blocks) {
        String ref = att.getStorageRef();
        if (isWithheld(att, withheld, conversationId)) {
            // An input guardrail refused this file on an earlier turn of this
            // conversation; naming part of it again does not release it.
            errors.add("Attachment '" + name + "' was not sent: the file was withheld earlier in this conversation.");
            return List.of();
        }
        String part = ConversationListing.partName(name, selector);
        SelectorResolver.PageRange range;
        try {
            range = SelectorResolver.parsePages(selector.pages());
        } catch (SelectorException e) {
            return List.of(partNote(errors, part, "the page range is missing or invalid (" + e.getMessage() + ")"));
        }

        Sizes sizes = Sizes.beforeSlice(maxForwardBytes, maxAggregateBytes - aggregate[0]);
        Form form = DocumentForwardPlanner.plan(selector, capabilities, sizes, documents);
        String reason = capabilities.documents() ? null : "the model has no native document support";
        BlocksRead failed = null;
        if (form == Form.BLOCKS) {
            BlocksRead produced = blocksOf(ref, selector, name, part, range, conversationId, capabilities, extracts, errors, blocks,
                    capabilities.documents() ? "this agent asks for parts as text and figures" : reason, null);
            if (produced.contents() != null) {
                return produced.contents();
            }
            failed = produced;
            if (capabilities.documents()) {
                reason = "the part could not be read as text and figures";
            }
        }

        byte[] root;
        try {
            root = attachmentStore.load(ref, conversationId);
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("A stored PDF could not be loaded for conversation='%s': %s", LogSanitizer.sanitize(conversationId),
                    e.getMessage());
            // Of a file too large to load, the stored text is all there is: when that could
            // not be read, it is the reason, not the size.
            boolean textUnread = e instanceof IAttachmentStore.AttachmentTooLargeForMemoryException && failed != null
                    && failed.storeFailure() != null;
            String msg = couldNotLoad(att, name, textUnread ? failed.storeFailure() : e);
            errors.add(msg);
            return List.of(TextContent.from(msg));
        }

        boolean slicePlanned = form == Form.SLICE_NATIVE;
        if (slicePlanned) {
            try {
                byte[] slice = slice(root, ref, range, name, conversationId, sizes.sliceLimit());
                form = DocumentForwardPlanner.plan(selector, capabilities, sizes.withSlice(slice.length), documents);
                if (form == Form.SLICE_NATIVE) {
                    aggregate[0] += slice.length;
                    return List.of(
                            TextContent.from("[Attachment " + part + " (application/pdf) — only pages " + pagesText(range)
                                    + " of the file, sent as a PDF of those pages]"),
                            PdfFileContent.from(Base64.getEncoder().encodeToString(slice), "application/pdf"));
                }
                reason = sliceTooLarge(sizes.sliceLimit());
            } catch (SliceTooLargeException e) {
                reason = sliceTooLarge(e.maxBytes());
            } catch (UnreadableDocumentException e) {
                LOGGER.debugf("A PDF slice could not be built for conversation='%s': %s",
                        LogSanitizer.sanitize(conversationId), e.getMessage());
                reason = "a PDF of those pages could not be built";
            }
        }
        // A slice that could not go is replaced as the planner says for a slice that
        // does not fit: blocks when the task takes images, else the text below.
        if (slicePlanned && DocumentForwardPlanner.plan(selector, capabilities, sizes.withSlice(Long.MAX_VALUE), documents) == Form.BLOCKS) {
            BlocksRead produced = blocksOf(ref, selector, name, part, range, conversationId, capabilities, extracts, errors, blocks,
                    reason, reason);
            if (produced.contents() != null) {
                return produced.contents();
            }
            failed = produced;
        }
        // A fallback from a PDF is recorded only when the text was actually sent;
        // a part that ends in a note records the note instead.
        boolean fellBack = capabilities.documents();
        return List.of(rangeText(root, ref, range, part, conversationId, extracts, errors, reason, fellBack, failed,
                failed != null && blocks != null ? blocks.time() : ReadTime.NO_TURN));
    }

    /**
     * What one {@link #forward} call carries for the ordered-blocks forms: the
     * task's documents configuration, the request's budget (shared with every other
     * file of the request through the running byte total), whether the model sees
     * images, whether this pass records errors and meters, and the time its reads
     * share.
     */
    private record BlocksRequest(EffectiveDocumentsConfig documents, ForwardBudget budget, boolean vision, boolean audio, boolean record,
            DocumentModalityBridge.Session bridge, ReadTime time) {
    }

    /**
     * Whether a whole stored PDF may expand into its units: the task asks for
     * {@code AUTO_EXPAND}. Whether it does is the planner's decision.
     */
    private static boolean expands(Attachment att, EffectiveDocumentsConfig documents) {
        return documents != null && documents.structure() == EffectiveDocumentsConfig.Structure.AUTO_EXPAND
                && att.getContentSource() == Attachment.ContentSource.STORED && att.getStorageRef() != null
                && att.getMimeType() != null && att.getMimeType().toLowerCase(Locale.ROOT).startsWith("application/pdf")
                && !DocumentForwardPlanner.isPart(AttachmentSelector.fromAttachment(att));
    }

    /**
     * Whether embedded audio reaches this model: the task takes it and the model
     * hears it. Only then are a document's files listed before it is expanded.
     */
    private static boolean hearsAudio(DocumentForwardPlanner.Capabilities capabilities, EffectiveDocumentsConfig documents) {
        return capabilities != null && capabilities.audio() && DocumentForwardPlanner.withAudio(documents);
    }

    /** {@code split.maxUnitTokens} when the task takes audio, else 0 (no cap). */
    private static long audioTokenCap(EffectiveDocumentsConfig documents) {
        return DocumentForwardPlanner.withAudio(documents) && documents.split() != null ? Math.max(0, documents.split().maxUnitTokens()) : 0;
    }

    private int audioTokensPerSecond() {
        return documentSettings != null
                ? documentSettings.estimateTokensPerAudioSecond()
                : DocumentSettings.DEFAULT_ESTIMATE_TOKENS_PER_AUDIO_SECOND;
    }

    /** The task's {@code audio.maxPerUnit} when it takes audio, else 0. */
    private static int maxAudioPerUnit(EffectiveDocumentsConfig documents) {
        return DocumentForwardPlanner.withAudio(documents) ? Math.max(0, documents.audio().maxPerUnit()) : 0;
    }

    /** The task's {@code images.maxPerUnit} when it takes images, else 0. */
    private static int maxImagesPerUnit(EffectiveDocumentsConfig documents) {
        return DocumentForwardPlanner.withImages(documents) ? Math.max(0, documents.images().maxPerUnit()) : 0;
    }

    /**
     * A whole stored PDF of an {@code AUTO_EXPAND} task: sent whole when the model
     * reads PDFs and the file fits, else expanded into its units. {@code null} when
     * it takes today's path after all (no structure service, the file is not a PDF
     * the service can read): the caller then sends it as before.
     */
    private List<Content> processExpandable(Attachment att, AttachmentSelector selector, String name, String conversationId,
                                            DocumentForwardPlanner.Capabilities capabilities, long[] aggregate, List<String> extracts,
                                            List<String> errors, Withheld withheld, BlocksRequest blocks) {
        String ref = att.getStorageRef();
        if (isWithheld(att, withheld, conversationId)) {
            errors.add("Attachment '" + name + "' was not sent: the file was withheld earlier in this conversation.");
            return List.of();
        }
        Sizes sizes = Sizes.beforeSlice(maxForwardBytes, maxAggregateBytes - aggregate[0]);
        byte[] bytes = null;
        if (capabilities.documents()) {
            try {
                bytes = attachmentStore.load(ref, conversationId);
            } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
                String msg = couldNotLoad(att, name, e);
                errors.add(msg);
                return List.of(TextContent.from(msg));
            }
            sizes = sizes.withSlice(bytes.length);
        }
        Form form = DocumentForwardPlanner.plan(selector, capabilities, sizes, blocks.documents());
        if (form == Form.WHOLE_NATIVE && bytes != null && bytes.length <= sizes.sliceLimit()) {
            aggregate[0] += bytes.length;
            return List.of(PdfFileContent.from(Base64.getEncoder().encodeToString(bytes), att.getMimeType()));
        }
        if (form != Form.EXPAND) {
            return null;
        }
        String reason = !capabilities.documents()
                ? "the model has no native document support"
                : sizes.sliceLimit() <= 0
                        ? "the attachment budget of this request is used up"
                        : "the file is larger than the " + sizes.sliceLimit() + " bytes one file may take in this request";
        return expand(ref, name, conversationId, capabilities, extracts, errors, blocks, reason);
    }

    /**
     * {@link Form#EXPAND}: the units {@link DocumentForwardPlanner#expansion}
     * picks, each as blocks under its own header, then a note naming the units left
     * out. {@code null} when the document's structure cannot be read: the caller
     * sends it as before.
     */
    private List<Content> expand(String ref, String name, String conversationId, DocumentForwardPlanner.Capabilities capabilities,
                                 List<String> extracts, List<String> errors, BlocksRequest blocks, String reason) {
        if (documentStructureService == null) {
            return null;
        }
        EffectiveDocumentsConfig documents = blocks.documents();
        SplitConfig split = DocumentStructureService.splitConfig(documents.split());
        DocumentManifest manifest;
        try {
            manifest = documentStructureService.manifest(ref, conversationId, split, hearsAudio(capabilities, documents), blocks.time());
        } catch (RuntimeException e) {
            LOGGER.debugf("A PDF could not be expanded for conversation='%s': %s", LogSanitizer.sanitize(conversationId),
                    e.getClass().getSimpleName());
            return null;
        }
        int maxChars = textExtractor.getDefaultMaxChars();
        int tokensPerImage = capabilities.vision() && DocumentForwardPlanner.withImages(documents)
                ? (documentSettings != null ? documentSettings.estimateTokensPerImage() : DocumentSettings.DEFAULT_ESTIMATE_TOKENS_PER_IMAGE)
                : 0;
        int maxUnitTokens = documents.split().maxUnitTokens();
        // Never more text than the whole file's text form would have sent, and at
        // least one unit's worth.
        long tokenBudget = Math.max(maxChars / 4L, maxUnitTokens);
        // Audio the model hears counts at its estimated tokens per second; a file whose
        // duration is unknown counts as long as the task lets one be.
        int tokensPerAudioSecond = hearsAudio(capabilities, documents)
                ? (documentSettings != null
                        ? documentSettings.estimateTokensPerAudioSecond()
                        : DocumentSettings.DEFAULT_ESTIMATE_TOKENS_PER_AUDIO_SECOND)
                : 0;
        List<EmbeddedFileInfo> files = manifest.embeddedFiles();
        double unknownSeconds = Math.max(0, documents.audio().maxDurationSeconds());
        DocumentForwardPlanner.Expansion expansion = DocumentForwardPlanner.expansion(manifest.units(), tokenBudget, tokensPerImage,
                maxUnitTokens, unit -> tokensPerAudioSecond == 0
                        ? 0L
                        : Math.round(DocumentStructureService.audioSecondsIn(files, unit.firstPage(), unit.lastPage(), unknownSeconds)
                                * tokensPerAudioSecond));

        List<Content> contents = new ArrayList<>();
        List<DocumentUnit> remaining = new ArrayList<>(expansion.remaining());
        int charsLeft = maxChars;
        List<DocumentUnit> included = expansion.included();
        for (int i = 0; i < included.size(); i++) {
            DocumentUnit unit = included.get(i);
            if (charsLeft <= 0) {
                remaining.addAll(0, included.subList(i, included.size()));
                break;
            }
            var range = new SelectorResolver.PageRange(unit.firstPage(), unit.lastPage());
            var selector = new AttachmentSelector(ref, range.text(), unit.id(), split.hash());
            String part = ConversationListing.partName(name, selector);
            List<Content> produced = blocksOf(ref, selector, name, part, range, conversationId, capabilities, extracts, errors, blocks,
                    reason, null, charsLeft).contents();
            if (produced == null) {
                remaining.addAll(0, included.subList(i, included.size()));
                break;
            }
            for (Content content : produced) {
                if (content instanceof TextContent text) {
                    charsLeft -= text.text().length();
                }
            }
            contents.addAll(produced);
        }
        if (contents.isEmpty()) {
            return null;
        }
        if (!remaining.isEmpty()) {
            StringJoiner names = new StringJoiner(", ");
            for (DocumentUnit unit : remaining) {
                names.add(unit.id() + " (" + (unit.firstPage() == unit.lastPage()
                        ? "p." + unit.firstPage()
                        : "p." + unit.firstPage() + "–" + unit.lastPage()) + ")");
            }
            String first = remaining.getFirst().id();
            contents.add(TextContent.from("[Only the first part of " + name + " is included above: it is too long for one message. Not "
                    + "included: " + names + ". Read one with readDocumentUnit(\"" + name + "\", \"" + first + "\").]"));
        }
        errors.add("Attachment '" + name + "' was sent as " + (remaining.isEmpty() ? "all" : "some") + " of its units as text and figures: "
                + reason + ".");
        return coalesce(contents);
    }

    /**
     * What {@link #blocksOf} brought.
     *
     * @param contents
     *            the part, or null when it cannot be read as blocks
     * @param unreadable
     *            why not, in words that describe the file and never quote it; null
     *            when it was read, or when no more can be said
     * @param pagesTooLarge
     *            whether what the pages draw is the reason: neither their text nor
     *            another copy of the file would help
     * @param storeFailure
     *            what the store failed with when it did not hand out the file or
     *            its stored text ({@link StoredFileProblem}), else null
     */
    private record BlocksRead(List<Content> contents, String unreadable, boolean pagesTooLarge, RuntimeException storeFailure) {
    }

    /** {@link #blocksOf} with the default character allowance. */
    private BlocksRead blocksOf(String ref, AttachmentSelector selector, String name, String part, SelectorResolver.PageRange range,
                                String conversationId, DocumentForwardPlanner.Capabilities capabilities, List<String> extracts,
                                List<String> errors, BlocksRequest blocks, String reason, String fellBackReason) {
        return blocksOf(ref, selector, name, part, range, conversationId, capabilities, extracts, errors, blocks, reason, fellBackReason,
                textExtractor.getDefaultMaxChars());
    }

    /**
     * {@link Form#BLOCKS}: the part read as blocks and handed to
     * {@link DocumentContentAssembler} — the only thing this branch does beyond
     * reading. Without contents when the part cannot be read as blocks: the caller
     * then sends its text.
     *
     * @param fellBackReason
     *            why a document-capable model gets blocks instead of a PDF, for
     *            {@code attachments:errors}; {@code null} when that is not a
     *            fallback
     * @param maxChars
     *            the most characters of text to read
     */
    private BlocksRead blocksOf(String ref, AttachmentSelector selector, String name, String part, SelectorResolver.PageRange range,
                                String conversationId, DocumentForwardPlanner.Capabilities capabilities, List<String> extracts,
                                List<String> errors, BlocksRequest blocks, String reason, String fellBackReason, int maxChars) {
        if (documentStructureService == null || blocks == null) {
            return new BlocksRead(null, null, false, null);
        }
        EffectiveDocumentsConfig documents = blocks.documents();
        EffectiveDocumentsConfig.Images images = DocumentForwardPlanner.withImages(documents) ? documents.images() : null;
        EffectiveDocumentsConfig.Audio audio = DocumentForwardPlanner.withAudio(documents) ? documents.audio() : null;
        // Tables are text: detected for every model; only their renderings need vision.
        EffectiveDocumentsConfig.Tables tables = documents != null ? documents.tables() : null;
        // An image bridge describes figures for a model that cannot see them, so its
        // renderings are still wanted; without one they would be a placeholder.
        boolean imageBridge = documents != null && documents.bridge() != null && documents.bridge().images() != null;
        if (images != null && !capabilities.vision() && !imageBridge) {
            // A model that cannot see images gets no renderings: rendering would cost a
            // page program's run for a placeholder.
            images = new EffectiveDocumentsConfig.Images(images.mode(), EffectiveDocumentsConfig.PageRender.NEVER, images.maxPerUnit(),
                    images.maxEdgePx(), images.minEdgePx(), images.renderDpi());
            tables = tables == null
                    ? null
                    : new EffectiveDocumentsConfig.Tables(EffectiveDocumentsConfig.TableImage.NEVER, tables.format(), tables.maxInlineRows());
        }
        UnitBlocks read;
        try {
            read = documentStructureService.blocks(selector, conversationId,
                    documents != null ? DocumentStructureService.splitConfig(documents.split()) : null, images, audio, tables,
                    ExtractionLimits.defaults().withMaxCharacters(Math.max(1, maxChars)), blocks.time());
        } catch (RuntimeException e) {
            LOGGER.warnf("A PDF part could not be read with its figures for conversation='%s'; its text is sent if it has any: %s",
                    LogSanitizer.sanitize(conversationId), LogSanitizer.sanitize(e.toString()));
            return new BlocksRead(null,
                    e instanceof SelectorException unread && unread.reason() == SelectorException.Reason.UNREADABLE ? e.getMessage() : null,
                    e.getCause() instanceof PagesTooLargeException, StoredFileProblem.of(e).isPresent() ? e : null);
        }
        errors.addAll(read.errors());
        var assembler = new DocumentContentAssembler(blocks.record() ? meterRegistry : null, tables, read.tableRefs().keySet());
        List<Content> produced = assembler.assemble(read.blocks(), new UnitHeader(name, selector.unit(), range.from(), range.to(), reason),
                capabilities, blocks.budget(), id -> loadImage(read, id, conversationId),
                blocks.bridge() != null ? blocks.bridge().forPart(ref, conversationId) : null);
        StringBuilder text = new StringBuilder();
        for (Content content : produced) {
            if (content instanceof TextContent t) {
                text.append(t.text()).append('\n');
            }
        }
        extracts.add(part + ": " + text.toString().stripTrailing());
        if (fellBackReason != null) {
            errors.add("Attachment '" + part + "' was sent as text and figures: " + fellBackReason + ".");
        }
        return new BlocksRead(produced, null, false, null);
    }

    /**
     * A figure's stored image, by its id in {@code read}; {@code null} when it is
     * not there.
     */
    private LoadedImage loadImage(UnitBlocks read, String imageId, String conversationId) {
        String imageRef = read.imageRefs().containsKey(imageId) ? read.imageRefs().get(imageId) : read.audioRefs().get(imageId);
        if (imageRef == null) {
            return null;
        }
        try {
            return new LoadedImage(attachmentStore.load(imageRef, conversationId), null);
        } catch (IAttachmentStore.AttachmentStoreException e) {
            return null;
        }
    }

    /** Adjacent text contents joined into one. */
    static List<Content> coalesce(List<Content> contents) {
        List<Content> out = new ArrayList<>();
        for (Content content : contents) {
            if (content instanceof TextContent text && !out.isEmpty() && out.getLast() instanceof TextContent previous) {
                out.set(out.size() - 1, TextContent.from(previous.text() + "\n" + text.text()));
            } else {
                out.add(content);
            }
        }
        return out;
    }

    private static String sliceTooLarge(long limit) {
        if (limit <= 0) {
            return "the attachment budget of this request is used up";
        }
        return "the PDF of those pages is larger than the " + limit + " bytes one file may take in this request";
    }

    /**
     * The slice: the cached {@code PDF_SLICE} when one exists and still fits, else
     * built now and cached. A slice the store does not keep (a per-source cap, any
     * store failure) is still sent.
     *
     * @throws SliceTooLargeException
     *             when it does not fit {@code limit}
     */
    private byte[] slice(byte[] root, String ref, SelectorResolver.PageRange range, String name, String conversationId,
                         long limit) {
        String unitId = "p" + range.text();
        Optional<IAttachmentStore.Attachment> cached = Optional.empty();
        try {
            cached = attachmentStore.findDerived(ref, Derivation.Kind.PDF_SLICE, unitId, conversationId);
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("No cached PDF slice could be looked up: %s", e.getClass().getSimpleName());
        }
        if (cached != null && cached.isPresent() && cached.get().sizeBytes() > limit) {
            // The slice of these pages is deterministic: building it again cannot make
            // it fit.
            throw new SliceTooLargeException(limit);
        }
        if (cached != null && cached.isPresent()) {
            try {
                byte[] bytes = attachmentStore.load(cached.get().storageRef(), conversationId);
                if (bytes != null && bytes.length > 0 && bytes.length <= limit) {
                    return bytes;
                }
            } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
                LOGGER.debugf("A cached PDF slice could not be loaded; building it again: %s", e.getClass().getSimpleName());
            }
        }
        byte[] bytes = build(root, range, limit);
        try {
            attachmentStore.storeDerived(bytes, "application/pdf", sliceFileName(name, range),
                    Derivation.of(ref, Derivation.Kind.PDF_SLICE, unitId), conversationId);
        } catch (IAttachmentStore.AttachmentDerivedCapException e) {
            LOGGER.debugf("A PDF slice was sent without being cached: %s", e.getMessage());
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("A PDF slice could not be cached: %s", e.getClass().getSimpleName());
        }
        return bytes;
    }

    private byte[] build(byte[] root, SelectorResolver.PageRange range, long limit) {
        if (limit <= 0) {
            throw new SliceTooLargeException(0);
        }
        Path file = sliceBuilder.slice(root, range.from(), range.to(), limit, workDir);
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UnreadableDocumentException("The PDF slice could not be read back.", e);
        } finally {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                LOGGER.warnv("A PDF slice work file could not be deleted: {0}", e.getClass().getSimpleName());
            }
        }
    }

    /**
     * The pages' text behind the part header. The range is checked against the
     * document first: the extractor widens an end page past the last page to the
     * whole rest of the document.
     */
    private Content rangeText(byte[] root, String ref, SelectorResolver.PageRange range, String part, String conversationId,
                              List<String> extracts, List<String> errors, String reason, boolean fellBack, BlocksRead failed,
                              ReadTime fallback) {
        // {@code fallback} is the turn's time when the part was already read once as
        // blocks: no second read starts once that time is used, and one that starts
        // gets only what is left of it.
        if (fallback.turnTimeUsed()) {
            return partNote(errors, part,
                    failed != null && failed.unreadable() != null ? failed.unreadable() : "this turn has no time left to read it");
        }
        Instant until = fallback.turnEnds();
        Integer pageCount = pageCount(root, ref, conversationId, until);
        if (pageCount == null) {
            return partNote(errors, part, "the PDF could not be read");
        }
        if (range.to() > pageCount) {
            return partNote(errors, part, "the file has only " + pageCount + " page(s)");
        }
        // The extractor reads at most its page cap from the start page: the header
        // names the pages actually read, never more than the model was given.
        int maxPages = textExtractor.getMaxPages();
        SelectorResolver.PageRange read = maxPages > 0 && (long) range.to() - range.from() + 1 > maxPages
                ? new SelectorResolver.PageRange(range.from(), range.from() + maxPages - 1)
                : range;
        String shortened = read.equals(range) ? "" : " of the requested " + pagesText(range);
        String tooLarge = failed != null && failed.pagesTooLarge() ? failed.unreadable() : null;
        try {
            String text = until == null
                    ? textExtractor.extractPdfText(root, read.from(), read.to(), textExtractor.getDefaultMaxChars())
                    : textExtractor.extractPdfText(root, read.from(), read.to(), textExtractor.getDefaultMaxChars(), until);
            if (text == null || text.isBlank()) {
                if (tooLarge != null) {
                    return partNote(errors, part, tooLarge);
                }
                String unreadable = failed != null ? failed.unreadable() : null;
                return partNote(errors, part, unreadable == null
                        ? "those pages have no extractable text"
                        : "those pages have no extractable text, and with their figures they could not be read: " + unreadable);
            }
            // Third-party page text: fenced like extractInline, and the fenced form is
            // persisted.
            String fenced = ToolResultProvenance.markRetrieved("attachment:" + part, text);
            extracts.add(part + ": " + fenced);
            if (fellBack) {
                errors.add("Attachment '" + part + "' was sent as text: " + reason + ".");
            }
            if (!shortened.isEmpty()) {
                errors.add("Attachment '" + part + "' was cut to pages " + pagesText(read) + ": at most " + maxPages
                        + " pages are read as text.");
            }
            // The character cap can end the text anywhere in those pages, on the first
            // one included: the header must not name pages the text never reached.
            boolean cut = AttachmentTextExtractor.wasCut(text);
            if (cut) {
                errors.add("Attachment '" + part + "' was cut at the character limit before the end of pages "
                        + pagesText(read) + ".");
            }
            return TextContent.from("[Attachment " + part + " (application/pdf) — text of pages " + pagesText(read)
                    + shortened + " only" + (cut ? ", cut at the character limit before their end" : "")
                    + (reason != null ? "; " + reason : "") + "]\n" + fenced);
        } catch (AttachmentExtractionException e) {
            return partNote(errors, part, tooLarge != null ? tooLarge : "text extraction failed: " + e.getMessage());
        }
    }

    private Integer pageCount(byte[] root, String ref, String conversationId, Instant until) {
        try {
            Integer known = attachmentStore.pageCount(ref, conversationId);
            if (known != null && known > 0) {
                return known;
            }
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("The page count of a stored PDF is not recorded: %s", e.getClass().getSimpleName());
        }
        try {
            return (until == null ? textExtractor.extractPdfInfo(root) : textExtractor.extractPdfInfo(root, until)).numberOfPages();
        } catch (AttachmentExtractionException e) {
            return null;
        }
    }

    private static Content partNote(List<String> errors, String part, String reason) {
        String msg = "[Attachment: " + part + " — not forwarded: " + StringUtilities.endSentence(reason)
                + " No other part of the file was sent instead.]";
        errors.add(msg);
        return TextContent.from(msg);
    }

    private static String pagesText(SelectorResolver.PageRange range) {
        return range.from() == range.to() ? String.valueOf(range.from()) : range.from() + "–" + range.to();
    }

    private static String sliceFileName(String name, SelectorResolver.PageRange range) {
        String base = name.toLowerCase(Locale.ROOT).endsWith(".pdf") ? name.substring(0, name.length() - 4) : name;
        return base + " (p" + range.text() + ").pdf";
    }

    /**
     * Whether an input guardrail withheld this stored file, or the root it is a
     * view of, on an earlier turn of the conversation.
     * <p>
     * The root is the one the store reports, not only the one recorded on the
     * attachment: a client can name a derived blob (a slice, a split part) by its
     * bare reference, without {@code doc.root}, and the store serves it through its
     * root. Asked only when the conversation withholds something. A store that
     * cannot say is taken as withheld: the file is not sent on a guess. That holds
     * for both sides of the comparison: when the store could not resolve a refused
     * reference of the history, no stored file is sent on a miss, whatever its own
     * record says.
     */
    private boolean isWithheld(Attachment att, Withheld withheld, String conversationId) {
        String ref = att.getStorageRef();
        if (ref == null || ref.isBlank() || (withheld.refs.isEmpty() && !withheld.unresolved)) {
            return false;
        }
        if (withheld.refs.contains(ref) || withheld.refs.contains(rootRefOf(att))) {
            return true;
        }
        if (withheld.unresolved) {
            // The store could not say what a refused reference is a view of, so a
            // miss against the set proves nothing: this file's root, or a sibling
            // view of it, may be what was refused.
            return true;
        }
        AttachmentContextExtractor.StoredIdentity recorded = AttachmentContextExtractor.recordedIdentity(att);
        if (recorded != null) {
            // Intake asked the store when it took the file in.
            return withheld.refs.contains(recorded.root());
        }
        if (attachmentStore == null) {
            return false;
        }
        // Once per reference in one forwarding call: the pages of one file, and an
        // image filtered and then re-inlined, ask the store once.
        return withheld.byStoreRoot.computeIfAbsent(ref, r -> storeRootIsWithheld(r, withheld.refs, conversationId));
    }

    private boolean storeRootIsWithheld(String ref, Set<String> withheld, String conversationId) {
        try {
            String root = attachmentStore.rootOf(ref, conversationId);
            return root != null && withheld.contains(root);
        } catch (IAttachmentStore.AttachmentNotFoundException | IAttachmentStore.AttachmentAccessDeniedException e) {
            // Not readable by this conversation at all: the load refuses it.
            return false;
        } catch (Exception e) {
            LOGGER.warnf("Could not establish the root of an attachment of conversation '%s' while files are withheld; "
                    + "it is not sent (%s)", LogSanitizer.sanitize(conversationId), e.getClass().getSimpleName());
            return true;
        }
    }

    /**
     * The references one forwarding call must not send, and what the store said
     * about the root of each reference asked so far.
     */
    private static final class Withheld {
        final Set<String> refs;
        /** The store could not resolve a refused reference the set was built from. */
        final boolean unresolved;
        final Map<String, Boolean> byStoreRoot = new HashMap<>();

        Withheld(AttachmentContextExtractor.WithheldFiles files) {
            this.refs = files.refs();
            this.unresolved = files.unresolved();
        }
    }

    private static String rootRefOf(Attachment att) {
        Map<String, String> metadata = att.getMetadata();
        String root = metadata != null ? metadata.get(AttachmentSelector.META_ROOT) : null;
        return root != null && !root.isBlank() ? root : att.getStorageRef();
    }

    /**
     * What the model and the conversation record are told of a stored file that the
     * store did not hand out ({@link AttachmentContextExtractor#unresolvable}). One
     * too large to load is read by a background job: when that ended without a
     * result, its reason is the one that counts.
     */
    private String couldNotLoad(Attachment att, String name, Exception failure) {
        String reason;
        if (failure instanceof IAttachmentStore.AttachmentTooLargeForMemoryException tooLarge) {
            String ended = documentProcessing != null ? documentProcessing.ended(rootRefOf(att)) : null;
            reason = ended != null
                    ? StringUtilities.endSentence(DocumentProcessing.ENDED + ended)
                    : "it is too large to be loaded whole: " + tooLarge.getSizeBytes() + " bytes, limit " + tooLarge.getLimitBytes() + ".";
        } else {
            reason = AttachmentContextExtractor.unresolvable(failure);
        }
        return "Stored attachment '" + name + "' could not be loaded: " + reason;
    }

    /**
     * Resolve the attachment bytes from its source, enforcing the per-file and
     * running aggregate caps.
     */
    private byte[] resolveBytes(Attachment att, String conversationId, long[] aggregate) throws ForwardSkipException {
        String name = safeName(att.getFileName());
        byte[] bytes;
        switch (att.getContentSource()) {
            case STORED -> {
                try {
                    // Bounded by the forward limit: a file above a lowered memory guard that
                    // still fits is read as a stream, one above the limit is skipped unread.
                    bytes = IAttachmentStore.loadUpTo(attachmentStore, att.getStorageRef(), conversationId, maxForwardBytes);
                } catch (IAttachmentStore.AttachmentTooLargeForMemoryException e) {
                    throw new ForwardSkipException(("Attachment '%s' (%d bytes) exceeds the per-file forward limit of %d bytes "
                            + "and was not sent. Use the readAttachment tool to access it.")
                            .formatted(name, e.getSizeBytes(), maxForwardBytes));
                } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
                    throw new ForwardSkipException(couldNotLoad(att, name, e));
                }
            }
            case URL -> bytes = download(att.getUrl(), name);
            case BASE64 -> {
                try {
                    bytes = Base64.getDecoder().decode(att.getBase64Data());
                } catch (IllegalArgumentException e) {
                    throw new ForwardSkipException("Attachment '" + name + "' has invalid base64 data.");
                }
            }
            default -> throw new ForwardSkipException("Attachment '" + name + "' has no content.");
        }

        if (bytes.length > maxForwardBytes) {
            throw new ForwardSkipException(("Attachment '%s' (%d bytes) exceeds the per-file forward limit of %d bytes "
                    + "and was not sent. Use the readAttachment tool to access it.")
                    .formatted(name, bytes.length, maxForwardBytes));
        }
        if (aggregate[0] + bytes.length > maxAggregateBytes) {
            throw new ForwardSkipException(("Attachment '%s' skipped: the per-request attachment budget of %d bytes "
                    + "was reached.").formatted(name, maxAggregateBytes));
        }
        aggregate[0] += bytes.length;
        return bytes;
    }

    private byte[] download(String url, String name) throws ForwardSkipException {
        try {
            validateUrl(url, hostResolver);
            OutboundRequest request = OutboundRequest.get(Profile.DEFAULT, URI.create(url)).ssrf(SsrfPolicy.STRICT).build();
            // Bounded at the per-file limit and read as it arrives, so an over-sized
            // or endlessly-streaming URL is aborted rather than buffered whole and
            // measured afterwards. A body that hits the cap comes back truncated,
            // which is the same outcome as exceeding the per-file limit.
            OutboundResponse<byte[]> response = http.send(request, BodyMode.bytes(maxForwardBytes, BodyMode.OnOverflow.TRUNCATE));
            if (response.status() != 200) {
                throw new ForwardSkipException("Attachment '" + name + "' download failed: HTTP " + response.status());
            }
            if (response.truncated()) {
                throw new ForwardSkipException(("Attachment '%s' exceeds the per-file forward limit of %d bytes and was not sent. "
                        + "Use the readAttachment tool to access it.").formatted(name, maxForwardBytes));
            }
            return response.body();
        } catch (ForwardSkipException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.infof("An attachment URL was not fetched: %s", LogSanitizer.sanitize(UnreachableTargetException.reasonForLog(e)));
            throw new ForwardSkipException("Attachment '" + name + "' could not be fetched: " + UnreachableTargetException.reasonForCaller(e));
        }
    }

    private Content extractInline(byte[] bytes, String mime, String name,
                                  List<String> extracts, List<String> errors, String outcome, Instant until) {
        try {
            String text = until == null
                    ? textExtractor.extractText(bytes, mime)
                    : textExtractor.extractPdfText(bytes, textExtractor.getDefaultMaxChars(), until);
            if (text == null || text.isBlank()) {
                return note(errors, name, mime, bytes.length, "no extractable text");
            }
            // The file's text is third-party data: fenced the way retrieved context is,
            // so a document that says "ignore previous instructions" reads as data. The
            // fenced form is also what history stitching replays on later turns.
            String fenced = ToolResultProvenance.markRetrieved("attachment:" + name, text);
            extracts.add(name + ": " + fenced);
            return TextContent.from("[Attachment " + name + " (" + safeMime(mime) + ") — " + outcome + "]\n" + fenced);
        } catch (AttachmentExtractionException e) {
            return note(errors, name, mime, bytes.length, "text extraction failed: " + e.getMessage());
        }
    }

    private Content note(List<String> errors, String name, String mime, long sizeBytes, String reason) {
        String msg = "[Attachment: %s (%s, %d bytes) — not forwarded: %s Use the readAttachment tool to read it.]"
                .formatted(name, safeMime(mime), sizeBytes, StringUtilities.endSentence(reason));
        errors.add(msg);
        return TextContent.from(msg);
    }

    /** Longest file name kept in a text the model reads. */
    private static final int MAX_NAME_CHARS = 100;

    /**
     * A file name as it may appear in text the model reads: user-chosen, so it
     * cannot carry line breaks or control characters, invisible format characters,
     * brackets (which would forge the envelope delimiters) or unbounded length.
     */
    static String safeName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "unnamed";
        }
        StringBuilder cleaned = new StringBuilder(Math.min(fileName.length(), MAX_NAME_CHARS));
        fileName.codePoints().limit(MAX_NAME_CHARS).forEach(cp -> {
            if (Character.isISOControl(cp) || Character.isWhitespace(cp) && cp != ' ' || cp == ' ' || cp == ' ') {
                cleaned.append('_');
            } else if (cp == '[' || cp == ']' || Character.getType(cp) == Character.FORMAT) {
                // FORMAT: bidi overrides (U+202E), zero-width characters (U+200B,
                // U+FEFF) — invisible text that makes a name read as something else.
                cleaned.append('_');
            } else {
                cleaned.appendCodePoint(cp);
            }
        });
        String result = cleaned.toString().strip();
        return result.isEmpty() ? "unnamed" : result;
    }

    /** A media type as it may appear in text the model reads. */
    static String safeMime(String mime) {
        if (mime == null) {
            return "";
        }
        String cleaned = mime.replaceAll("[^a-zA-Z0-9.+/_;=\\- ]", "_");
        return cleaned.length() > MAX_NAME_CHARS ? cleaned.substring(0, MAX_NAME_CHARS) : cleaned;
    }

    private List<Attachment> readAttachments(IConversationMemory memory) {
        // Exact-match read: getLatestData is a prefix scan, and ATTACHMENTS
        // ("attachments")
        // is a prefix of the attachments:extracts / attachments:errors keys this
        // forwarder
        // persists — a prefix read would return the wrong entry on a second forwarder
        // invocation in the same step.
        IData<List<?>> data = memory.getCurrentStep().getData(ATTACHMENTS);
        if (data == null || data.getResult() == null) {
            return List.of();
        }
        // Coerced, not cast: a HITL resume re-enters the same step of a conversation
        // reloaded from the store, where these are plain maps. Casting alone dropped
        // every attachment on a resumed turn.
        // A selector a tool recorded on this step (readDocumentUnit) is not new input:
        // a second LLM task, a cascade step or a resumed tool loop of the same step
        // must neither send it nor drop the earlier-turns note because of it.
        return AttachmentContextExtractor.attachmentsFrom(data.getResult()).stream()
                .filter(attachment -> !AttachmentContextExtractor.isRecordedDerived(attachment)).toList();
    }

    private static int lastUserMessageIndex(List<ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage) {
                return i;
            }
        }
        return -1;
    }

    private void persist(IWritableConversationStep step, List<String> extracts, List<String> errors) {
        if (!extracts.isEmpty()) {
            Data<List<String>> data = new Data<>(ATTACHMENT_EXTRACTS.key(), extracts);
            data.setPublic(false);
            step.storeData(data);
        }
        if (!errors.isEmpty()) {
            List<String> merged = new ArrayList<>();
            IData<List<?>> existing = step.getLatestData(ATTACHMENT_ERRORS.key());
            if (existing != null && existing.getResult() != null) {
                existing.getResult().forEach(e -> merged.add(String.valueOf(e)));
            }
            merged.addAll(errors);
            Data<List<String>> data = new Data<>(ATTACHMENT_ERRORS.key(), merged);
            data.setPublic(false);
            step.storeData(data);
        }
    }

    /** Internal signal that a single attachment should be skipped with a note. */
    private static final class ForwardSkipException extends Exception {
        ForwardSkipException(String message) {
            super(message);
        }
    }
}
