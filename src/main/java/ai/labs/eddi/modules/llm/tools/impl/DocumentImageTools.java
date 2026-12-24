/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.ReadTime;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.documents.SelectorResolver;
import ai.labs.eddi.engine.documents.UnitBlocks;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.StringUtilities;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * {@code extractDocumentImages}: the figures of one chapter (unit) or page
 * range of a PDF, each recorded as a file of the conversation so that it can be
 * handed to another agent by name.
 * <p>
 * Built beside {@link DocumentTools} by {@code DocumentToolsProvider}, and only
 * when the task's effective {@code documents.images.mode} is set: a task that
 * takes no images from documents has no such tool (gated by absence), rather
 * than a tool that always refuses.
 * <p>
 * <b>The model does not see the images this turn.</b> The tool loop is text
 * only, and nothing injects an image into the same turn. Each figure is written
 * into the current step's {@code attachments} as a derived selector — its
 * stored {@code IMAGE} file, marked {@link AttachmentSelector#META_DERIVED},
 * with its root in {@link AttachmentSelector#META_ROOT} — so that it is an
 * entry of the conversation's listing from now on. It reaches a model on a
 * delegate's turn after a share, or on a later turn of this agent, where the
 * most recent images are shown again on a turn that brings no new files. The
 * tool's description says so.
 * <p>
 * Names in, capabilities never: the model names a file of its listing and a
 * unit or pages; the reply names the figures by display name and never shows a
 * storage reference. Captions are data from the document and come behind the
 * data header. At most
 * {@code eddi.documents.tools.max-image-extractions-per-turn} calls per turn
 * and task, each taking at most {@code images.maxPerUnit} figures.
 *
 * @since 6.7.0
 */
@Vetoed
public class DocumentImageTools {

    private static final Logger LOGGER = Logger.getLogger(DocumentImageTools.class);

    /**
     * Step-data key prefix of an LLM task's {@code extractDocumentImages} count
     * this turn; the task id follows ({@code default} without one).
     */
    public static final String KEY_EXTRACTIONS_PREFIX = "documents:imageExtractions:";

    /** Longest caption quoted. */
    static final int MAX_CAPTION_CHARS = 300;

    private final IConversationMemory memory;
    private final IAttachmentStore store;
    private final DocumentStructureService structure;
    private final DocumentTools documentTools;
    private final SplitConfig split;
    private final EffectiveDocumentsConfig.Images images;
    private final EffectiveDocumentsConfig.Tables tables;
    private final TurnCounter extractions;
    private final int maxExtractionsPerTurn;

    /**
     * @param documentTools
     *            the turn's {@link DocumentTools}, for naming a file the same way
     * @param split
     *            the task's split; {@code null} for the defaults
     * @param images
     *            the task's effective {@code images} block
     * @param tables
     *            the task's effective {@code tables} block; null renders no table
     * @param extractions
     *            the task's count this turn ({@link TurnCounter#onStep})
     * @param maxExtractionsPerTurn
     *            {@code eddi.documents.tools.max-image-extractions-per-turn}
     */
    public DocumentImageTools(IConversationMemory memory, IAttachmentStore store, DocumentStructureService structure,
            DocumentTools documentTools, SplitConfig split, EffectiveDocumentsConfig.Images images, EffectiveDocumentsConfig.Tables tables,
            TurnCounter extractions, int maxExtractionsPerTurn) {
        this.memory = Objects.requireNonNull(memory, "memory");
        this.store = Objects.requireNonNull(store, "store");
        this.structure = Objects.requireNonNull(structure, "structure");
        this.documentTools = Objects.requireNonNull(documentTools, "documentTools");
        this.split = split != null ? split : SplitConfig.defaults();
        this.images = Objects.requireNonNull(images, "images");
        this.tables = tables;
        this.extractions = extractions != null ? extractions : TurnCounter.local();
        this.maxExtractionsPerTurn = maxExtractionsPerTurn;
    }

    @Tool("Extracts the figures (embedded images and, where this agent renders them, rendered pages, figures or tables) of one chapter (unit) or page range of a PDF in this conversation and records each "
            + "as a file of this conversation, named in the result, so that it can be handed to another agent (converseWithAgent "
            + "attachments). Returns the figures' names, pages, sizes and captions as text. You cannot see the images in this turn: "
            + "tool results are text only. Do not describe what a figure shows. An image reaches a model when another agent receives "
            + "it, or on a later turn of this conversation that brings no new files (the most recent images are shown again then). "
            + "Pass a unit id from describeDocument, or a page range such as p4-9.")
    public String extractDocumentImages(@P("File name or number from listAttachments") String file,
                                        @P("Unit id from describeDocument (e.g. u3), or pages such as p4-9") String unitOrPages) {
        DocumentTools.Lookup lookup = documentTools.lookup(file);
        if (lookup.refusal() != null) {
            return lookup.refusal();
        }
        ConversationListing.Entry root = lookup.root();
        String requested = unitOrPages != null && !unitOrPages.isBlank() ? unitOrPages : lookup.partText();
        DocumentTools.Part part = DocumentTools.parsePart(requested);
        if (part == null) {
            String what = requested == null || requested.isBlank()
                    ? "Name a unit of '"
                    : "'" + DocumentTools.echo(requested) + "' is not a unit of '";
            return what + root.displayName() + "'. Use a unit id that describeDocument shows (for example u3), or pages such as p4-9.";
        }
        if (extractions.get() >= maxExtractionsPerTurn) {
            return "Not extracted: at most " + maxExtractionsPerTurn + " image extractions can be made per turn. Answer with what you "
                    + "have, or extract more on the next turn.";
        }
        // Counted before the file is read: a refusal below still cost a lookup.
        extractions.increment();
        String conversationId = memory.getConversationId();
        AttachmentSelector selector;
        UnitBlocks read;
        try {
            ReadTime time = ReadTime.of(memory);
            selector = structure.resolve(root.rootRef(), conversationId, part.unit(), part.pages(), null, split, time);
            read = structure.blocks(selector, conversationId, split, images, null, tables, ExtractionLimits.defaults(),
                    time);
        } catch (SelectorException e) {
            return "Could not extract images from " + DocumentTools.echo(requested) + " of '" + root.displayName() + "': "
                    + StringUtilities.endSentence(e.getMessage());
        } catch (RuntimeException e) {
            LOGGER.warnf("extractDocumentImages failed in conversation '%s': %s", LogSanitizer.sanitize(conversationId),
                    e.getClass().getSimpleName());
            return "Could not extract images from " + DocumentTools.echo(requested) + " of '" + root.displayName()
                    + "': the document could not be read.";
        }
        SelectorResolver.PageRange range = SelectorResolver.parsePages(selector.pages());

        List<String> lines = new ArrayList<>();
        List<Attachment> recorded = new ArrayList<>();
        int notIncluded = 0;
        for (Block block : read.blocks()) {
            if (block instanceof ImageBlock image) {
                String ref = read.imageRefs().get(image.imageId());
                if (ref == null) {
                    continue;
                }
                IAttachmentStore.Attachment meta = metadata(ref, conversationId);
                String mime = meta != null && meta.mimeType() != null ? meta.mimeType() : "image/png";
                long size = meta != null ? meta.sizeBytes() : 0;
                String name = imageName(root.displayName(), image);
                Attachment entry = new Attachment(mime, name, size, ref);
                entry.getMetadata().put(AttachmentSelector.META_DERIVED, "true");
                entry.getMetadata().put(AttachmentSelector.META_ROOT, root.rootRef());
                recorded.add(entry);
                String caption = caption(image.caption());
                lines.add("- \"" + name + "\": page " + image.page() + ", " + image.w() + "×" + image.h() + " px, " + kilobytes(size)
                        + (caption != null ? ", caption: \"" + caption + "\"" : ""));
            } else if (block instanceof TextBlock text
                    && text.text() != null && text.text().startsWith("[Image on page ")) {
                notIncluded++;
            }
        }
        record(recorded);

        StringBuilder out = new StringBuilder();
        out.append(DocumentTools.describePart(selector, root.displayName(), range)).append('\n');
        if (recorded.isEmpty()) {
            out.append("No figures were extracted from these pages");
            out.append(notIncluded > 0 ? " (" + notIncluded + " could not be included)." : ".");
            appendErrors(out, read.errors());
            return out.toString();
        }
        out.append("Extracted ").append(recorded.size()).append(recorded.size() == 1 ? " figure" : " figures")
                .append(", recorded as files of this conversation. Hand one to another agent by its name (converseWithAgent "
                        + "attachments). You cannot see these images in this turn; they are shown to a model when another agent "
                        + "receives them, or on a later turn of this conversation that brings no new files.\n");
        if (notIncluded > 0) {
            out.append(notIncluded).append(notIncluded == 1 ? " more figure" : " more figures")
                    .append(" could not be included (a limit was reached, or the image could not be read).\n");
        }
        out.append(DocumentTools.DATA_HEADER).append(" (captions)\n");
        out.append(String.join("\n", lines));
        appendErrors(out, read.errors());
        return out.toString();
    }

    private void appendErrors(StringBuilder out, List<String> errors) {
        for (String error : errors) {
            out.append('\n').append("Note: ").append(error);
        }
        if (asksForRenders() && !PdfPageRenderer.availability().available()) {
            out.append('\n').append("Note: ").append(RENDERING_UNAVAILABLE);
        }
    }

    /** Said when this agent asks for renderings and the server cannot make them. */
    static final String RENDERING_UNAVAILABLE = "Page rendering is not available on this server, so rendered pages, figures and "
            + "tables are not included; only images the PDF embeds are.";

    private boolean asksForRenders() {
        boolean pages = images.pageRender() != null && images.pageRender() != EffectiveDocumentsConfig.PageRender.NEVER;
        boolean tableImages = tables != null && tables.image() != null && tables.image() != EffectiveDocumentsConfig.TableImage.NEVER;
        return pages || tableImages;
    }

    /**
     * {@code "<file> — image p.<page> <id>"}: built from the file's display name,
     * the page and the extractor's image id — never from the caption, which is
     * document data — and without {@code #}, which a name parser reads as a part.
     */
    static String imageName(String fileName, ImageBlock image) {
        String id = image.imageId() == null ? "" : image.imageId().replaceAll("[^A-Za-z0-9._-]", "_");
        return fileName + " — image p." + image.page() + (id.isEmpty() ? "" : " " + id);
    }

    private static String kilobytes(long bytes) {
        return bytes >= 1024 ? (bytes + 512) / 1024 + " KB" : bytes + " bytes";
    }

    /**
     * A caption as data: one line, no brackets or quotes that end the quote,
     * bounded.
     */
    static String caption(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        StringBuilder cleaned = new StringBuilder();
        raw.strip().codePoints().limit(MAX_CAPTION_CHARS).forEach(cp -> {
            if (cp == '"') {
                cleaned.append('\'');
            } else if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT || Character.isWhitespace(cp)) {
                cleaned.append(' ');
            } else {
                cleaned.appendCodePoint(cp);
            }
        });
        String result = cleaned.toString().strip();
        return result.isEmpty() ? null : result;
    }

    private IAttachmentStore.Attachment metadata(String ref, String conversationId) {
        try {
            return store.getMetadata(ref, conversationId);
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Appends the figures to the current step's {@link MemoryKeys#ATTACHMENTS},
     * each once per step.
     */
    private void record(List<Attachment> figures) {
        IWritableConversationStep step = memory.getCurrentStep();
        if (step == null || figures.isEmpty()) {
            return;
        }
        IData<List<?>> existing = step.getData(MemoryKeys.ATTACHMENTS);
        List<Object> all = new ArrayList<>();
        if (existing != null && existing.getResult() != null) {
            all.addAll(existing.getResult());
        }
        Set<String> present = new HashSet<>();
        for (Attachment attachment : AttachmentContextExtractor.attachmentsFrom(all)) {
            if (AttachmentContextExtractor.isRecordedDerived(attachment) && attachment.getStorageRef() != null) {
                present.add(attachment.getStorageRef().toLowerCase(Locale.ROOT));
            }
        }
        boolean added = false;
        for (Attachment figure : figures) {
            if (present.add(figure.getStorageRef().toLowerCase(Locale.ROOT))) {
                all.add(figure);
                added = true;
            }
        }
        if (!added) {
            return;
        }
        Data<List<?>> data = new Data<>(MemoryKeys.ATTACHMENTS.key(), all);
        data.setPublic(existing == null || existing.isPublic());
        step.storeData(data);
    }
}
