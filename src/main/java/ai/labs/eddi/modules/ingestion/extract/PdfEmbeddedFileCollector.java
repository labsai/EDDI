/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.engine.attachments.MimeValidator;
import ai.labs.eddi.modules.ingestion.extract.document.AudioBlock;
import ai.labs.eddi.modules.ingestion.extract.document.AudioSink;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.EmbeddedFileInfo;
import ai.labs.eddi.modules.ingestion.extract.document.ExtractedAudio;
import ai.labs.eddi.modules.ingestion.extract.document.ImageSink;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObjectKey;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Finds the files a PDF embeds and takes the audio among them, within hard
 * bounds. Pure: no store, no CDI; the caller's sink keeps what is taken.
 *
 * <h2>Where files are found</h2>
 * <p>
 * {@code FileAttachment} annotations on the pages read, in page order and then
 * annotation order, each anchored at its annotation's top; then, when asked,
 * the document's {@code EmbeddedFiles} name tree, whose files have no page. A
 * stream an annotation attaches is not listed again from the name tree. Both
 * are walked at COS level: the name tree iteratively, each node once, every
 * entry examined counted against {@value #MAX_NAME_TREE_ENTRIES}; a page's
 * annotations up to {@value #MAX_ANNOTATIONS_PER_PAGE}; the deadline checked as
 * they go. At most the caller's {@code maxFiles} are listed per read.
 *
 * <h2>What a file is</h2>
 * <p>
 * Its type comes from its own first {@value #HEAD_BYTES} bytes through
 * {@link MimeValidator}, never from its name or declared subtype — an
 * executable named {@code song.mp3} is not audio. Only files that are
 * {@code audio/*} by signature are ever read beyond those first bytes.
 * Executables, archives, nested PDFs, web pages and everything else are listed
 * and never decoded, stored, expanded or opened.
 *
 * <h2>Reading a stream</h2>
 * <p>
 * PDFBox decodes a whole stream into memory before it returns the first byte,
 * so a stream is read here instead: an unfiltered one from its raw bytes, a
 * {@code FlateDecode} one through an {@link Inflater} — either way at most the
 * bytes asked for are produced, every byte produced is charged to the decode
 * budget armed on this thread ({@link PdfDecodeBudget#charge}), and the read
 * never asks for more than that budget has left, so a Flate bomb ends as a file
 * that is too large, not as a document that cannot be read. A stream with any
 * other filter, or with a predictor, is not read at all (its type is then
 * unknown).
 */
final class PdfEmbeddedFileCollector {

    /** Bytes read to recognise a file's type and, for audio, its duration. */
    static final int HEAD_BYTES = 64 * 1024;

    /** Annotations of one page examined at most. */
    static final int MAX_ANNOTATIONS_PER_PAGE = 2_000;

    /** Name-tree nodes, kids and name pairs examined at most. */
    static final int MAX_NAME_TREE_ENTRIES = 10_000;

    /** Longest file name kept, in code points. */
    static final int MAX_NAME_CHARS = 200;

    /** The name a file gets when the document gives none. */
    static final String UNNAMED = "attachment";

    private static final COSName FILE_ATTACHMENT = COSName.getPDFName("FileAttachment");

    /** How many objects a walk visits between deadline checks. */
    private static final int OBJECTS_PER_DEADLINE_CHECK = 64;

    private PdfEmbeddedFileCollector() {
    }

    /**
     * One embedded file, found while its document is open. The stream belongs to
     * that document and must not outlive it.
     *
     * @param id
     *            {@code a-<page>-<n>} for the n-th file page {@code page}'s
     *            annotations attach, {@code a-n<n>} for the n-th file of the name
     *            tree
     * @param page
     *            the 1-based page, or null for the name tree
     * @param y
     *            the annotation's top, from the top of its page; 0 for the name
     *            tree
     */
    record Found(String id, String name, Integer page, float y, COSStream stream, long declaredBytes) {
    }

    /** What a walk found, and whether a cap stopped it. */
    record Listing(List<Found> files, boolean truncated) {
    }

    /**
     * The files attached on pages {@code from..to}, then — with {@code nameTree} —
     * the name tree's files that no annotation on pages {@code 1..dedupePages}
     * attaches. At most {@code maxFiles} in total.
     */
    static Listing collect(PDDocument document, int from, int to, boolean nameTree, int dedupePages, int maxFiles,
                           Instant deadline) {
        List<Found> found = new ArrayList<>();
        boolean truncated = false;
        int max = Math.max(0, maxFiles);
        Set<Key> annotated = new HashSet<>();
        int pageCount = document.getNumberOfPages();
        for (int page = Math.max(1, from); page <= Math.min(to, pageCount); page++) {
            requireBefore(deadline);
            PDPage pdPage = document.getPage(page - 1);
            int n = 0;
            for (Attached attached : attachments(pdPage)) {
                n++;
                COSStream stream = embeddedStream(attached.spec);
                if (stream == null) {
                    continue;
                }
                // Only a real embedded stream counts toward the cap: an annotation that
                // names an external file is not an omitted file.
                if (found.size() >= max) {
                    truncated = true;
                    break;
                }
                annotated.add(Key.of(stream));
                found.add(new Found("a-" + page + "-" + n, name(attached.spec, null), page,
                        top(pdPage, attached.annotation), stream, declaredBytes(stream)));
            }
            if (truncated) {
                return new Listing(found, true);
            }
        }
        if (!nameTree) {
            return new Listing(found, false);
        }
        // A stream attached by an annotation outside the pages read is still not a
        // name-tree file: it is anchored on its own page.
        for (int page = 1; page <= Math.min(dedupePages, pageCount); page++) {
            if (page >= from && page <= to) {
                continue;
            }
            if (page % OBJECTS_PER_DEADLINE_CHECK == 0) {
                requireBefore(deadline);
            }
            for (Attached attached : attachments(document.getPage(page - 1))) {
                COSStream stream = embeddedStream(attached.spec);
                if (stream != null) {
                    annotated.add(Key.of(stream));
                }
            }
        }
        var tree = new NameTreeWalk(deadline);
        // A stream the name tree lists under two names is one file, by stream identity
        // (not by name: distinct streams may share one).
        Set<Key> listed = new HashSet<>();
        int n = 0;
        for (NameTreeWalk.Pair pair : tree.pairs(document)) {
            COSStream stream = embeddedStream(pair.spec());
            if (stream == null || annotated.contains(Key.of(stream)) || !listed.add(Key.of(stream))) {
                continue;
            }
            if (found.size() >= max) {
                truncated = true;
                break;
            }
            n++;
            found.add(new Found("a-n" + n, name(pair.spec(), pair.key()), null, 0f, stream, declaredBytes(stream)));
        }
        return new Listing(found, truncated || tree.truncated);
    }

    /**
     * The manifest's view of what was found: each file's type from its first bytes
     * and, for audio whose headers allow it, its duration.
     */
    static List<EmbeddedFileInfo> describe(List<Found> files, Instant deadline) throws IOException {
        List<EmbeddedFileInfo> described = new ArrayList<>(files.size());
        for (Found file : files) {
            requireBefore(deadline);
            Read head = read(file.stream(), headLimit(), deadline);
            String mime = head.unsupported() ? null : recognised(head.bytes());
            Double seconds = null;
            if (mime != null && mime.startsWith("audio/")) {
                long total = head.more() ? file.declaredBytes() : head.bytes().length;
                // A damaged head, or a partial read of a format whose duration sits at its
                // end (Ogg), proves nothing about the length, whatever size is declared.
                boolean partialOgg = head.more() && mime.equals("audio/ogg");
                seconds = head.damaged() || partialOgg ? null : AudioDuration.seconds(mime, head.bytes(), total);
            }
            described.add(new EmbeddedFileInfo(file.name(), mime, file.declaredBytes(), file.page(), seconds));
        }
        return described;
    }

    /**
     * What one unit's audio has used of the read's decode allowance, carried from
     * window to window as plain data.
     */
    static final class Allowance {
        private final long maxDecodedBytes;
        private long decoded;

        Allowance(long maxDecodedBytes) {
            this.maxDecodedBytes = maxDecodedBytes;
        }

        long remaining() {
            return Math.max(0, maxDecodedBytes - decoded);
        }
    }

    /**
     * The audio among {@code files}, each as an {@link AudioBlock} at its anchor
     * once the sink kept it, or as a placeholder that says why not; files that are
     * not audio give no block.
     *
     * @param maxFileBytes
     *            the per-stream bound
     *            ({@link ExtractionLimits#maxUncompressedBytes()})
     */
    static List<Block> takeAudio(List<Found> files, BlockOptions.Audio options, Allowance allowance, long maxFileBytes,
                                 int trailingPage, Instant deadline)
            throws IOException {
        List<Block> blocks = new ArrayList<>();
        AudioSink sink = options.sink();
        for (Found file : files) {
            requireBefore(deadline);
            // The first read honours the per-file and the unit-wide bounds too, so a
            // file over either never fits inside it and is stored whole.
            int headCap = (int) Math.min(headLimit(), Math.min(maxFileBytes, allowance.remaining()));
            Read head = read(file.stream(), headCap, deadline);
            allowance.decoded += head.bytes().length;
            String mime = head.unsupported() ? null : recognised(head.bytes());
            if (mime == null || !mime.startsWith("audio/")) {
                continue; // listed in the manifest, never read further, never stored
            }
            int page = file.page() != null ? file.page() : trailingPage;
            float y = file.page() != null ? file.y() : Float.MAX_VALUE;
            String why;
            String reason;
            byte[] bytes = head.bytes();
            boolean whole = !head.more();
            if (whole && head.damaged()) {
                blocks.add(placeholder(file, page, y, "its data is damaged"));
                sink.notExtracted(page, "DAMAGED");
                continue;
            }
            if (!whole) {
                long budget = PdfDecodeBudget.remaining();
                long cap = Math.min(maxFileBytes, allowance.remaining());
                boolean budgetBound = budget >= 0 && budget < cap;
                if (budgetBound) {
                    cap = budget;
                }
                boolean allowanceBound = allowance.remaining() < maxFileBytes;
                Read all = read(file.stream(), (int) Math.min(cap, Integer.MAX_VALUE - 8), deadline);
                allowance.decoded += all.bytes().length;
                if (all.more()) {
                    bytes = null;
                    reason = budgetBound || allowanceBound ? "OVER_BUDGET" : "TOO_LARGE";
                    why = budgetBound || allowanceBound
                            ? "reading it would take more than this document may use"
                            : "it is larger than the " + maxFileBytes + " bytes one embedded file may have";
                    blocks.add(placeholder(file, page, y, why));
                    sink.notExtracted(page, reason);
                    continue;
                }
                if (all.damaged()) {
                    blocks.add(placeholder(file, page, y, "its data is damaged"));
                    sink.notExtracted(page, "DAMAGED");
                    continue;
                }
                bytes = all.bytes();
            }
            Double seconds = AudioDuration.seconds(mime, bytes, bytes.length);
            if (seconds == null) {
                blocks.add(placeholder(file, page, y, "its length could not be read"));
                sink.notExtracted(page, "DURATION_UNKNOWN");
                continue;
            }
            if (seconds > options.maxDurationSeconds()) {
                blocks.add(placeholder(file, page, y, "it plays longer than the " + options.maxDurationSeconds()
                        + " seconds one audio file may"));
                sink.notExtracted(page, "TOO_LONG");
                continue;
            }
            ImageSink.Kept kept = sink.accept(new ExtractedAudio(file.id(), file.page() != null ? file.page() : 0, bytes,
                    mime, seconds, file.name()));
            if (kept == null || !kept.kept()) {
                blocks.add(placeholder(file, page, y,
                        kept == null || kept.reason() == null ? "it could not be stored" : kept.reason()));
                continue;
            }
            blocks.add(new AudioBlock(page, y, 0, file.id(), mime, bytes.length, seconds, file.name()));
        }
        return blocks;
    }

    /** A note where an audio file would stand, saying why it does not. */
    static TextBlock placeholder(Found file, int page, float y, String why) {
        String where = file.page() != null ? " on page " + file.page() : " attached to the document";
        return new TextBlock(page, y, 0, "[Audio '" + quotable(file.name()) + "'" + where + " not included: " + why + ".]",
                false);
    }

    /**
     * A file name as it may stand between quotes in a line this pipeline writes: no
     * brackets, which would forge the end of the line, and no quote marks.
     */
    static String quotable(String name) {
        return name == null ? UNNAMED : name.replace('[', '(').replace(']', ')').replace('\'', '’');
    }

    /**
     * How many first bytes to read: {@value #HEAD_BYTES}, or what the decode budget
     * has left when that is less, so a look at a file never spends the budget past
     * its end.
     */
    private static int headLimit() {
        long budget = PdfDecodeBudget.remaining();
        return budget < 0 ? HEAD_BYTES : (int) Math.min(HEAD_BYTES, budget);
    }

    /** The type the first bytes show, or null when they show none. */
    private static String recognised(byte[] head) {
        String mime = MimeValidator.detectMime(head);
        return "application/octet-stream".equals(mime) ? null : mime;
    }

    // --- annotations and name tree ---

    private record Attached(COSDictionary annotation, COSBase spec) {
    }

    /** A page's {@code FileAttachment} annotations, at most the per-page cap. */
    private static List<Attached> attachments(PDPage page) {
        COSArray annots = page.getCOSObject().getCOSArray(COSName.ANNOTS);
        if (annots == null) {
            return List.of();
        }
        List<Attached> attached = new ArrayList<>();
        int examined = Math.min(annots.size(), MAX_ANNOTATIONS_PER_PAGE);
        for (int i = 0; i < examined; i++) {
            if (annots.getObject(i) instanceof COSDictionary annotation
                    && FILE_ATTACHMENT.equals(annotation.getCOSName(COSName.SUBTYPE))) {
                COSBase spec = annotation.getDictionaryObject(COSName.FS);
                if (spec != null) {
                    attached.add(new Attached(annotation, spec));
                }
            }
        }
        return attached;
    }

    /** An annotation's top, from the top of its page, in points. */
    private static float top(PDPage page, COSDictionary annotation) {
        COSArray rect = annotation.getCOSArray(COSName.RECT);
        if (rect == null || rect.size() < 4) {
            return 0f;
        }
        PDRectangle box = page.getCropBox();
        float upper = Math.max(rect.toFloatArray()[1], rect.toFloatArray()[3]);
        float y = box.getUpperRightY() - upper;
        return Float.isFinite(y) ? Math.max(0f, y) : 0f;
    }

    /** The embedded file stream of a file specification, or null. */
    static COSStream embeddedStream(COSBase spec) {
        if (!(spec instanceof COSDictionary dictionary)) {
            return null; // a bare file name refers to a file outside the PDF: never opened
        }
        COSDictionary ef = dictionary.getCOSDictionary(COSName.EF);
        if (ef == null) {
            return null;
        }
        COSBase stream = ef.getDictionaryObject(COSName.UF);
        if (!(stream instanceof COSStream)) {
            stream = ef.getDictionaryObject(COSName.F);
        }
        return stream instanceof COSStream cosStream ? cosStream : null;
    }

    /** The size the stream declares, or -1. */
    private static long declaredBytes(COSStream stream) {
        COSDictionary params = stream.getCOSDictionary(COSName.PARAMS);
        long size = params == null ? -1 : params.getLong(COSName.SIZE, -1);
        return size >= 0 ? size : -1;
    }

    /**
     * A file's name: its Unicode name, else its name, else the name-tree key,
     * cleaned, without any folder part, at most {@value #MAX_NAME_CHARS} code
     * points.
     */
    static String name(COSBase spec, String key) {
        String raw = null;
        if (spec instanceof COSDictionary dictionary) {
            raw = dictionary.getString(COSName.UF);
            if (raw == null || raw.isBlank()) {
                raw = dictionary.getString(COSName.F);
            }
        }
        if (raw == null || raw.isBlank()) {
            raw = key;
        }
        if (raw == null) {
            return UNNAMED;
        }
        int slash = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
        String base = slash >= 0 ? raw.substring(slash + 1) : raw;
        String cleaned = PdfStructureExtractor.cleanTitle(base);
        if (cleaned == null) {
            return UNNAMED;
        }
        return cleaned.codePointCount(0, cleaned.length()) <= MAX_NAME_CHARS
                ? cleaned
                : cleaned.substring(0, cleaned.offsetByCodePoints(0, MAX_NAME_CHARS));
    }

    /**
     * A stream's object number and generation, or its identity when it has none.
     */
    private record Key(long number, int generation, Object identity) {
        static Key of(COSStream stream) {
            COSObjectKey key = stream.getKey();
            return key == null ? new Key(-1, -1, stream) : new Key(key.getNumber(), key.getGeneration(), null);
        }
    }

    /**
     * The {@code EmbeddedFiles} name tree's pairs, depth first in kid order, each
     * node once; every node, kid and pair examined counts against
     * {@value #MAX_NAME_TREE_ENTRIES}.
     */
    private static final class NameTreeWalk {
        record Pair(String key, COSBase spec) {
        }

        private final Instant deadline;
        private int examined;
        boolean truncated;

        NameTreeWalk(Instant deadline) {
            this.deadline = deadline;
        }

        List<Pair> pairs(PDDocument document) {
            List<Pair> pairs = new ArrayList<>();
            COSDictionary names = document.getDocumentCatalog().getCOSObject().getCOSDictionary(COSName.NAMES);
            COSDictionary tree = names == null ? null : names.getCOSDictionary(COSName.EMBEDDED_FILES);
            if (tree == null) {
                return pairs;
            }
            final class Cursor {
                final COSArray kids;
                int next;

                Cursor(COSDictionary node) {
                    this.kids = node.getCOSArray(COSName.KIDS);
                }
            }
            Set<COSDictionary> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            Deque<Cursor> stack = new ArrayDeque<>();
            if (!charge() || !readPairs(tree, pairs)) {
                return pairs;
            }
            seen.add(tree);
            stack.push(new Cursor(tree));
            while (!stack.isEmpty()) {
                Cursor cursor = stack.peek();
                if (cursor.kids == null || cursor.next >= cursor.kids.size()) {
                    stack.pop();
                    continue;
                }
                if (!charge()) {
                    return pairs;
                }
                if (cursor.kids.getObject(cursor.next++) instanceof COSDictionary kid && seen.add(kid)) {
                    if (!readPairs(kid, pairs)) {
                        return pairs;
                    }
                    stack.push(new Cursor(kid));
                }
            }
            return pairs;
        }

        private boolean readPairs(COSDictionary node, List<Pair> pairs) {
            COSArray array = node.getCOSArray(COSName.NAMES);
            if (array != null) {
                for (int i = 0; i + 1 < array.size(); i += 2) {
                    if (!charge()) {
                        return false;
                    }
                    String key = array.getObject(i) instanceof COSString string ? string.getString() : null;
                    pairs.add(new Pair(key, array.getObject(i + 1)));
                }
            }
            return true;
        }

        private boolean charge() {
            if (++examined > MAX_NAME_TREE_ENTRIES) {
                truncated = true;
                return false;
            }
            if (examined % OBJECTS_PER_DEADLINE_CHECK == 0) {
                requireBefore(deadline);
            }
            return true;
        }
    }

    // --- reading a stream ---

    /**
     * What a bounded read produced.
     *
     * @param bytes
     *            at most the bytes asked for
     * @param more
     *            whether the stream holds more than that
     * @param unsupported
     *            whether its encoding is not read here; then {@code bytes} is empty
     * @param damaged
     *            whether a compressed stream ended early or failed to decode, so
     *            {@code bytes} is only what came out before that
     */
    record Read(byte[] bytes, boolean more, boolean unsupported, boolean damaged) {
        Read(byte[] bytes, boolean more, boolean unsupported) {
            this(bytes, more, unsupported, false);
        }
    }

    private static final int CHUNK = 16 * 1024;

    /**
     * Reads at most {@code max} decoded bytes of {@code stream}, each charged to
     * the decode budget armed on this thread before it is kept.
     */
    static Read read(COSStream stream, int max, Instant deadline) throws IOException {
        Encoding encoding = encoding(stream);
        if (encoding == Encoding.UNSUPPORTED) {
            return new Read(new byte[0], false, true);
        }
        var out = new ByteArrayOutputStream(Math.min(Math.max(0, max), CHUNK * 4));
        byte[] buffer = new byte[CHUNK];
        try (InputStream raw = stream.createRawInputStream()) {
            if (encoding == Encoding.RAW) {
                while (out.size() < max) {
                    int n = raw.read(buffer, 0, Math.min(buffer.length, max - out.size()));
                    if (n < 0) {
                        return new Read(out.toByteArray(), false, false);
                    }
                    PdfDecodeBudget.charge(n);
                    out.write(buffer, 0, n);
                    requireBefore(deadline);
                }
                return new Read(out.toByteArray(), raw.read() >= 0, false);
            }
            return inflate(raw, max, out, buffer, deadline);
        }
    }

    private static Read inflate(InputStream raw, int max, ByteArrayOutputStream out, byte[] buffer, Instant deadline)
            throws IOException {
        var inflater = new Inflater();
        byte[] input = new byte[CHUNK];
        try {
            byte[] probe = new byte[1];
            while (true) {
                requireBefore(deadline);
                if (inflater.needsInput()) {
                    int n = raw.read(input);
                    if (n < 0) {
                        return new Read(out.toByteArray(), false, false, !inflater.finished());
                    }
                    inflater.setInput(input, 0, n);
                }
                if (out.size() >= max) {
                    // One byte more says whether the stream goes on; it is not kept.
                    int more = inflater.inflate(probe);
                    if (more > 0) {
                        return new Read(out.toByteArray(), true, false);
                    }
                    if (inflater.finished() || inflater.needsDictionary()) {
                        return new Read(out.toByteArray(), false, false, !inflater.finished());
                    }
                    continue;
                }
                int n = inflater.inflate(buffer, 0, Math.min(buffer.length, max - out.size()));
                if (n > 0) {
                    PdfDecodeBudget.charge(n);
                    out.write(buffer, 0, n);
                    requireBefore(deadline);
                } else if (inflater.finished() || inflater.needsDictionary()) {
                    return new Read(out.toByteArray(), false, false, !inflater.finished());
                }
            }
        } catch (DataFormatException e) {
            // Damaged data: what came out before it is all there is, and it is not a whole
            // file.
            return new Read(out.toByteArray(), false, false, true);
        } finally {
            inflater.end();
        }
    }

    private enum Encoding {
        RAW, FLATE, UNSUPPORTED
    }

    private static Encoding encoding(COSStream stream) {
        COSBase filters = stream.getFilters();
        COSName only = null;
        if (filters instanceof COSName name) {
            only = name;
        } else if (filters instanceof COSArray array) {
            if (array.size() == 0) {
                return Encoding.RAW;
            }
            if (array.size() != 1 || !(array.getObject(0) instanceof COSName name)) {
                return Encoding.UNSUPPORTED;
            }
            only = name;
        } else if (filters != null) {
            return Encoding.UNSUPPORTED;
        }
        if (only == null) {
            return Encoding.RAW;
        }
        if (!COSName.FLATE_DECODE.equals(only) && !COSName.FL.equals(only)) {
            return Encoding.UNSUPPORTED;
        }
        COSBase params = stream.getDictionaryObject(COSName.DECODE_PARMS, COSName.DP);
        if (params instanceof COSArray array && array.size() > 0) {
            params = array.getObject(0);
        }
        if (params instanceof COSDictionary dictionary && dictionary.getInt(COSName.PREDICTOR, 1) > 1) {
            return Encoding.UNSUPPORTED;
        }
        return Encoding.FLATE;
    }

    private static void requireBefore(Instant deadline) {
        if (Instant.now().isAfter(deadline) || Thread.currentThread().isInterrupted()) {
            throw new UnreadableDocumentException(BoundedTextStripper.TOO_LONG);
        }
    }
}
