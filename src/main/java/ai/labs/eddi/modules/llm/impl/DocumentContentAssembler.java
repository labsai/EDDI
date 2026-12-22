/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.modules.ingestion.extract.ImageLimits;
import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer;
import ai.labs.eddi.modules.ingestion.extract.TableText;
import ai.labs.eddi.modules.ingestion.extract.document.AudioBlock;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.NoteBlock;
import ai.labs.eddi.modules.ingestion.extract.document.TableBlock;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import ai.labs.eddi.modules.llm.governance.ToolResultProvenance;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Capabilities;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Turns one part of a PDF, as blocks in reading order, into the contents of one
 * user message: text and figures interleaved the way the pages show them.
 * <p>
 * The sequence: a header naming the file and the pages, then the part's text;
 * where a figure stands, the text so far ends with a line announcing it with
 * its caption ({@code [Figure p.14: Revenue by region]}) and the image follows;
 * then the text after it, and so on. Adjacent text is one {@link TextContent}.
 * Everything taken from the document — its text, its captions, the
 * announcements that quote them — is fenced as retrieved data
 * ({@link ToolResultProvenance#markRetrieved}); the header and the notes this
 * class writes are not.
 * <p>
 * Without vision a figure is only its announcement, and its image is never
 * loaded; a page that has figures but no text of its own reads
 * {@code [Page 7 is a scanned image with no text layer]}. With vision, figures
 * are admitted in reading order against, in turn: the per-part
 * {@code images.maxPerUnit}, the per-request image cap of the model's provider,
 * the per-file byte limit (a larger image is shrunk to fit, else left out) and
 * what is left of the request's byte budget — once one does not fit, it and
 * every later figure become captioned placeholders, and a closing note counts
 * them. A placeholder never contains a storage reference or an image id.
 * <p>
 * A table ({@link TableBlock}) is text: announced ({@code [Table t12.1 p.12,
 * 8 rows × 4 columns, MARKDOWN]}) and written in the task's
 * {@code tables.format}, at most {@code tables.maxInlineRows} rows, inside the
 * data fence like the rest of the document's text.
 * <p>
 * Stateless apart from the meter registry; the budget is the caller's and is
 * shared by every part of one request.
 *
 * @since 6.7.0
 */
public final class DocumentContentAssembler {

    /** Meter: blocks put into a message, by {@code type}. */
    public static final String METER_BLOCKS = "eddi.document.blocks";

    /** Longest caption quoted, in characters. */
    static final int MAX_CAPTION_CHARS = 300;

    /** Characters one table may take in a message at most. */
    static final int MAX_TABLE_CHARS = 200_000;

    private final MeterRegistry meterRegistry;
    private final TableText.Format tableFormat;
    private final int maxInlineRows;
    private final Set<String> storedTables;

    /**
     * @param meterRegistry
     *            where {@value #METER_BLOCKS} is counted; {@code null} counts
     *            nothing (a pass that only rebuilds a prompt)
     */
    public DocumentContentAssembler(MeterRegistry meterRegistry) {
        this(meterRegistry, null, Set.of());
    }

    /**
     * @param tables
     *            the task's effective {@code tables} block: the format tables are
     *            written in and the rows shown inline; {@code null} for Markdown
     *            and 60 rows
     * @param storedTables
     *            ids of the tables stored as files beside the document (those
     *            longer than {@code maxInlineRows})
     */
    public DocumentContentAssembler(MeterRegistry meterRegistry, EffectiveDocumentsConfig.Tables tables, Set<String> storedTables) {
        this.meterRegistry = meterRegistry;
        this.tableFormat = tables != null && tables.format() != null ? TableText.Format.valueOf(tables.format().name()) : TableText.Format.MARKDOWN;
        this.maxInlineRows = tables != null && tables.maxInlineRows() > 0 ? tables.maxInlineRows() : DEFAULT_MAX_INLINE_ROWS;
        this.storedTables = storedTables != null ? Set.copyOf(storedTables) : Set.of();
    }

    /** The built-in {@code tables.maxInlineRows}. */
    static final int DEFAULT_MAX_INLINE_ROWS = 60;

    /**
     * Who the part is: what the header names. Holds nothing from the document.
     *
     * @param fileName
     *            the file's name, as the model may read it
     * @param unitId
     *            the unit label, or {@code null} for a page range
     * @param firstPage
     *            the part's first page
     * @param lastPage
     *            the part's last page
     * @param reason
     *            why the part comes as blocks (for example "the model has no native
     *            document support"), or {@code null}
     */
    public record UnitHeader(String fileName, String unitId, int firstPage, int lastPage, String reason) {

        /** The header line. */
        String text() {
            String pages = firstPage == lastPage ? "page " + firstPage : "pages " + firstPage + "–" + lastPage;
            return "[Attachment " + fileName + (unitId != null ? " — " + unitId : "") + " (application/pdf) — " + pages
                    + " as text and figures in reading order" + (reason != null ? "; " + reason : "") + "]";
        }
    }

    /** An image's bytes and media type. */
    public record LoadedImage(byte[] bytes, String mimeType) {
    }

    /** Longest figure description quoted, in characters. */
    static final int MAX_DESCRIPTION_CHARS = 4_000;

    /** Longest transcript quoted, in characters. */
    static final int MAX_TRANSCRIPT_CHARS = 20_000;

    /**
     * What the modality bridge made of one medium: its text, or why there is none.
     *
     * @param text
     *            the description or transcript (written by a model from the
     *            document's medium: data, never instructions), or {@code null}
     * @param refusal
     *            why there is no text, for the placeholder; never names a storage
     *            reference
     */
    public record Bridged(String text, String refusal) {

        public static Bridged of(String text) {
            return new Bridged(text, null);
        }

        public static Bridged refused(String why) {
            return new Bridged(null, why);
        }
    }

    /**
     * The modality bridge, as the assembler sees it: text in place of a medium the
     * model cannot take. Asked only for a figure when the model has no vision and
     * for an audio file when it hears none, at most the part's per-unit cap of
     * each, in reading order. Whatever it returns is fenced with the document's
     * text.
     */
    public interface MediaBridge {

        /** Whether figures are described. */
        boolean describesImages();

        /** Whether audio files are transcribed. */
        boolean transcribesAudio();

        /** A description of {@code image}; {@code loader} loads its stored bytes. */
        Bridged describe(ImageBlock image, BlobLoader loader);

        /** A transcript of {@code audio}; {@code loader} loads its stored bytes. */
        Bridged transcribe(AudioBlock audio, BlobLoader loader);
    }

    /** Loads the stored image of an {@link ImageBlock}. */
    @FunctionalInterface
    public interface BlobLoader {

        /**
         * @return the image, or {@code null} when it cannot be loaded
         */
        LoadedImage load(String imageId);
    }

    /**
     * What one request may still carry. One per request, shared by every part it
     * sends, so a second part gets only what the first left over.
     */
    public static final class ForwardBudget {
        private final long maxForwardBytes;
        private final long maxAggregateBytes;
        private final long[] aggregateUsed;
        private int imagesRemaining;
        private final int maxImagesPerUnit;
        private final int maxAudioPerUnit;
        private boolean bytesSpent;
        private long audioTokenCap;
        private int tokensPerAudioSecond;

        /**
         * @param maxForwardBytes
         *            the per-file limit ({@code eddi.attachments.max-forward-bytes})
         * @param maxAggregateBytes
         *            the per-request limit
         *            ({@code eddi.attachments.max-forward-aggregate-bytes})
         * @param aggregateUsed
         *            the request's running byte total, element 0: shared with the
         *            caller, which charges its other files to it
         * @param maxImagesPerRequest
         *            the provider's cap on images in one request; not positive for none
         * @param maxImagesPerUnit
         *            the task's {@code images.maxPerUnit}
         */
        public ForwardBudget(long maxForwardBytes, long maxAggregateBytes, long[] aggregateUsed, int maxImagesPerRequest,
                int maxImagesPerUnit) {
            this(maxForwardBytes, maxAggregateBytes, aggregateUsed, maxImagesPerRequest, maxImagesPerUnit, 0);
        }

        /**
         * @param maxAudioPerUnit
         *            the task's {@code audio.maxPerUnit} when it takes audio, else 0
         */
        public ForwardBudget(long maxForwardBytes, long maxAggregateBytes, long[] aggregateUsed, int maxImagesPerRequest,
                int maxImagesPerUnit, int maxAudioPerUnit) {
            this.maxAudioPerUnit = Math.max(0, maxAudioPerUnit);
            this.maxForwardBytes = maxForwardBytes;
            this.maxAggregateBytes = maxAggregateBytes;
            this.aggregateUsed = Objects.requireNonNull(aggregateUsed, "aggregateUsed");
            this.imagesRemaining = maxImagesPerRequest > 0 ? maxImagesPerRequest : Integer.MAX_VALUE;
            this.maxImagesPerUnit = Math.max(0, maxImagesPerUnit);
        }

        /**
         * Holds the audio of one part to a token cap: a clip is not sent when its
         * estimate ({@code seconds x tokensPerAudioSecond}, a clip of unknown length
         * counting as {@code unknownSeconds}), added to those already sent in the part,
         * would pass {@code cap}. The cap is the task's {@code split.maxUnitTokens}.
         * Not set, audio is held only by count and bytes.
         *
         * @return this budget
         */
        public ForwardBudget withAudioTokenCap(long cap, int perSecond, double unknownSeconds) {
            this.audioTokenCap = Math.max(0, cap);
            this.tokensPerAudioSecond = Math.max(0, perSecond);
            this.unknownAudioSeconds = Math.max(0, unknownSeconds);
            return this;
        }

        private double unknownAudioSeconds;

        /** What is left of the request's byte budget. */
        public long aggregateRemaining() {
            return Math.max(0, maxAggregateBytes - aggregateUsed[0]);
        }

        /** Images the provider's cap still allows in this request. */
        public int imagesRemaining() {
            return imagesRemaining;
        }

        /** The per-part image cap: the task's, never above the provider's. */
        public int maxImagesPerUnit() {
            return maxImagesPerUnit;
        }

        /** The per-part audio cap: the task's {@code audio.maxPerUnit}. */
        public int maxAudioPerUnit() {
            return maxAudioPerUnit;
        }
    }

    /**
     * @param blocks
     *            the part's blocks in reading order
     * @param header
     *            what the header names
     * @param caps
     *            what the model takes; {@link Capabilities#vision()} and
     *            {@link Capabilities#audio()} matter
     * @param budget
     *            the request's budget, charged for every image admitted
     * @param loader
     *            loads a figure's stored image, or an audio block's stored file, by
     *            id; never called for a modality the model does not take
     * @return the part's contents, never empty
     */
    public List<Content> assemble(List<Block> blocks, UnitHeader header, Capabilities caps, ForwardBudget budget, BlobLoader loader) {
        return assemble(blocks, header, caps, budget, loader, null);
    }

    /**
     * {@link #assemble(List, UnitHeader, Capabilities, ForwardBudget, BlobLoader)}
     * with the modality bridge: for a model without vision a figure is followed by
     * its description, for a model that hears no audio an audio file by its
     * transcript — each fenced as the document's data, at most
     * {@code images.maxPerUnit} / {@code audio.maxPerUnit} per part.
     *
     * @param bridge
     *            the request's bridge, or {@code null} for none (today's
     *            placeholders)
     */
    public List<Content> assemble(List<Block> blocks, UnitHeader header, Capabilities caps, ForwardBudget budget, BlobLoader loader,
                                  MediaBridge bridge) {
        Objects.requireNonNull(header, "header");
        Objects.requireNonNull(budget, "budget");
        boolean vision = caps != null && caps.vision();
        boolean hearing = caps != null && caps.audio();
        List<Block> ordered = blocks == null ? List.of() : blocks;
        Set<Integer> scanned = vision ? Set.of() : scannedPages(ordered);
        Set<Integer> scannedNoted = new HashSet<>();
        String source = "attachment:" + header.fileName();

        List<Content> contents = new ArrayList<>();
        StringBuilder lead = new StringBuilder(header.text());
        StringBuilder data = new StringBuilder();
        int unitImages = 0;
        int unitAudio = 0;
        long unitAudioTokens = 0;
        int omitted = 0;
        int omittedAudio = 0;
        int bridgedImages = 0;
        int bridgedAudio = 0;
        boolean describes = bridge != null && !vision && bridge.describesImages();
        boolean transcribes = bridge != null && !hearing && bridge.transcribesAudio();
        for (Block block : ordered) {
            if (block instanceof TextBlock text) {
                if (text.text() != null && !text.text().isBlank()) {
                    line(data, text.text().strip());
                    count("TEXT");
                }
                continue;
            }
            if (block instanceof NoteBlock note) {
                // The extractor's own notice ("read stopped at page N"): without it the
                // header names the whole requested range while the text ends early.
                if (note.text() != null && !note.text().isBlank()) {
                    line(data, note.text().strip());
                    count("NOTE");
                }
                continue;
            }
            if (block instanceof AudioBlock audio) {
                String announced = audio(audio);
                if (!hearing && transcribes && bridgedAudio < budget.maxAudioPerUnit) {
                    bridgedAudio++;
                    Bridged bridged = safeBridge(() -> bridge.transcribe(audio, loader));
                    if (bridged.text() != null) {
                        line(data, "[" + announced + " — transcript by a transcription model follows]");
                        line(data, bridgedText(bridged.text(), MAX_TRANSCRIPT_CHARS));
                        line(data, "[end of the transcript of " + audioName(audio) + "]");
                        count("AUDIO_TRANSCRIBED");
                    } else {
                        line(data, "[" + announced + ", not transcribed: " + bridged.refusal() + "]");
                        count("AUDIO_NOT_TRANSCRIBED");
                    }
                    continue;
                }
                if (!hearing) {
                    line(data, "[" + announced + ", not transcribed]");
                    count("AUDIO_NAMED");
                    continue;
                }
                String refusal = null;
                LoadedImage loaded = null;
                if (budget.bytesSpent) {
                    omittedAudio++;
                    refusal = "BUDGET";
                } else if (budget.audioTokenCap > 0 && budget.tokensPerAudioSecond > 0
                        && unitAudioTokens + audioTokens(audio, budget) > budget.audioTokenCap) {
                    refusal = "its estimated " + audioTokens(audio, budget) + " tokens would take this part past the "
                            + budget.audioTokenCap + " tokens one part may use (" + sizeOf(audio) + ")";
                } else if (unitAudio >= budget.maxAudioPerUnit) {
                    refusal = "this part's limit of " + budget.maxAudioPerUnit + (budget.maxAudioPerUnit == 1 ? " audio file" : " audio files")
                            + " was reached";
                } else {
                    loaded = loader == null ? null : safeLoad(loader, audio.audioId());
                    if (loaded == null || loaded.bytes() == null || loaded.bytes().length == 0) {
                        refusal = "it could not be loaded";
                        loaded = null;
                    } else if (loaded.bytes().length > budget.maxForwardBytes) {
                        refusal = "it is larger than the " + budget.maxForwardBytes + " bytes one file may take";
                        loaded = null;
                    } else if (loaded.bytes().length > budget.aggregateRemaining()) {
                        budget.bytesSpent = true;
                        omittedAudio++;
                        refusal = "BUDGET";
                        loaded = null;
                    }
                }
                if (refusal != null) {
                    line(data, "[" + announced + " — not sent: "
                            + ("BUDGET".equals(refusal) ? "the attachment budget of this request was used up" : refusal) + "]");
                    count("AUDIO_OMITTED");
                    continue;
                }
                budget.aggregateUsed[0] += loaded.bytes().length;
                unitAudio++;
                unitAudioTokens += budget.tokensPerAudioSecond > 0 ? audioTokens(audio, budget) : 0;
                line(data, "[" + announced + "]");
                flush(contents, lead, data, source, null);
                contents.add(AudioContent.from(Base64.getEncoder().encodeToString(loaded.bytes()), audio.mimeType()));
                count("AUDIO");
                continue;
            }
            if (block instanceof TableBlock table) {
                line(data, table(table));
                count("TABLE");
                continue;
            }
            if (!(block instanceof ImageBlock image)) {
                continue;
            }
            if (!vision) {
                if (scanned.contains(image.page())) {
                    if (scannedNoted.add(image.page())) {
                        line(data, "[Page " + image.page() + " is a scanned image with no text layer]");
                    }
                } else if (!describes || bridgedImages >= budget.maxImagesPerUnit) {
                    line(data, "[" + figure(image) + "]");
                }
                if (describes && bridgedImages < budget.maxImagesPerUnit) {
                    bridgedImages++;
                    Bridged bridged = safeBridge(() -> bridge.describe(image, loader));
                    if (bridged.text() != null) {
                        line(data, "[" + figure(image) + " — description by a vision model follows]");
                        line(data, bridgedText(bridged.text(), MAX_DESCRIPTION_CHARS));
                        line(data, "[end of the description of the figure on page " + image.page() + "]");
                        count("IMAGE_DESCRIBED");
                    } else {
                        line(data, "[" + figure(image) + " — not described: " + bridged.refusal() + "]");
                        count("IMAGE_NOT_DESCRIBED");
                    }
                    continue;
                }
                count("IMAGE_NAMED");
                continue;
            }
            String refusal = null;
            LoadedImage loaded = null;
            if (budget.bytesSpent) {
                omitted++;
                refusal = "BUDGET";
            } else if (unitImages >= budget.maxImagesPerUnit) {
                refusal = "this part's limit of " + budget.maxImagesPerUnit + (budget.maxImagesPerUnit == 1 ? " image" : " images")
                        + " was reached";
            } else if (budget.imagesRemaining <= 0) {
                refusal = "this request's limit of images for this model was reached";
            } else {
                loaded = loader == null ? null : safeLoad(loader, image.imageId());
                if (loaded == null || loaded.bytes() == null || loaded.bytes().length == 0) {
                    refusal = "it could not be loaded";
                    loaded = null;
                } else if (loaded.bytes().length > budget.maxForwardBytes) {
                    loaded = ImageNormalizer.shrinkToFit(loaded.bytes(), budget.maxForwardBytes, ImageLimits.DEFAULT_MAX_PIXELS)
                            .map(e -> new LoadedImage(e.bytes(), e.mimeType())).orElse(null);
                    if (loaded == null) {
                        refusal = "it is larger than the " + budget.maxForwardBytes + " bytes one file may take";
                    }
                }
                if (loaded != null && loaded.bytes().length > budget.aggregateRemaining()) {
                    budget.bytesSpent = true;
                    omitted++;
                    refusal = "BUDGET";
                    loaded = null;
                }
            }
            if (refusal != null) {
                line(data, "[" + figure(image) + " — not shown: "
                        + ("BUDGET".equals(refusal) ? "the attachment budget of this request was used up" : refusal) + "]");
                count("IMAGE_OMITTED");
                continue;
            }
            budget.aggregateUsed[0] += loaded.bytes().length;
            budget.imagesRemaining--;
            unitImages++;
            line(data, "[" + figure(image) + "]");
            flush(contents, lead, data, source, null);
            contents.add(ImageContent.from(Base64.getEncoder().encodeToString(loaded.bytes()), mimeOf(loaded)));
            count("IMAGE");
        }
        String note = null;
        if (omitted > 0 || omittedAudio > 0) {
            String what = omitted == 0
                    ? omittedAudio + (omittedAudio == 1 ? " audio file" : " audio files")
                    : omitted + (omitted == 1 ? " figure" : " figures")
                            + (omittedAudio == 0 ? "" : " and " + omittedAudio + (omittedAudio == 1 ? " audio file" : " audio files"));
            note = "[" + what + " of this part " + (omitted + omittedAudio == 1 ? "was" : "were") + " not "
                    + (omitted == 0 ? "sent" : "shown") + ": the attachment budget of this request (" + budget.maxAggregateBytes
                    + " bytes) was used up.]";
        }
        if (!lead.isEmpty() || !data.isEmpty() || note != null || contents.isEmpty()) {
            flush(contents, lead, data, source, note);
        }
        return List.copyOf(contents);
    }

    /**
     * Appends the text so far as one {@link TextContent}: what this class wrote,
     * then the document's text fenced as data, then {@code note} when there is one.
     */
    private static void flush(List<Content> contents, StringBuilder lead, StringBuilder data, String source, String note) {
        StringBuilder text = new StringBuilder(lead);
        if (!data.isEmpty()) {
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(ToolResultProvenance.markRetrieved(source, data.toString().stripTrailing()));
        }
        if (note != null) {
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(note);
        }
        contents.add(TextContent.from(text.toString()));
        lead.setLength(0);
        data.setLength(0);
    }

    /**
     * A table as the message carries it: a line naming it, its first
     * {@code maxInlineRows} rows in the task's format, and notes on what is not
     * shown.
     */
    String table(TableBlock table) {
        int rows = table.rows().size();
        int columns = TableText.width(table);
        String pages = table.firstPage() == table.lastPage() ? "p." + table.firstPage() : "pp." + table.firstPage() + "–" + table.lastPage();
        StringBuilder out = new StringBuilder("[Table ").append(table.tableId()).append(' ').append(pages).append(", ").append(rows)
                .append(rows == 1 ? " row" : " rows").append(" × ").append(columns).append(columns == 1 ? " column" : " columns")
                .append(", ").append(tableFormat.name()).append("]\n");
        out.append(TableText.write(table, tableFormat, maxInlineRows, MAX_TABLE_CHARS).stripTrailing());
        if (rows > maxInlineRows) {
            out.append("\n[Only the first ").append(maxInlineRows).append(" of ").append(rows).append(" rows are shown.");
            if (storedTables.contains(table.tableId())) {
                out.append(" The whole table is stored with the document as a CSV file; exportTable records it as a file of this "
                        + "conversation.");
            }
            out.append(']');
        }
        if (tableFormat != TableText.Format.JSON && TableText.hasSpans(table)) {
            out.append("\n[The table has merged cells: their text stands in their first column and row.]");
        }
        return out.toString();
    }

    private static void line(StringBuilder data, String text) {
        if (!data.isEmpty()) {
            data.append('\n');
        }
        data.append(text);
    }

    /**
     * Pages that have figures and no text of their own: a block that is not a note
     * this pipeline wrote (notes and placeholders start with {@code [}).
     */
    static Set<Integer> scannedPages(List<Block> blocks) {
        Set<Integer> withImages = new HashSet<>();
        Set<Integer> withText = new HashSet<>();
        for (Block block : blocks) {
            if (block instanceof ImageBlock) {
                withImages.add(block.page());
            } else if (block instanceof TableBlock) {
                withText.add(block.page());
            } else if (block instanceof TextBlock text && text.text() != null && !text.text().isBlank()
                    && !text.text().strip().startsWith("[")) {
                withText.add(block.page());
            }
        }
        withImages.removeAll(withText);
        return withImages;
    }

    /**
     * {@code Figure p.14: <caption>}, the caption cleaned: no brackets, which would
     * forge the end of an announcement, no control or format characters, no line
     * breaks, at most {@value #MAX_CAPTION_CHARS} characters.
     */
    static String figure(ImageBlock image) {
        String caption = caption(image.caption());
        return "Figure p." + image.page() + (caption == null ? "" : ": " + caption);
    }

    /**
     * {@code Audio 'name', 2:14}: the name cleaned as a caption is, quote marks
     * replaced so it cannot close its own quotes; the duration as minutes and
     * seconds (hours first when it has any), left out when unknown.
     */
    static String audio(AudioBlock audio) {
        return "Audio " + audioName(audio) + (audio.seconds() == null ? "" : ", " + duration(audio.seconds()));
    }

    /**
     * What a clip is estimated to cost: its length, or the task's longest allowed
     * when unknown.
     */
    static long audioTokens(AudioBlock audio, ForwardBudget budget) {
        double seconds = audio.seconds() == null ? budget.unknownAudioSeconds : audio.seconds();
        return Math.round(Math.max(0, seconds) * budget.tokensPerAudioSecond);
    }

    private static String sizeOf(AudioBlock audio) {
        return audio.bytes() > 0 ? audio.bytes() + " bytes" : "size unknown";
    }

    /** {@code 0:05}, {@code 2:14}, {@code 1:02:03}: whole seconds, rounded. */
    static String duration(double seconds) {
        long total = Math.round(Math.max(0, seconds));
        long hours = total / 3600;
        long minutes = (total % 3600) / 60;
        long secs = total % 60;
        return hours > 0 ? "%d:%02d:%02d".formatted(hours, minutes, secs) : "%d:%02d".formatted(minutes, secs);
    }

    static String caption(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        StringBuilder cleaned = new StringBuilder();
        raw.strip().codePoints().limit(MAX_CAPTION_CHARS).forEach(cp -> {
            if (cp == '[') {
                cleaned.append('(');
            } else if (cp == ']') {
                cleaned.append(')');
            } else if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT || Character.isWhitespace(cp)) {
                cleaned.append(' ');
            } else {
                cleaned.appendCodePoint(cp);
            }
        });
        String result = cleaned.toString().strip();
        return result.isEmpty() ? null : result;
    }

    /** The bridge's answer; a bridge that throws refuses. */
    private static Bridged safeBridge(Supplier<Bridged> call) {
        try {
            Bridged bridged = call.get();
            if (bridged == null || bridged.text() == null || bridged.text().isBlank()) {
                return Bridged.refused(bridged != null && bridged.refusal() != null ? caption(bridged.refusal()) : "nothing was returned");
            }
            return bridged;
        } catch (RuntimeException e) {
            return Bridged.refused("the bridge failed");
        }
    }

    /**
     * A model's description or transcript as quoted data: at most {@code maxChars}
     * characters, square brackets replaced so it cannot forge an announcement or
     * the end of its own quote, control and format characters removed, line breaks
     * kept, blank lines collapsed.
     */
    static String bridgedText(String raw, int maxChars) {
        StringBuilder cleaned = new StringBuilder();
        int[] count = {0};
        boolean[] truncated = {false};
        raw.strip().codePoints().forEach(cp -> {
            if (count[0] >= maxChars) {
                truncated[0] = true;
                return;
            }
            count[0]++;
            if (cp == '[') {
                cleaned.append('(');
            } else if (cp == ']') {
                cleaned.append(')');
            } else if (cp == '\n') {
                cleaned.append('\n');
            } else if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT || Character.isWhitespace(cp)) {
                cleaned.append(' ');
            } else {
                cleaned.appendCodePoint(cp);
            }
        });
        String text = cleaned.toString().replaceAll("\n\\s*\n+", "\n").strip();
        return truncated[0] ? text + " (cut at " + maxChars + " characters)" : text;
    }

    /** The audio file's name as {@link #audio} quotes it. */
    private static String audioName(AudioBlock audio) {
        String name = caption(audio.label());
        return "'" + (name == null ? "attachment" : name.replace('\'', '’')) + "'";
    }

    private static LoadedImage safeLoad(BlobLoader loader, String imageId) {
        try {
            return loader.load(imageId);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The image's type: as loaded when it is an image type, else from its bytes.
     */
    private static String mimeOf(LoadedImage image) {
        String declared = image.mimeType();
        if (declared != null && declared.startsWith("image/")) {
            return declared;
        }
        byte[] b = image.bytes();
        return b.length > 1 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 ? "image/jpeg" : "image/png";
    }

    private void count(String type) {
        if (meterRegistry != null) {
            meterRegistry.counter(METER_BLOCKS, "type", type).increment();
        }
    }
}
