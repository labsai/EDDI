/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;

/**
 * Decides in which form a PDF attachment reaches a model — the one place that
 * decision is made, so that each form is one branch here and one dispatch case
 * in {@link AttachmentForwarder}, not another set of conditions spread through
 * it.
 * <p>
 * Pure: no store, no memory, no I/O.
 * <table>
 * <caption>Forms, in the order they are tried</caption>
 * <tr>
 * <th>Attachment</th>
 * <th>Condition</th>
 * <th>Form</th>
 * </tr>
 * <tr>
 * <td>whole stored file</td>
 * <td>the blob is larger than {@code eddi.attachments.max-size-bytes} (it
 * cannot be loaded), whatever the configuration; or {@code structure} is not
 * {@code OFF} and the document is over {@code large.thresholdPages} or
 * {@code large.thresholdBytes} — see {@link #card}</td>
 * <td>{@link Form#CARD}: a short text in place of the document; the file is
 * never read</td>
 * </tr>
 * <tr>
 * <td>whole file (no selector, or a selector without a part)</td>
 * <td>the model reads PDFs and the file fits the per-file and the remaining
 * per-request budget (or its size is not known)</td>
 * <td>{@link Form#WHOLE_NATIVE} — today's path</td>
 * </tr>
 * <tr>
 * <td>whole file</td>
 * <td>it cannot go natively, and {@code structure} is {@code AUTO_EXPAND}</td>
 * <td>{@link Form#EXPAND}: the document's units as ordered blocks, within the
 * budgets</td>
 * </tr>
 * <tr>
 * <td>whole file</td>
 * <td>otherwise</td>
 * <td>{@link Form#WHOLE_NATIVE} for a model that reads PDFs (the forwarder's
 * size note), else {@link Form#FLAT_TEXT} — today's paths</td>
 * </tr>
 * <tr>
 * <td>a page range</td>
 * <td>{@code unitForm} is {@code BLOCKS}</td>
 * <td>{@link Form#BLOCKS}, whatever the model reads</td>
 * </tr>
 * <tr>
 * <td>a page range</td>
 * <td>the model reads PDFs, and the slice fits the per-file and the remaining
 * per-request budget (or is not built yet)</td>
 * <td>{@link Form#SLICE_NATIVE}</td>
 * </tr>
 * <tr>
 * <td>a page range</td>
 * <td>otherwise, with {@code images.mode} set (there are figures to show) or
 * {@code audio.extract} on (a PDF part does not carry embedded audio)</td>
 * <td>{@link Form#BLOCKS}</td>
 * </tr>
 * <tr>
 * <td>a page range</td>
 * <td>otherwise</td>
 * <td>{@link Form#RANGE_TEXT}</td>
 * </tr>
 * </table>
 * A part is never sent as the whole file: every outcome for a page range is the
 * range, as a PDF, as blocks or as text. A task with no {@code documents} block
 * (or {@code null} here) gets exactly the forms it got before blocks existed —
 * except that a blob too large to load becomes a {@link Form#CARD}, which it
 * could never be sent as anything else.
 *
 * @since 6.8.0
 */
public final class DocumentForwardPlanner {

    private DocumentForwardPlanner() {
    }

    /** How a PDF attachment is sent. */
    public enum Form {
        /** The whole file as a native PDF part. */
        WHOLE_NATIVE,
        /** A PDF of the selected pages only, preceded by a text header. */
        SLICE_NATIVE,
        /** The selected pages' text, under the same header. */
        RANGE_TEXT,
        /** The whole file's text. */
        FLAT_TEXT,
        /**
         * The selected pages as text and figures in reading order
         * ({@link DocumentContentAssembler}).
         */
        BLOCKS,
        /**
         * A whole file that cannot go natively, as its units in {@link #BLOCKS} form:
         * all of them when they fit the budgets, else the first ones and a note naming
         * the rest.
         */
        EXPAND,
        /**
         * A whole stored file too large to send: a short labelled text instead
         * ({@code DocumentCard}) — name, size, pages, processing state and, when the
         * agent has them, the document tools. The file is never loaded or opened.
         */
        CARD
    }

    /**
     * What is known about a whole stored PDF before anything of it is read: its
     * stored size, its recorded page count, and how large a blob may be to be
     * loaded at all.
     *
     * @param sizeBytes
     *            the blob's size as the store records it
     * @param pageCount
     *            the recorded page count; {@code null} when none is recorded (rows
     *            stored before page counts were kept) — then only the size decides
     * @param memoryGuardBytes
     *            {@code eddi.attachments.max-size-bytes}: a blob above it cannot be
     *            loaded; not positive means no such limit is known
     */
    public record Facts(long sizeBytes, Integer pageCount, long memoryGuardBytes) {
    }

    /**
     * Whether a whole stored PDF goes as a {@link Form#CARD}. Exactly two cases:
     * <ol>
     * <li><b>opt-in</b> — the task's {@code structure} is not {@code OFF} and the
     * document is over a threshold: more than {@code large.thresholdPages} pages
     * (only when the page count is known: an unknown count is skipped, not guessed)
     * or more than {@code large.thresholdBytes} bytes;</li>
     * <li><b>hard limit</b> — the blob is larger than the memory guard, whatever
     * the configuration ({@code documents} may be {@code null}).</li>
     * </ol>
     * Otherwise today's forms, unchanged: an agent that configured nothing sends an
     * ordinary PDF of any page count as it always did.
     *
     * @param selector
     *            the attachment's selector; {@code null} (not blob-backed) and a
     *            part are never a card
     */
    public static boolean card(AttachmentSelector selector, Facts facts, EffectiveDocumentsConfig documents) {
        if (selector == null || isPart(selector) || facts == null) {
            return false;
        }
        if (facts.memoryGuardBytes() > 0 && facts.sizeBytes() > facts.memoryGuardBytes()) {
            return true;
        }
        return hasDocumentTools(documents) && overThreshold(facts, documents.large());
    }

    /**
     * Whether a document is over the task's large-document threshold: more pages
     * than {@code thresholdPages} when the count is known, or more bytes than
     * {@code thresholdBytes}.
     */
    static boolean overThreshold(Facts facts, EffectiveDocumentsConfig.Large large) {
        if (facts == null || large == null) {
            return false;
        }
        boolean pages = facts.pageCount() != null && facts.pageCount() > large.thresholdPages();
        return pages || facts.sizeBytes() > large.thresholdBytes();
    }

    /**
     * Whether the task has the document tools — the same switch that assembles
     * them: {@code structure} is not {@code OFF}. A card names the tools only then.
     */
    public static boolean hasDocumentTools(EffectiveDocumentsConfig documents) {
        return documents != null && documents.structure() != null && documents.structure() != EffectiveDocumentsConfig.Structure.OFF;
    }

    /**
     * {@link #plan(AttachmentSelector, Capabilities, Sizes, EffectiveDocumentsConfig)},
     * with the {@link #card} rule tried first.
     */
    public static Form plan(AttachmentSelector selector, Capabilities capabilities, Sizes sizes, EffectiveDocumentsConfig documents,
                            Facts facts) {
        if (card(selector, facts, documents)) {
            return Form.CARD;
        }
        return plan(selector, capabilities, sizes, documents);
    }

    /**
     * What the model can take.
     *
     * @param documents
     *            whether it reads PDFs natively
     * @param vision
     *            whether it sees images; without it a figure is named, not sent
     * @param audio
     *            whether it hears audio; without it an embedded audio file is
     *            named, not sent
     */
    public record Capabilities(boolean documents, boolean vision, boolean audio) {

        /** A model that may read PDFs and sees no images. */
        public Capabilities(boolean documents) {
            this(documents, false, false);
        }

        /** A model that may read PDFs and see images, and hears no audio. */
        public Capabilities(boolean documents, boolean vision) {
            this(documents, vision, false);
        }
    }

    /**
     * The sizes the decision depends on.
     *
     * @param sliceBytes
     *            the size of the PDF that would be sent natively when it is known —
     *            the slice once it is built or cached, the file for a whole file —
     *            else {@code null}
     * @param maxForwardBytes
     *            the per-file forward limit
     * @param aggregateRemaining
     *            what is left of the per-request budget for files
     */
    public record Sizes(Long sliceBytes, long maxForwardBytes, long aggregateRemaining) {

        /** Before a slice exists. */
        public static Sizes beforeSlice(long maxForwardBytes, long aggregateRemaining) {
            return new Sizes(null, maxForwardBytes, aggregateRemaining);
        }

        /** The same sizes once the slice is known. */
        public Sizes withSlice(long bytes) {
            return new Sizes(bytes, maxForwardBytes, aggregateRemaining);
        }

        /**
         * The most a slice (or a whole file) may be: the per-file limit, or what is
         * left of the request budget when that is less.
         */
        public long sliceLimit() {
            return Math.max(0, Math.min(maxForwardBytes, aggregateRemaining));
        }

        /** Whether the native PDF is known to be larger than {@link #sliceLimit()}. */
        boolean tooLarge() {
            return sliceBytes != null && sliceBytes > sliceLimit();
        }
    }

    /**
     * @param selector
     *            the attachment's selector; {@code null} for an attachment that is
     *            not blob-backed (inline, URL), which is always a whole file and is
     *            never expanded
     * @param capabilities
     *            what the model can take
     * @param sizes
     *            the sizes known so far
     * @param documents
     *            the task's effective {@code documents} configuration, or
     *            {@code null} for the defaults: {@code structure}, {@code unitForm}
     *            and {@code images.mode} decide between the forms
     */
    public static Form plan(AttachmentSelector selector, Capabilities capabilities, Sizes sizes,
                            EffectiveDocumentsConfig documents) {
        boolean nativePdf = capabilities != null && capabilities.documents();
        boolean tooLarge = sizes != null && sizes.tooLarge();
        if (!isPart(selector)) {
            if (nativePdf && !tooLarge) {
                return Form.WHOLE_NATIVE;
            }
            if (selector != null && documents != null && documents.structure() == EffectiveDocumentsConfig.Structure.AUTO_EXPAND) {
                return Form.EXPAND;
            }
            return nativePdf ? Form.WHOLE_NATIVE : Form.FLAT_TEXT;
        }
        if (documents != null && documents.unitForm() == EffectiveDocumentsConfig.UnitForm.BLOCKS) {
            return Form.BLOCKS;
        }
        if (nativePdf && !tooLarge) {
            return Form.SLICE_NATIVE;
        }
        return withImages(documents) || withAudio(documents) ? Form.BLOCKS : Form.RANGE_TEXT;
    }

    /** Whether {@code selector} names part of a file rather than all of it. */
    public static boolean isPart(AttachmentSelector selector) {
        return selector != null && !selector.isWholeFile();
    }

    /**
     * Which units of a document an {@link Form#EXPAND} sends, and which it only
     * names.
     *
     * @param included
     *            the units to send, in document order; together a run of pages from
     *            the first page
     * @param remaining
     *            the units after them, in document order, for the note
     */
    public record Expansion(List<DocumentUnit> included, List<DocumentUnit> remaining) {

        public Expansion {
            included = List.copyOf(included);
            remaining = List.copyOf(remaining);
        }
    }

    /**
     * The units of a document to expand, in reading order: the top-level units,
     * each replaced by its parts when it is estimated above {@code maxUnitTokens}
     * (and has parts), so that no unit sent is larger than a unit the split would
     * cut. Units are taken while their estimates — tokens, plus
     * {@code tokensPerImage} per counted figure — add up to at most
     * {@code tokenBudget}; the first is always taken, so a document never expands
     * to nothing. Everything after the first unit that does not fit is
     * {@link Expansion#remaining()}.
     *
     * @param units
     *            the manifest's units (a tree through {@code parentId})
     */
    public static Expansion expansion(List<DocumentUnit> units, long tokenBudget, int tokensPerImage, int maxUnitTokens) {
        return expansion(units, tokenBudget, tokensPerImage, maxUnitTokens, unit -> 0L);
    }

    /**
     * {@link #expansion(List, long, int, int)}, each unit's estimate raised by
     * {@code extraTokens} — the tokens of the embedded audio it carries, for a
     * model that hears it.
     */
    public static Expansion expansion(List<DocumentUnit> units, long tokenBudget, int tokensPerImage, int maxUnitTokens,
                                      ToLongFunction<DocumentUnit> extraTokens) {
        if (units == null || units.isEmpty()) {
            return new Expansion(List.of(), List.of());
        }
        Map<String, List<DocumentUnit>> children = new HashMap<>();
        List<DocumentUnit> top = new ArrayList<>();
        for (DocumentUnit unit : units) {
            if (unit.parentId() == null) {
                top.add(unit);
            } else {
                children.computeIfAbsent(unit.parentId(), id -> new ArrayList<>()).add(unit);
            }
        }
        List<DocumentUnit> flat = new ArrayList<>();
        for (DocumentUnit unit : top) {
            flatten(unit, children, tokensPerImage, extraTokens, maxUnitTokens, flat, 0);
        }
        List<DocumentUnit> included = new ArrayList<>();
        List<DocumentUnit> remaining = new ArrayList<>();
        long used = 0;
        for (DocumentUnit unit : flat) {
            long estimate = estimate(unit, tokensPerImage, extraTokens);
            if (remaining.isEmpty() && (included.isEmpty() || used + estimate <= tokenBudget)) {
                included.add(unit);
                used += estimate;
            } else {
                remaining.add(unit);
            }
        }
        return new Expansion(included, remaining);
    }

    /** Most levels descended; the extractor's trees are far shallower. */
    private static final int MAX_DEPTH = 16;

    private static void flatten(DocumentUnit unit, Map<String, List<DocumentUnit>> children, int tokensPerImage,
                                ToLongFunction<DocumentUnit> extraTokens, int maxUnitTokens, List<DocumentUnit> out, int depth) {
        List<DocumentUnit> parts = unit.id() == null ? List.of() : children.getOrDefault(unit.id(), List.of());
        if (parts.isEmpty() || depth >= MAX_DEPTH || estimate(unit, tokensPerImage, extraTokens) <= maxUnitTokens) {
            out.add(unit);
            return;
        }
        for (DocumentUnit part : parts) {
            flatten(part, children, tokensPerImage, extraTokens, maxUnitTokens, out, depth + 1);
        }
    }

    private static long estimate(DocumentUnit unit, int tokensPerImage, ToLongFunction<DocumentUnit> extraTokens) {
        return Math.max(0, unit.estimatedTokens()) + (long) Math.max(0, unit.imageCount()) * Math.max(0, tokensPerImage)
                + Math.max(0, extraTokens.applyAsLong(unit));
    }

    /** Whether the task takes embedded audio files from documents. */
    static boolean withAudio(EffectiveDocumentsConfig documents) {
        return documents != null && documents.audio() != null && documents.audio().extract();
    }

    /**
     * Whether the task takes images from documents: embedded ones
     * ({@code images.mode}), or renderings of pages, figures or tables
     * ({@code images.pageRender}, {@code tables.image}).
     */
    static boolean withImages(EffectiveDocumentsConfig documents) {
        return documents != null && documents.images() != null && (documents.images().mode() != null || withRenders(documents));
    }

    /** Whether the task asks for pages, figures or tables to be rendered. */
    static boolean withRenders(EffectiveDocumentsConfig documents) {
        if (documents == null) {
            return false;
        }
        boolean pages = documents.images() != null && documents.images().pageRender() != null
                && documents.images().pageRender() != EffectiveDocumentsConfig.PageRender.NEVER;
        boolean tables = documents.tables() != null && documents.tables().image() != null
                && documents.tables().image() != EffectiveDocumentsConfig.TableImage.NEVER;
        return pages || tables;
    }
}
