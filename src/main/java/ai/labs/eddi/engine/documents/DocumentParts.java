/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.Heading;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.OutlinePart;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.WindowPart;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.NoteBlock;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import ai.labs.eddi.utils.LogSanitizer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The derived blobs a background document job leaves of a root, and how they
 * are read back. All are immutable and keyed by their {@code unitId}, so a job
 * that resumes skips what it finds.
 * <ul>
 * <li>Stage 0 ({@code OUTLINE}): one {@link Derivation.Kind#MANIFEST_PART}
 * keyed {@value #OUTLINE_UNIT} — the page count, the file's SHA-256 and its
 * outline ({@link OutlinePart}).</li>
 * <li>Stage 1 ({@code STRUCTURE}), per window of pages: a
 * {@link Derivation.Kind#TEXT_PART} (the window's text, as blocks in reading
 * order) and a {@link Derivation.Kind#MANIFEST_PART} (what the page scan
 * measures there), both keyed {@code w<first>-<last>}. The text is written
 * first, so a window whose manifest part exists has its text too. A window that
 * could not be read is written as well, marked unread and with no text, so it
 * is not tried again on every resume.</li>
 * </ul>
 * From these, {@link #manifest} assembles a manifest under any split, and
 * {@link #text} gives a page range's text — without opening the PDF. Every
 * payload carries its own unit id: the store de-duplicates identical bytes per
 * root, and a de-duplicated blob is not found again under a second key.
 * <p>
 * Readers never trust a part: one that cannot be read or decoded counts as
 * missing. Parts hold document text: they are data, never template source, and
 * never go into a log line.
 *
 * @since 6.8.0
 */
public final class DocumentParts {

    private static final Logger LOGGER = Logger.getLogger(DocumentParts.class);

    /** The {@code unitId} of a job's outline part. */
    public static final String OUTLINE_UNIT = "outline";

    /** The file name of a job's outline part. */
    public static final String OUTLINE_FILE = "outline.json";

    /** The MIME type of every part. */
    public static final String MIME = "application/json";

    /** Version of the stored envelopes. */
    static final int VERSION = 1;

    private static final Pattern WINDOW_FILE = Pattern.compile("^(?:text|scan)-w(\\d{1,6})-(\\d{1,6})\\.json$");

    private static final ObjectMapper JSON = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    record StoredOutline(int version, String unit, OutlinePart outline) {
    }

    record StoredScan(int version, String unit, int firstPage, int lastPage, int[] tokens, List<Heading> headings,
            boolean headingsTruncated, List<Integer> columnPages, boolean unread) {
    }

    record StoredText(int version, String unit, int firstPage, int lastPage, List<StoredBlock> blocks) {
    }

    /**
     * A stored block: a text block or a note ({@code kind} {@code "note"}; a
     * missing kind reads as text).
     */
    record StoredBlock(String kind, int page, float y, int order, String text, boolean heading) {

        private static final String NOTE = "note";

        static StoredBlock of(Block block) {
            return switch (block) {
                case TextBlock text -> new StoredBlock(null, text.page(), text.y(), text.order(), text.text(), text.heading());
                case NoteBlock note -> new StoredBlock(NOTE, note.page(), note.y(), note.order(), note.text(), false);
                default -> throw new IllegalArgumentException("Only text and notes are stored in a text part");
            };
        }

        Block block() {
            return NOTE.equals(kind) ? new NoteBlock(page, y, order, text) : new TextBlock(page, y, order, text, heading);
        }
    }

    private DocumentParts() {
    }

    /** The {@code unitId} of the window of pages {@code first..last}. */
    public static String windowUnit(int first, int last) {
        return "w" + first + "-" + last;
    }

    /** The file name a window's text part is stored under. */
    public static String textFileName(int first, int last) {
        return "text-" + windowUnit(first, last) + ".json";
    }

    /** The file name a window's manifest part is stored under. */
    public static String scanFileName(int first, int last) {
        return "scan-" + windowUnit(first, last) + ".json";
    }

    // ------------------------------------------------------------------ encode

    /** A job's outline part. */
    public static byte[] encodeOutline(OutlinePart outline) {
        return write(new StoredOutline(VERSION, OUTLINE_UNIT, outline));
    }

    /** A window's manifest part: everything but its text. */
    public static byte[] encodeScan(WindowPart window) {
        return write(new StoredScan(VERSION, windowUnit(window.firstPage(), window.lastPage()), window.firstPage(), window.lastPage(),
                window.tokens(), window.headings(), window.headingsTruncated(), window.columnPages(), window.unread()));
    }

    /** A window's text part. */
    public static byte[] encodeText(WindowPart window) {
        return write(new StoredText(VERSION, windowUnit(window.firstPage(), window.lastPage()), window.firstPage(), window.lastPage(),
                window.blocks().stream().filter(block -> block instanceof TextBlock || block instanceof NoteBlock).map(StoredBlock::of).toList()));
    }

    private static byte[] write(Object envelope) {
        try {
            return JSON.writeValueAsBytes(envelope);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A document part could not be written", e);
        }
    }

    // ------------------------------------------------------------------ decode

    /** A stored outline part; empty when it cannot be read. */
    public static Optional<OutlinePart> decodeOutline(byte[] stored) {
        try {
            StoredOutline envelope = JSON.readValue(stored, StoredOutline.class);
            if (envelope == null || envelope.version() != VERSION || !OUTLINE_UNIT.equals(envelope.unit()) || envelope.outline() == null
                    || envelope.outline().pageCount() < 1) {
                return Optional.empty();
            }
            return Optional.of(envelope.outline());
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** A stored window's manifest part, without its text; empty when unreadable. */
    public static Optional<WindowPart> decodeScan(byte[] stored) {
        try {
            StoredScan envelope = JSON.readValue(stored, StoredScan.class);
            if (envelope == null || envelope.version() != VERSION
                    || !windowUnit(envelope.firstPage(), envelope.lastPage()).equals(envelope.unit())) {
                return Optional.empty();
            }
            return Optional.of(new WindowPart(envelope.firstPage(), envelope.lastPage(), envelope.tokens(), envelope.headings(),
                    envelope.headingsTruncated(), envelope.columnPages(), List.of(), envelope.unread()));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** A stored window's text part; empty when unreadable. */
    static Optional<StoredText> decodeText(byte[] stored) {
        try {
            StoredText envelope = JSON.readValue(stored, StoredText.class);
            if (envelope == null || envelope.version() != VERSION
                    || !windowUnit(envelope.firstPage(), envelope.lastPage()).equals(envelope.unit())) {
                return Optional.empty();
            }
            return Optional.of(new StoredText(envelope.version(), envelope.unit(), envelope.firstPage(), envelope.lastPage(),
                    envelope.blocks() == null ? List.of() : envelope.blocks()));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------------ read back

    /**
     * The outline a job stored for a root, read as {@code conversationId}; empty
     * when there is none or it cannot be read.
     */
    public static Optional<OutlinePart> outline(IAttachmentStore store, String rootRef, String conversationId) {
        try {
            Optional<IAttachmentStore.Attachment> part = store.findDerived(rootRef, Derivation.Kind.MANIFEST_PART, OUTLINE_UNIT,
                    conversationId);
            return part.isEmpty() ? Optional.empty() : decodeOutline(store.load(part.get().storageRef(), conversationId));
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("A document's outline part could not be read: %s", LogSanitizer.sanitize(e.getMessage()));
            return Optional.empty();
        }
    }

    /**
     * The manifest of a root under {@code split}, assembled from what a job stored
     * — when the job stored an outline and windows that cover every page. Empty
     * otherwise: the job has not finished its structure, or never ran.
     */
    public static Optional<DocumentManifest> manifest(IAttachmentStore store, String rootRef, String conversationId, SplitConfig split,
                                                      PdfStructureExtractor extractor) {
        Optional<OutlinePart> outline = outline(store, rootRef, conversationId);
        if (outline.isEmpty()) {
            return Optional.empty();
        }
        int pageCount = outline.get().pageCount();
        try {
            List<WindowPart> windows = new ArrayList<>();
            boolean[] covered = new boolean[pageCount];
            int uncovered = pageCount;
            for (IAttachmentStore.Attachment part : store.listDerived(rootRef, Derivation.Kind.MANIFEST_PART, conversationId)) {
                int[] range = range(part.filename(), "scan-");
                if (range == null || range[1] > pageCount) {
                    continue;
                }
                Optional<WindowPart> window = decodeScan(store.load(part.storageRef(), conversationId));
                if (window.isEmpty() || window.get().firstPage() != range[0] || window.get().lastPage() != range[1]) {
                    continue;
                }
                windows.add(window.get());
                for (int page = range[0]; page <= range[1]; page++) {
                    if (!covered[page - 1]) {
                        covered[page - 1] = true;
                        uncovered--;
                    }
                }
            }
            if (uncovered > 0) {
                return Optional.empty();
            }
            return Optional.of(extractor.assemble(rootRef, outline.get(), windows, split));
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("A manifest could not be assembled from a document's parts: %s", LogSanitizer.sanitize(e.getMessage()));
            return Optional.empty();
        }
    }

    /**
     * The stored text of pages {@code first..last} of a root, as blocks in page
     * order — when a job stored text parts that cover every one of those pages.
     * Only the parts that overlap the range are read. Empty otherwise.
     */
    public static Optional<List<Block>> text(IAttachmentStore store, String rootRef, String conversationId, int first, int last) {
        if (first < 1 || last < first) {
            return Optional.empty();
        }
        try {
            List<StoredText> parts = new ArrayList<>();
            for (IAttachmentStore.Attachment part : store.listDerived(rootRef, Derivation.Kind.TEXT_PART, conversationId)) {
                int[] range = range(part.filename(), "text-");
                if (range == null || range[1] < first || range[0] > last) {
                    continue;
                }
                Optional<StoredText> text = decodeText(store.load(part.storageRef(), conversationId));
                if (text.isPresent() && text.get().firstPage() == range[0] && text.get().lastPage() == range[1]) {
                    parts.add(text.get());
                }
            }
            parts.sort(Comparator.comparingInt(StoredText::firstPage).thenComparingInt(StoredText::lastPage));
            List<Block> blocks = new ArrayList<>();
            int next = first;
            for (StoredText part : parts) {
                if (part.firstPage() > next) {
                    break;
                }
                if (part.lastPage() < next) {
                    continue;
                }
                int from = next;
                int to = Math.min(last, part.lastPage());
                for (StoredBlock stored : part.blocks()) {
                    if (stored.page() >= from && stored.page() <= to) {
                        blocks.add(stored.block());
                    }
                }
                next = to + 1;
                if (next > last) {
                    break;
                }
            }
            return next > last ? Optional.of(List.copyOf(blocks)) : Optional.empty();
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("A document's text parts could not be read: %s", LogSanitizer.sanitize(e.getMessage()));
            return Optional.empty();
        }
    }

    /**
     * The page ranges, within {@code first..last}, of windows a job recorded as
     * unread: windows that could not be read, whose text part is stored empty.
     * Empty (unknown) when the parts cannot be read, or when a text part in the
     * range has no scan part yet: the worker writes the text before the scan that
     * records the window's outcome, so such a window is unfinished, not complete.
     */
    public static Optional<List<int[]>> unreadWindows(IAttachmentStore store, String rootRef, String conversationId, int first, int last) {
        List<int[]> unread = new ArrayList<>();
        try {
            Set<String> scanned = new HashSet<>();
            for (IAttachmentStore.Attachment part : store.listDerived(rootRef, Derivation.Kind.MANIFEST_PART, conversationId)) {
                int[] range = range(part.filename(), "scan-");
                if (range == null || range[1] < first || range[0] > last) {
                    continue;
                }
                Optional<WindowPart> window = decodeScan(store.load(part.storageRef(), conversationId));
                if (window.isEmpty() || window.get().firstPage() != range[0] || window.get().lastPage() != range[1]) {
                    continue;
                }
                scanned.add(range[0] + "-" + range[1]);
                if (window.get().unread()) {
                    unread.add(new int[]{Math.max(first, range[0]), Math.min(last, range[1])});
                }
            }
            for (IAttachmentStore.Attachment part : store.listDerived(rootRef, Derivation.Kind.TEXT_PART, conversationId)) {
                int[] range = range(part.filename(), "text-");
                if (range != null && range[1] >= first && range[0] <= last && !scanned.contains(range[0] + "-" + range[1])) {
                    return Optional.empty();
                }
            }
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("A document's scan parts could not be read: %s", LogSanitizer.sanitize(e.getMessage()));
            return Optional.empty();
        }
        unread.sort(Comparator.comparingInt(range -> range[0]));
        return Optional.of(unread);
    }

    /** The page range a part's file name names, or null. */
    static int[] range(String filename, String prefix) {
        if (filename == null || !filename.startsWith(prefix)) {
            return null;
        }
        Matcher matcher = WINDOW_FILE.matcher(filename);
        if (!matcher.matches()) {
            return null;
        }
        int first = Integer.parseInt(matcher.group(1));
        int last = Integer.parseInt(matcher.group(2));
        return first >= 1 && last >= first ? new int[]{first, last} : null;
    }
}
