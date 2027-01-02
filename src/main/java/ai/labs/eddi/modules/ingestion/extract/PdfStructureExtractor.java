/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PageLayout.Line;
import ai.labs.eddi.modules.ingestion.extract.document.AudioBlock;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.EmbeddedFileInfo;
import ai.labs.eddi.modules.ingestion.extract.document.ExtractedImage;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.ImageSink;
import ai.labs.eddi.modules.ingestion.extract.document.NoteBlock;
import ai.labs.eddi.modules.ingestion.extract.document.RenderTime;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import ai.labs.eddi.modules.ingestion.extract.document.TableBlock;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import ai.labs.eddi.modules.ingestion.extract.document.UnitBudgetFitter;
import ai.labs.eddi.modules.ingestion.extract.document.UnitBudgetFitter.Section;
import jakarta.enterprise.context.ApplicationScoped;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Reads a PDF's structure — its pages, its outline, roughly how much text each
 * page holds — and cuts it into units: a {@link DocumentManifest}. Stateless;
 * nothing is stored, and no text leaves it.
 *
 * <h2>Bounded like the text extractor</h2>
 * <p>
 * The same defences as {@link PdfTextExtractor}, in the same order: the
 * {@link PdfStreamBudget} scan of the raw bytes, then a {@link PdfDecodeBudget}
 * armed for the whole read, checked again when the read is done however it
 * ended; the parser's scratch space capped; every page's program checked
 * against the deadline and its glyphs capped. <b>The decode budget lives on the
 * calling thread</b>: nothing here hands work to another thread, and whatever
 * later does must open a budget there.
 *
 * <p>
 * PDFBox's own outline and name-tree helpers are not used. They follow
 * {@code /Parent} chains and recurse into {@code /Kids} without remembering
 * where they have been, so a file whose tree refers back to itself loops or
 * overflows the stack. Both are walked here instead, iteratively, each object
 * visited once, with a cap on how many, and the deadline checked every
 * {@value #OBJECTS_PER_DEADLINE_CHECK} objects.
 *
 * <p>
 * The page tree cannot be avoided the same way: PDFBox's page iterator, which
 * text extraction uses, recurses once per branch it enters and builds every
 * page object up front. So the tree is first walked here exactly as the
 * iterator will walk it — kid by kid, with its rule for branches seen before —
 * but with an explicit stack, and refused when the iterator would recurse
 * deeper than {@value #MAX_PAGE_TREE_DEPTH} levels or build more than
 * {@value #MAX_PAGES} pages. A tree that lists one page twice is refused too:
 * the iterator would yield that page twice, and the page numbers here and those
 * the text engine counts would disagree. One recursion is out of reach: when
 * the cross-reference table is broken, the parser rebuilds it and walks the
 * page tree recursively before this code has the document. A
 * {@link StackOverflowError} from there — or from anywhere else in the read —
 * is caught at the boundary and reported as an unreadable file.
 *
 * <h2>The cut</h2>
 * <ul>
 * <li>{@link SplitStrategy#OUTLINE}: the outline's top-level entries, and the
 * entries one level below them as their parts. Deeper levels are not units.
 * When the outline has a single top-level entry, its children are taken as the
 * top level. Entries are ordered by the page they point to; entries pointing to
 * the same page as an earlier one, or to no page, are skipped. A chapter runs
 * to the page before the next one starts — a chapter that starts mid-page owns
 * that page — and pages before the first chapter form a unit of their own. The
 * first part of a chapter starts where the chapter starts. An outline is usable
 * when two or more top-level entries point to different pages of the document —
 * the front-matter unit does not count; otherwise the document is cut by
 * pages.</li>
 * <li>{@link SplitStrategy#HEADINGS}: headings found by font size
 * ({@link PageLayout}): on each page, a short line set at least
 * {@value PageLayout#HEADING_RATIO} times the page's body size. Heading sizes
 * are grouped into levels, a level holding sizes within 5 % of its largest; the
 * first level — largest first — with headings on two or more pages makes the
 * chapters, and the level below it their parts. A larger heading that occurs on
 * one page only, a title page's title say, starts nothing. The chapters are
 * then placed exactly as outline entries are. Fewer than two chapters: cut by
 * pages.</li>
 * <li>{@link SplitStrategy#PAGES}: windows of
 * {@link SplitConfig#pagesPerUnit()} pages.</li>
 * <li>{@link SplitStrategy#AUTO}: the outline when usable, else the headings,
 * else pages. A document with no text in the pages measured is cut by pages: a
 * scan has no estimates to fit, and pages are what its reader can name.</li>
 * </ul>
 * Then {@link UnitBudgetFitter} fits the units to the budget. The estimate for
 * a page is its laid-out characters divided by four; pages past
 * {@link ExtractionLimits#maxParts()} are not read, get the average of those
 * that were, and are not searched for headings.
 *
 * <p>
 * A page whose body text stands in columns is read top to bottom all the same,
 * so lines of different columns alternate; the manifest names such pages in a
 * warning.
 *
 * <h2>Blocks</h2>
 * <p>
 * {@link #blocks} reads one unit's pages again, under the same bounds, as
 * {@link TextBlock}s in reading order — page, then top to bottom, then left to
 * right — a heading a block of its own, consecutive body lines one block. When
 * a top-level unit's title heading stands below other text on its first page,
 * the unit started mid-page: a note block first says that the text above the
 * heading belongs to the unit before. Parts get no such note.
 *
 * <h2>Files too large for memory</h2>
 * <p>
 * {@link #manifest(Path, String, SplitConfig, ExtractionLimits, PdfWindowReader.Options, int)}
 * and
 * {@link #blocks(Path, DocumentUnit, BlockOptions, ExtractionLimits, PdfWindowReader.Options, int)}
 * read a file on disk through {@link PdfWindowReader}, a window of pages at a
 * time, the document opened afresh for each: the same scan, the same cut and
 * the same blocks as the array overloads, from shared code. The decode budget
 * applies <b>per window</b>; time is bounded per window and for the whole read
 * ({@link PdfWindowReader.Options#readDeadline()}), which the raw-byte scan,
 * the pass that numbers the pages, every window and the outline pass all count
 * against. The raw-byte scan runs over the file through
 * {@link PdfStreamBudgetFile}; the SHA-256 is computed as the file streams
 * through it. No byte array of the whole file is made.
 *
 * <p>
 * With {@link BlockOptions#images()} set, the unit's embedded images join its
 * blocks at their reading position ({@link UnitImages}): small images, rules
 * and the document's repeated images (logos) left out, captions attached, each
 * image handed to the caller's sink as it is encoded, and a placeholder where
 * one cannot be taken. An image stream is decoded and handed to the sink once
 * per unit, however often and in however many windows it is drawn, and the
 * unit's images share one decode allowance
 * ({@link ExtractionLimits#maxDecodedBytes()}) whether it is read whole or in
 * windows. {@link #imageCensus} finds the repeated images and counts figures
 * per page, without decoding, from an array or, window by window, from a file;
 * the manifest holds no image counts until a caller adds them from it. With
 * {@link BlockOptions#audio()} set, the unit's embedded audio files join its
 * blocks too ({@link PdfEmbeddedFileCollector}), read after its text;
 * {@link #embeddedFiles} lists a document's embedded files for its manifest.
 * Tables are not counted yet. Warnings never quote the document: outline
 * titles, headings and captions are data and go only into the units' titles and
 * the blocks, cleaned of control characters and cut to length.
 *
 * <p>
 * With {@link BlockOptions#renders()} set, the byte-array read also renders
 * pages and regions as images ({@link PdfPageRenderer}), each at its reading
 * position: a page without a text layer (a scan) when {@code SCANNED} is asked
 * for, the vector figures {@link RuledRegionFinder} finds when {@code VECTOR}
 * is, every page when {@code ALWAYS} is, and ruled table regions when table
 * regions are. A page rendered whole takes none of its embedded images: they
 * are in the rendering. What to render is decided during the text read; the
 * renders run after it, once the document is closed, on the render executor and
 * its own copy of the document. The file-path read does not render.
 *
 * <p>
 * With {@link BlockOptions#tables()} set, both reads find the unit's tables
 * ({@link PageTables}, {@link TableDetector}) from the same text pass and the
 * same graphics pass: a sure table becomes a {@link TableBlock} at its reading
 * position and its lines leave the text flow; a table continued on the next
 * page is one block; a table that is not sure stays text.
 */
@ApplicationScoped
public class PdfStructureExtractor {

    private static final Logger LOGGER = Logger.getLogger(PdfStructureExtractor.class);

    /**
     * How the closing note of a block read starts when the read stopped inside a
     * page, at its character limit. A reader that must know whether every page was
     * read (lexical search) looks for it.
     */
    public static final String NOTE_TEXT_CUT = "[The text of this part stops here";

    /**
     * How the closing note of a block read starts when it read only its first
     * pages, each of them whole.
     */
    public static final String NOTE_PAGES_CUT = "[Only the first ";

    /**
     * The note a document job stores on a page it read only in part, because the
     * page holds more text than one page read takes.
     */
    public static final String NOTE_PAGE_CLIPPED = "[The rest of this page's text was not read";

    private final ImageNormalizer normalizer;
    private final PdfPageRenderer renderer;

    /** Decodes images with PDFBox; renders on the shared render executor. */
    public PdfStructureExtractor() {
        this(new ImageNormalizer());
    }

    /** With the normalizer a test supplies. */
    PdfStructureExtractor(ImageNormalizer normalizer) {
        this(normalizer, new PdfPageRenderer(RenderExecutor.shared(), normalizer));
    }

    /** With the normalizer and the renderer a test supplies. */
    PdfStructureExtractor(ImageNormalizer normalizer, PdfPageRenderer renderer) {
        this.normalizer = normalizer;
        this.renderer = renderer;
    }

    /** Outline entries read at most; the rest are ignored, with a warning. */
    static final int MAX_OUTLINE_ITEMS = 2_000;

    /** Named-destination entries and name-tree nodes visited at most. */
    static final int MAX_NAMED_DESTINATIONS = 50_000;

    /**
     * Levels of {@code /Pages} nodes a page tree may have. Real files have a
     * handful; PDFBox's page iterator recurses once per level.
     */
    static final int MAX_PAGE_TREE_DEPTH = 256;

    /**
     * Pages a document may have. PDFBox builds an object per page, and a page can
     * be a {@code null} in a {@code /Kids} array — a few decoded bytes that become
     * a dictionary, a queue entry and a map entry here — so the decode budget,
     * which bounds the bytes, does not bound the heap. Fifty times what the large
     * document work is planned for.
     */
    static final int MAX_PAGES = 250_000;

    /**
     * {@code /Kids} entries of any type the page-tree walk examines at most — the
     * entries PDFBox's page iterator will visit too. A genuine tree has about one
     * per page plus one per branch; numbers, names and strings in a {@code /Kids}
     * array count no page but still cost a step (and a PDFBox WARN) each.
     */
    static final long MAX_PAGE_TREE_ENTRIES = 4L * MAX_PAGES;

    /** How many objects a walk visits between deadline checks. */
    private static final int OBJECTS_PER_DEADLINE_CHECK = 64;

    private static final COSName GO_TO = COSName.getPDFName("GoTo");

    /** Bytes of a file the raw-byte scan is given one window's deadline for. */
    static final long SCAN_BYTES_PER_WINDOW_DEADLINE = 64L * 1024 * 1024;

    /** Headings collected at most; later ones are ignored, with a warning. */
    static final int MAX_HEADINGS = MAX_OUTLINE_ITEMS;

    /** Sizes within this fraction of a level's largest belong to that level. */
    private static final float SAME_LEVEL = 0.95f;

    /** Pages a warning lists by number at most. */
    private static final int MAX_PAGES_NAMED = 20;

    /**
     * Rows of body text that must stand above a unit's heading before its first
     * page is said to begin with the part before: one row is a running header or a
     * page number.
     */
    static final int MIN_ROWS_ABOVE = 2;

    /**
     * Glyphs one page may lay out beyond the characters still wanted, as in
     * {@link PdfTextExtractor}.
     */
    private static final int GLYPH_SLACK = 20_000;

    /**
     * Two body lines belong to one block when the second's top is at most this many
     * font sizes below the first's: ordinary leading, not a blank line.
     */
    private static final float PARAGRAPH_LEADING = 2f;

    static final String WARNING_NO_OUTLINE = "This PDF has no usable outline, so it was cut into page windows.";
    static final String WARNING_NO_HEADINGS = "No headings were found on two or more pages of this PDF, so it was "
            + "cut into page windows.";
    static final String WARNING_NO_OUTLINE_OR_HEADINGS = "This PDF has no usable outline and no headings were "
            + "found on two or more pages, so it was cut into page windows.";
    static final String WARNING_CUT_BY_HEADINGS = "This PDF has no usable outline, so it was cut at headings found "
            + "by their font size; a heading set like body text is not found.";
    static final String WARNING_HEADINGS_TRUNCATED = "More than " + MAX_HEADINGS + " headings were found; only the "
            + "first " + MAX_HEADINGS + " were used.";
    static final String WARNING_OUTLINE_LOOP = "The outline refers back to itself; entries were read once each.";
    static final String WARNING_OUTLINE_TRUNCATED = "The outline has more than " + MAX_OUTLINE_ITEMS
            + " entries; only the first " + MAX_OUTLINE_ITEMS + " were read.";
    static final String WARNING_NAMES_TRUNCATED = "The PDF names more destinations than are read; outline "
            + "entries pointing past them were skipped.";

    static final String FRONT_MATTER = "Front matter";

    /**
     * The warning for a document with no text in the pages measured — all of them,
     * or the first {@link ExtractionLimits#maxParts()}.
     */
    static String noTextWarning(int measured, int pageCount) {
        String where = measured < pageCount ? "in the first " + measured + " of its " + pageCount + " pages" : "";
        return "This PDF has no text layer" + (where.isEmpty() ? "" : " " + where)
                + " (a scan, perhaps), so it was cut into page windows and its estimates are zero.";
    }

    /**
     * The warning for pages whose text stands in columns, naming at most
     * {@value #MAX_PAGES_NAMED} pages, runs of them as ranges.
     */
    static String multiColumnWarning(List<Integer> pages) {
        List<Integer> shown = pages.subList(0, Math.min(pages.size(), MAX_PAGES_NAMED));
        var named = new StringBuilder();
        for (int i = 0; i < shown.size(); i++) {
            int first = shown.get(i);
            while (i + 1 < shown.size() && shown.get(i + 1) == shown.get(i) + 1) {
                i++;
            }
            int last = shown.get(i);
            if (!named.isEmpty()) {
                named.append(", ");
            }
            named.append(first == last ? String.valueOf(first) : first + "–" + last);
        }
        int more = pages.size() - shown.size();
        return "Text in columns was found on " + (pages.size() == 1 ? "page " : "pages ") + named
                + (more > 0 ? " and " + more + " more" : "") + "; it is read top to bottom across the columns, "
                + "so their lines alternate.";
    }

    /**
     * @param pdf
     *            the file, whole
     * @param rootRef
     *            the storage reference the manifest describes; carried, not used
     * @param split
     *            how to cut it; null for {@link SplitConfig#defaults()}
     * @param limits
     *            what reading it may cost; null for
     *            {@link ExtractionLimits#defaults()}
     * @throws UnreadableDocumentException
     *             when the file is encrypted, corrupt, has no pages, or costs more
     *             than {@code limits} allow — the caller then handles it as it
     *             handles any PDF today
     */
    public DocumentManifest manifest(byte[] pdf, String rootRef, SplitConfig split, ExtractionLimits limits) {
        return manifest(pdf, rootRef, split, limits, true);
    }

    /**
     * @param preFilter
     *            whether to run the raw-byte scan first. Off only in tests that
     *            show the decode budget holds on its own
     */
    DocumentManifest manifest(byte[] pdf, String rootRef, SplitConfig split, ExtractionLimits limits,
                              boolean preFilter) {
        if (pdf == null) {
            throw new UnreadableDocumentException("This file could not be read as a PDF.");
        }
        SplitConfig config = split == null ? SplitConfig.defaults() : split;
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        Structure structure = guarded(pdf, bounds, preFilter, (document, pageNumbers, deadline) -> {
            int pageCount = pageNumbers.size();
            var scanner = new PageScanner(pageCount, findHeadings(config));
            scanner.scan(document, 1, scanner.measured(bounds), bounds, deadline);
            Set<String> warnings = new LinkedHashSet<>();
            PageScan scan = scanner.finish(bounds, warnings);
            return structure(scan, pageCount, config, bounds, warnings,
                    found -> new OutlineReader(document, pageNumbers, pageCount, deadline, found).sections());
        });
        return fitted(structure, rootRef, sha256(pdf), config);
    }

    /**
     * {@link #manifest(byte[], String, SplitConfig, ExtractionLimits)} for a file
     * on disk, read a window of pages at a time: the same manifest from the same
     * bytes, without the file or the whole document on the heap.
     *
     * <p>
     * Three kinds of pass, each its own open of the document: one numbers the
     * pages; one per window of {@code windowPages} measures its pages; one reads
     * the outline, when the cut needs it. Each runs under {@code reading}'s decode
     * budget <b>per window</b>, and before the earlier of its window deadline and
     * the read deadline, which counts from the start of this call and covers the
     * raw-byte scan too; {@code limits} decides what is measured and the per-stream
     * bound of the raw-byte scan, as it does for an array, and its
     * {@link ExtractionLimits#maxDuration()} is not used:
     * {@link PdfWindowReader.Options#readDeadline()} is this read's.
     *
     * @param windowPages
     *            pages per window, at least 1
     * @throws UnreadableDocumentException
     *             as the array overload does, and when a window exceeds its bounds
     */
    public DocumentManifest manifest(Path pdf, String rootRef, SplitConfig split, ExtractionLimits limits,
                                     PdfWindowReader.Options reading, int windowPages) {
        SplitConfig config = split == null ? SplitConfig.defaults() : split;
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        var reader = new PdfWindowReader(reading);
        int pageCount = prepare(pdf, bounds, reader, windowPages, true);
        var scanner = new PageScanner(pageCount, findHeadings(config));
        int measured = scanner.measured(bounds);
        for (long first = 1; first <= measured; first += windowPages) {
            int last = (int) Math.min(measured, first + windowPages - 1);
            reader.withWindow(pdf, (int) first, last, (document, window) -> {
                scanner.scan(document, window.firstPage(), window.lastPage(), bounds, window.deadline());
                return null;
            });
        }
        Set<String> warnings = new LinkedHashSet<>();
        PageScan scan = scanner.finish(bounds, warnings);
        Structure structure = structure(scan, pageCount, config, bounds, warnings,
                found -> reader.withDocument(pdf, (document, window) -> {
                    Map<COSDictionary, Integer> pageNumbers = numberPages(document, window.deadline());
                    if (pageNumbers.size() != pageCount) {
                        throw new UnreadableDocumentException("This PDF changed while it was read.");
                    }
                    return new OutlineReader(document, pageNumbers, pageCount, window.deadline(), found).sections();
                }));
        String sha256 = sha256(pdf);
        reader.requireBeforeReadDeadline();
        return fitted(structure, rootRef, sha256, config);
    }

    /**
     * Fits the sections to the budget, outside any read: the fitting is pure, and a
     * fault in it is this code's, not the file's — it must not be reported as an
     * unreadable PDF.
     */
    private static DocumentManifest fitted(Structure structure, String rootRef, String sha256, SplitConfig config) {
        UnitBudgetFitter.Result fitted = UnitBudgetFitter.fit(structure.sections(), structure.tokens(), config);
        Set<String> warnings = new LinkedHashSet<>(structure.warnings());
        warnings.addAll(fitted.warnings());
        return new DocumentManifest(rootRef, sha256, structure.tokens().length, structure.used(), fitted.units(),
                List.of(), List.copyOf(warnings));
    }

    /**
     * What every read of a file begins with: the raw-byte scan over the file, then
     * a pass that numbers the pages — refusing a tree that lists a page twice or
     * none — and returns how many there are.
     */
    private static int prepare(Path pdf, ExtractionLimits bounds, PdfWindowReader reader, int windowPages,
                               boolean preScan) {
        if (pdf == null) {
            throw new UnreadableDocumentException("This file could not be read as a PDF.");
        }
        if (windowPages < 1) {
            throw new IllegalArgumentException("windowPages must be at least 1");
        }
        if (preScan) {
            preScan(pdf, bounds, reader);
        }
        return reader.withDocument(pdf, (document, window) -> {
            int pages = numberPages(document, window.deadline()).size();
            if (pages == 0) {
                throw new UnreadableDocumentException("This PDF has no pages.");
            }
            return pages;
        });
    }

    /**
     * The raw-byte scan over a file, as
     * {@link #manifest(Path, String, SplitConfig, ExtractionLimits, PdfWindowReader.Options, int)}
     * runs it first: once per file is enough.
     *
     * @throws UnreadableDocumentException
     *             when a compressed stream expands past
     *             {@link ExtractionLimits#maxUncompressedBytes()}
     */
    public static void preScan(Path pdf, ExtractionLimits limits, PdfWindowReader.Options reading) {
        preScan(pdf, limits == null ? ExtractionLimits.defaults() : limits, new PdfWindowReader(reading));
    }

    /** The raw-byte scan as the first step of {@code reader}'s read. */
    private static void preScan(Path pdf, ExtractionLimits bounds, PdfWindowReader reader) {
        reader.requireBeforeReadDeadline();
        Instant scan = scanDeadline(pdf, reader.options());
        try {
            PdfStreamBudgetFile.requireWithin(pdf, bounds.maxUncompressedBytes(),
                    scan.isBefore(reader.readDeadline()) ? scan : reader.readDeadline());
        } catch (UnreadableDocumentException e) {
            throw reader.overrun(e);
        }
    }

    /**
     * The raw-byte scan's own deadline: one window's for every
     * {@value #SCAN_BYTES_PER_WINDOW_DEADLINE} bytes of the file, at least one. The
     * read deadline cuts it shorter where it ends first.
     */
    private static Instant scanDeadline(Path pdf, PdfWindowReader.Options reading) {
        long size;
        try {
            size = Files.size(pdf);
        } catch (IOException e) {
            throw new UnreadableDocumentException("This file could not be read as a PDF.", e);
        }
        long windows = Math.max(1, (size + SCAN_BYTES_PER_WINDOW_DEADLINE - 1) / SCAN_BYTES_PER_WINDOW_DEADLINE);
        try {
            return PdfWindowReader.after(reading.windowDeadline().multipliedBy(windows));
        } catch (ArithmeticException e) {
            return Instant.MAX;
        }
    }

    /**
     * One unit's content in reading order: its pages' text as {@link TextBlock}s,
     * headings as blocks of their own. Read under the same bounds as
     * {@link #manifest}.
     *
     * <p>
     * At most {@link ExtractionLimits#maxParts()} pages and about
     * {@link ExtractionLimits#maxCharacters()} characters are read — a page is kept
     * whole, so the last one may run a little past it; when either stops the read
     * before the unit's last page, a note block at the end says so. A note block is
     * not a heading and quotes nothing but the document's own headings.
     *
     * @param unit
     *            a unit of this file's manifest; its pages are what is read
     * @param options
     *            what to extract beyond text; null for
     *            {@link BlockOptions#textOnly()}
     * @param limits
     *            what reading it may cost; null for
     *            {@link ExtractionLimits#defaults()}
     * @throws UnreadableDocumentException
     *             as {@link #manifest} does, and when the unit's pages are not in
     *             this file
     */
    public List<Block> blocks(byte[] pdf, DocumentUnit unit, BlockOptions options, ExtractionLimits limits) {
        return blocks(pdf, unit, options, limits, true);
    }

    /**
     * @param preFilter
     *            whether to run the raw-byte scan first. Off only in tests that
     *            show the decode budget holds on its own
     */
    List<Block> blocks(byte[] pdf, DocumentUnit unit, BlockOptions options, ExtractionLimits limits,
                       boolean preFilter) {
        Objects.requireNonNull(unit, "unit");
        if (unit.firstPage() < 1 || unit.lastPage() < unit.firstPage()) {
            throw new IllegalArgumentException("A unit covers pages first..last, first >= 1");
        }
        if (pdf == null) {
            throw new UnreadableDocumentException("This file could not be read as a PDF.");
        }
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        BlockOptions blockOptions = options == null ? BlockOptions.textOnly() : options;
        Instant end = Instant.now().plus(bounds.maxDuration());
        BlockRead read;
        try {
            read = read(pdf, unit, blockOptions, bounds, preFilter, Map.of());
        } catch (TooMuchToDecodeException e) {
            read = readWithoutHeavyPages(pdf, unit, blockOptions, bounds, end, e);
        }
        return read.finish(pdf, renderer);
    }

    private BlockRead read(byte[] pdf, DocumentUnit unit, BlockOptions options, ExtractionLimits bounds, boolean preFilter,
                           Map<Integer, Long> leftOut) {
        return guarded(pdf, bounds, preFilter, (document, pageNumbers, deadline) -> {
            for (int page : leftOut.keySet()) {
                // This copy is read once: a page without a program is passed over.
                document.getPage(page - 1).getCOSObject().removeItem(COSName.CONTENTS);
            }
            var blockRead = new BlockRead(unit, pageNumbers.size(), options, bounds, normalizer, true);
            blockRead.pages(document, unit.firstPage(), blockRead.last(), deadline);
            blockRead.name(leftOut, bounds.maxDecodedBytes());
            return blockRead;
        });
    }

    /**
     * How often a read decodes a page's program at most: for its text, its images,
     * its regions and its tables. One that is a single stream is decoded less often
     * than an array of streams.
     */
    private static final int STREAM_PASSES = 3;
    private static final int ARRAY_PASSES = 7;

    /**
     * The read once more, after its pages expanded to more than the decode budget:
     * without the ones whose programs take the most, so that one page of tens of
     * megabytes does not cost the others. Each is named instead. The budget is the
     * same as for any read, and both reads together have one read's time.
     *
     * @throws PagesTooLargeException
     *             when no page would be left
     * @throws TooMuchToDecodeException
     *             {@code failure} itself when it is not the pages' programs
     */
    private BlockRead readWithoutHeavyPages(byte[] pdf, DocumentUnit unit, BlockOptions options, ExtractionLimits bounds, Instant end,
                                            TooMuchToDecodeException failure) {
        int last = (int) Math.min(unit.lastPage(), (long) unit.firstPage() + bounds.maxParts() - 1);
        Map<Integer, Long> heavy = guarded(pdf, bounds.withMaxDuration(left(end, failure)), false,
                (document, pageNumbers, deadline) -> heavyPages(document, unit.firstPage(), Math.min(last, pageNumbers.size()),
                        bounds.maxDecodedBytes(), deadline));
        if (heavy.isEmpty()) {
            throw failure;
        }
        if (heavy.size() > last - unit.firstPage()) {
            throw new PagesTooLargeException(heavy.size(), bounds.maxDecodedBytes(), failure);
        }
        LOGGER.infof("%d of %d pages of a stored PDF are left out of a read: their programs expand to too much", heavy.size(),
                last - unit.firstPage() + 1);
        return read(pdf, unit, options, bounds.withMaxDuration(left(end, failure)), false, heavy);
    }

    private static Duration left(Instant end, TooMuchToDecodeException failure) {
        Duration left = Duration.between(Instant.now(), end);
        if (left.isNegative() || left.isZero()) {
            throw failure;
        }
        return left;
    }

    /**
     * The pages to leave out so that what the programs of the others take of a read
     * fits into {@code budget}, the largest first, with what each takes: more than
     * {@code budget} when a read of the page alone would not do either.
     * <p>
     * What is inflated here to measure is not kept. Each page is first measured up
     * to its even share of {@code budget}, so that a few large programs do not use
     * up what the ordinary pages behind them need; then the larger ones, in page
     * order, with {@code budget} once more. Those it does not reach are left out
     * too.
     */
    private static Map<Integer, Long> heavyPages(PDDocument document, int from, int to, long budget, Instant deadline) {
        long share = budget / Math.max(1, to - from + 1);
        long unmeasured = budget;
        long sum = 0;
        Map<Integer, Long> taken = new HashMap<>();
        for (int page = from; page <= to; page++) {
            PDPage read = document.getPage(page - 1);
            int passes = read.getCOSObject().getDictionaryObject(COSName.CONTENTS) instanceof COSArray ? ARRAY_PASSES : STREAM_PASSES;
            long alone = budget / passes;
            long most = Math.min(alone, share);
            long size = programSize(read, most, deadline);
            if (size > most && most < alone) {
                most = Math.min(alone, unmeasured);
                size = most > share ? programSize(read, most, deadline) : size;
                unmeasured -= Math.min(size, unmeasured);
            }
            long takes = size * passes;
            if (size > most) {
                takes = most == alone ? budget + 1 : budget; // too much alone, or not known
            }
            taken.put(page, takes);
            sum += takes;
        }
        Map<Integer, Long> heavy = new TreeMap<>();
        for (var page : taken.entrySet().stream().sorted(Map.Entry.<Integer, Long>comparingByValue().reversed()).toList()) {
            if (sum <= budget) {
                break;
            }
            heavy.put(page.getKey(), page.getValue());
            sum -= page.getValue();
        }
        return heavy;
    }

    /**
     * @throws UnreadableDocumentException
     *             once the deadline is over: a size measured until then says
     *             nothing
     */
    private static long programSize(PDPage page, long max, Instant deadline) {
        long size = PdfPageDamage.programSize(page, max, deadline);
        requireBefore(deadline);
        return size;
    }

    /**
     * What the pages asked for draw is alone more than one read may take: neither
     * splitting the file nor leaving out its attachments helps.
     */
    public static final class PagesTooLargeException extends UnreadableDocumentException {
        PagesTooLargeException(int pages, long maxBytes, Throwable cause) {
            super((pages == 1 ? "this page needs" : "these pages need") + " more memory to read than is allowed (" + maxBytes / (1024 * 1024)
                    + " MB)", cause);
        }
    }

    /** The decode budget of a read is spent. */
    private static final class TooMuchToDecodeException extends UnreadableDocumentException {
        TooMuchToDecodeException(String message) {
            super(message);
        }
    }

    /**
     * {@link #blocks(byte[], DocumentUnit, BlockOptions, ExtractionLimits)} for a
     * file on disk, read a window of {@code windowPages} pages at a time under
     * {@code reading}'s per-window bounds and its read deadline, counted from the
     * start of this call: the same blocks from the same bytes. The windows stop
     * once the unit's character allowance is spent.
     *
     * @throws UnreadableDocumentException
     *             as the array overload does, and when a window exceeds its bounds
     */
    public List<Block> blocks(Path pdf, DocumentUnit unit, BlockOptions options, ExtractionLimits limits,
                              PdfWindowReader.Options reading, int windowPages) {
        return blocks(pdf, unit, options, limits, reading, windowPages, true);
    }

    /**
     * @param preScan
     *            whether to run the raw-byte scan over the file first. A caller
     *            that reads many units of one file whose scan it has already run —
     *            its manifest was just built from it, or {@link #preScan} passed —
     *            passes {@code false}, rather than reading the whole file again per
     *            unit. The decode budget still bounds every window.
     */
    public List<Block> blocks(Path pdf, DocumentUnit unit, BlockOptions options, ExtractionLimits limits,
                              PdfWindowReader.Options reading, int windowPages, boolean preScan) {
        Objects.requireNonNull(unit, "unit");
        if (unit.firstPage() < 1 || unit.lastPage() < unit.firstPage()) {
            throw new IllegalArgumentException("A unit covers pages first..last, first >= 1");
        }
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        BlockOptions blockOptions = options == null ? BlockOptions.textOnly() : options;
        var reader = new PdfWindowReader(reading);
        int pageCount = prepare(pdf, bounds, reader, windowPages, preScan);
        var read = new BlockRead(unit, pageCount, blockOptions, bounds, normalizer, false);
        for (long first = unit.firstPage(); first <= read.last() && !read.stopped(); first += windowPages) {
            int last = (int) Math.min(read.last(), first + windowPages - 1);
            reader.withWindow(pdf, (int) first, last, (document, window) -> {
                read.pages(document, window.firstPage(), window.lastPage(), window.deadline());
                return null;
            });
        }
        return read.finish(null, null);
    }

    /**
     * What one pass over a document's images found, without decoding any.
     *
     * @param repeatedImages
     *            hashes of the raw streams of images that recur across the document
     *            ({@link ImageFilters}), the most widespread first
     * @param figuresPerPage
     *            per 1-based page, at index page − 1: images that are neither
     *            small, nor rules, nor repeated
     * @param truncated
     *            whether a cap stopped the pass, or only the first
     *            {@link ExtractionLimits#maxParts()} pages were looked at
     */
    public record ImageCensus(List<String> repeatedImages, int[] figuresPerPage, boolean truncated) {

        public ImageCensus {
            repeatedImages = List.copyOf(repeatedImages);
            figuresPerPage = figuresPerPage.clone();
        }

        @Override
        public int[] figuresPerPage() {
            return figuresPerPage.clone();
        }

        /** Equal when every component is, the per-page counts by content. */
        @Override
        public boolean equals(Object other) {
            return other instanceof ImageCensus that && truncated == that.truncated
                    && repeatedImages.equals(that.repeatedImages) && Arrays.equals(figuresPerPage, that.figuresPerPage);
        }

        @Override
        public int hashCode() {
            return Objects.hash(repeatedImages, Arrays.hashCode(figuresPerPage), truncated);
        }

        @Override
        public String toString() {
            return "ImageCensus[repeatedImages=" + repeatedImages + ", figuresPerPage="
                    + Arrays.toString(figuresPerPage) + ", truncated=" + truncated + "]";
        }

        /** Figures on pages {@code first..last}, those beyond the array counting 0. */
        public int figures(int first, int last) {
            int count = 0;
            for (int page = Math.max(1, first); page <= Math.min(last, figuresPerPage.length); page++) {
                count += figuresPerPage[page - 1];
            }
            return count;
        }
    }

    /**
     * Lists every image the document's first {@link ExtractionLimits#maxParts()}
     * pages draw — under the same bounds as {@link #manifest}, decoding none — and
     * hashes each image stream's raw bytes once, to find the images that recur
     * across the document (logos) and count each page's figures.
     *
     * @throws UnreadableDocumentException
     *             as {@link #manifest} does
     */
    public ImageCensus imageCensus(byte[] pdf, ExtractionLimits limits) {
        return imageCensus(pdf, limits, ImageLimits.defaults());
    }

    ImageCensus imageCensus(byte[] pdf, ExtractionLimits limits, ImageLimits imageLimits) {
        if (pdf == null) {
            throw new UnreadableDocumentException("This file could not be read as a PDF.");
        }
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        return guarded(pdf, bounds, true, (document, pageNumbers, deadline) -> {
            int pageCount = pageNumbers.size();
            int looked = Math.min(pageCount, bounds.maxParts());
            var collection = PdfImageCollector.collect(document, 1, looked, imageLimits, deadline);
            var census = new ImageFilters.Census();
            int count = 0;
            for (PdfImageCollector.Placement placement : collection.images()) {
                if (++count % OBJECTS_PER_DEADLINE_CHECK == 0) {
                    requireBefore(deadline);
                }
                census.add(placement);
            }
            List<String> repeated = census.repeated(looked);
            return new ImageCensus(repeated, census.figuresPerPage(pageCount, repeated),
                    collection.truncated() || looked < pageCount);
        });
    }

    /**
     * {@link #imageCensus(byte[], ExtractionLimits)} for a file on disk, read a
     * window of {@code windowPages} pages at a time under the same bounds as
     * {@link #manifest(Path, String, SplitConfig, ExtractionLimits, PdfWindowReader.Options, int)}:
     * the same census from the same bytes. The collector's caps and the census
     * carry from window to window as plain data, and no window is opened after a
     * cap has stopped the listing.
     *
     * @throws UnreadableDocumentException
     *             as the array overload does, and when a window or the read exceeds
     *             its bounds
     */
    public ImageCensus imageCensus(Path pdf, ExtractionLimits limits, PdfWindowReader.Options reading,
                                   int windowPages) {
        return imageCensus(pdf, limits, reading, windowPages, ImageLimits.defaults());
    }

    ImageCensus imageCensus(Path pdf, ExtractionLimits limits, PdfWindowReader.Options reading,
                            int windowPages, ImageLimits imageLimits) {
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        var reader = new PdfWindowReader(reading);
        int pageCount = prepare(pdf, bounds, reader, windowPages, true);
        int looked = Math.min(pageCount, bounds.maxParts());
        var census = new ImageFilters.Census();
        int maxDraws = imageLimits.maxImages();
        var listing = new Object() {
            int listed;
            long operators;
            boolean stopped;
            boolean truncated;
        };
        for (long first = 1; first <= looked && !listing.stopped; first += windowPages) {
            int last = (int) Math.min(looked, first + windowPages - 1);
            reader.withWindow(pdf, (int) first, last, (document, window) -> {
                // The draw cap is the read's, as one pass over all the pages would have
                // it: this window gets what earlier ones left of it. The collector reads
                // a limit of 0 as "the default", so an empty allowance asks for one
                // draw, and drops it.
                int remaining = maxDraws - listing.listed;
                // The operator allowance is the read's too: a hostile document must not
                // get a fresh 5,000,000 operators for every window. With none left and
                // pages still to read, the listing is cut, as one pass would cut it.
                long operatorsLeft = imageLimits.maxOperators() - listing.operators;
                if (operatorsLeft <= 0) {
                    listing.truncated = true;
                    listing.stopped = true;
                    return null;
                }
                var collection = PdfImageCollector.collect(document, window.firstPage(), window.lastPage(),
                        imageLimits.withMaxImages(Math.max(1, remaining)).withMaxOperators(operatorsLeft), window.deadline());
                listing.operators += collection.operators();
                if (remaining <= 0) {
                    if (collection.truncated() || !collection.images().isEmpty()) {
                        listing.truncated = true;
                        listing.stopped = true;
                    }
                    return null;
                }
                listing.listed += collection.images().size();
                if (collection.truncated()) {
                    listing.truncated = true;
                    listing.stopped = true;
                }
                int count = 0;
                for (PdfImageCollector.Placement placement : collection.images()) {
                    if (++count % OBJECTS_PER_DEADLINE_CHECK == 0) {
                        requireBefore(window.deadline());
                    }
                    census.add(placement);
                }
                // The window's document closes next: the census keeps nothing of it.
                census.endWindow();
                return null;
            });
        }
        List<String> repeated = census.repeated(looked);
        return new ImageCensus(repeated, census.figuresPerPage(pageCount, repeated),
                listing.truncated || looked < pageCount);
    }

    /**
     * The files a document embeds, as the manifest lists them.
     *
     * @param files
     *            annotation attachments by page, then the name tree's
     * @param truncated
     *            whether a cap stopped the listing, or only the first
     *            {@link ExtractionLimits#maxParts()} pages were looked at
     */
    public record EmbeddedFiles(List<EmbeddedFileInfo> files, boolean truncated) {

        public EmbeddedFiles {
            files = List.copyOf(files);
        }
    }

    /**
     * Lists the files the document embeds — {@code FileAttachment} annotations on
     * its first {@link ExtractionLimits#maxParts()} pages, then its
     * {@code EmbeddedFiles} name tree — under the same bounds as {@link #manifest},
     * reading only each file's first bytes to recognise its type
     * ({@link PdfEmbeddedFileCollector}). Nothing is extracted.
     *
     * @param maxEnumerated
     *            most files listed
     * @throws UnreadableDocumentException
     *             as {@link #manifest} does
     */
    public EmbeddedFiles embeddedFiles(byte[] pdf, ExtractionLimits limits, int maxEnumerated) {
        if (pdf == null) {
            throw new UnreadableDocumentException("This file could not be read as a PDF.");
        }
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        return guarded(pdf, bounds, true, (document, pageNumbers, deadline) -> {
            int pageCount = pageNumbers.size();
            int looked = Math.min(pageCount, bounds.maxParts());
            var listing = PdfEmbeddedFileCollector.collect(document, 1, looked, true, looked, maxEnumerated, deadline);
            return new EmbeddedFiles(PdfEmbeddedFileCollector.describe(listing.files(), deadline),
                    listing.truncated() || looked < pageCount);
        });
    }

    /**
     * What reading the document found: the sections to fit and the page estimates.
     */
    private record Structure(List<Section> sections, int[] tokens, SplitStrategy used, Set<String> warnings) {
    }

    /** Work on an opened, checked document. */
    @FunctionalInterface
    private interface DocumentWork<T> {
        T run(PDDocument document, Map<COSDictionary, Integer> pageNumbers, Instant deadline) throws IOException;
    }

    /**
     * The defences every read goes through, in order: the raw-byte scan, the decode
     * budget armed on this thread for the whole read and checked again however it
     * ended, the parser's scratch space capped, encryption refused, the page tree
     * walked ahead of PDFBox and its pages numbered.
     *
     * <p>
     * On a thread of {@link ExtractionPool#interactive()}: a chat turn waits for
     * it.
     *
     * @throws ExtractionBusyException
     *             when no thread came free in time
     */
    private static <T> T guarded(byte[] pdf, ExtractionLimits bounds, boolean preFilter, DocumentWork<T> work) {
        return ExtractionPool.interactive().runFor(ExtractionPool.currentUser(), () -> read(pdf, bounds, preFilter, work),
                bounds.maxDuration().plus(CALLBACKS), bounds.maxDuration().compareTo(MAX_WAIT) < 0 ? bounds.maxDuration() : MAX_WAIT);
    }

    /** How long a read waits for a thread. */
    private static final Duration MAX_WAIT = Duration.ofSeconds(30);

    /**
     * What a read may take past its own limit before it is given up: storing the
     * figures of a page is part of it.
     */
    private static final Duration CALLBACKS = Duration.ofMinutes(1);

    private static <T> T read(byte[] pdf, ExtractionLimits bounds, boolean preFilter, DocumentWork<T> work) {
        Instant deadline = Instant.now().plus(bounds.maxDuration());
        if (preFilter) {
            PdfStreamBudget.requireWithin(pdf, bounds.maxUncompressedBytes(), deadline);
        }
        T result;
        try (var budget = PdfDecodeBudget.open(bounds.maxDecodedBytes(), deadline)) {
            try {
                result = open(pdf, bounds, deadline, work);
            } catch (StackOverflowError e) {
                // Last resort, for the one recursion this code cannot walk ahead of: the
                // parser's own page-tree check while it rebuilds a broken cross-reference
                // table. The overflow has unwound by here; nothing is left half-built.
                throw new UnreadableDocumentException("This PDF's structure is nested too deeply to be read.");
            } catch (UnreadableDocumentException e) {
                if (budget.exceeded()) {
                    throw tooMuchToDecode(budget);
                }
                throw e;
            }
            if (budget.exceeded()) {
                throw tooMuchToDecode(budget);
            }
        }
        return result;
    }

    private static TooMuchToDecodeException tooMuchToDecode(PdfDecodeBudget.Budget budget) {
        return new TooMuchToDecodeException("This PDF expands to more than " + budget.max() / (1024 * 1024)
                + " MB while it is read, which is more than one document may take. If the file is genuine, "
                + "split it, or save a copy without embedded attachments.");
    }

    private static <T> T open(byte[] pdf, ExtractionLimits limits, Instant deadline, DocumentWork<T> work) {
        // Through the bounded loader, as the text and attachment extractors open a
        // PDF: a file of a few hundred bytes may declare billions of cross-reference
        // entries, and PDFBox would store every one of them.
        try (PDDocument document = BoundedPdfLoader.load(pdf,
                MemoryUsageSetting.setupMainMemoryOnly(limits.maxUncompressedBytes()).streamCache)) {
            if (document.isEncrypted()) {
                throw new UnreadableDocumentException(PdfWindowReader.PROTECTED);
            }
            requireReadablePageTree(document, deadline);
            Map<COSDictionary, Integer> pageNumbers = numberPages(document, deadline);
            if (pageNumbers.isEmpty()) {
                throw new UnreadableDocumentException("This PDF has no pages.");
            }
            T result = work.run(document, pageNumbers, deadline);
            // PDFBox swallows a cap refusal raised in a few places while it reads: the
            // result is not returned as if the file were whole.
            BoundedPdfLoader.requireWithinCap(document);
            // The periodic checks stop work early; this one stops a read the deadline
            // (or an interrupt) overtook in its last step from returning a result.
            requireBefore(deadline);
            // PDFBox swallows a refusal raised inside a few of its own catch-alls.
            BoundedPdfLoader.requireWithinCap(document);
            return result;
        } catch (InvalidPasswordException e) {
            throw new UnreadableDocumentException("This PDF is encrypted. Upload a copy without a password.", e);
        } catch (UnreadableDocumentException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new UnreadableDocumentException("This file could not be read as a PDF.", e);
        }
    }

    /**
     * Whether the page scan looks for headings: PAGES and OUTLINE never cut at
     * headings, so the scan does not look for them.
     */
    private static boolean findHeadings(SplitConfig split) {
        SplitStrategy wanted = split.strategy();
        return wanted == SplitStrategy.AUTO || wanted == SplitStrategy.HEADINGS;
    }

    /**
     * The outline's sections, read only when the cut needs them; warnings go into
     * the set given.
     */
    @FunctionalInterface
    private interface OutlineSource {
        List<Section> sections(Set<String> warnings);
    }

    /**
     * Decides the cut from a finished scan. Pure but for {@code outline}, which is
     * asked only when the strategy and the scan call for the outline.
     *
     * @param warnings
     *            the scan's warnings; the cut's are added
     */
    private static Structure structure(PageScan scan, int pageCount, SplitConfig split, ExtractionLimits limits,
                                       Set<String> warnings, OutlineSource outline) {
        SplitStrategy wanted = split.strategy();
        List<Section> sections = null;
        SplitStrategy used = SplitStrategy.PAGES;
        if (wanted == SplitStrategy.AUTO && hasNoText(scan.tokens())) {
            warnings.add(noTextWarning(Math.min(pageCount, limits.maxParts()), pageCount));
        } else if (wanted != SplitStrategy.PAGES) {
            if (wanted != SplitStrategy.HEADINGS) {
                sections = outline.sections(warnings);
                used = sections == null ? used : SplitStrategy.OUTLINE;
            }
            if (sections == null && wanted != SplitStrategy.OUTLINE) {
                sections = headingSections(scan.headings(), pageCount);
                if (sections != null) {
                    used = SplitStrategy.HEADINGS;
                    if (scan.headingsTruncated()) {
                        warnings.add(WARNING_HEADINGS_TRUNCATED);
                    }
                }
            }
            if (sections == null) {
                warnings.add(switch (wanted) {
                    case OUTLINE -> WARNING_NO_OUTLINE;
                    case HEADINGS -> WARNING_NO_HEADINGS;
                    default -> WARNING_NO_OUTLINE_OR_HEADINGS;
                });
            } else if (wanted == SplitStrategy.AUTO && used == SplitStrategy.HEADINGS) {
                warnings.add(WARNING_CUT_BY_HEADINGS);
            }
        }
        if (!scan.columnPages().isEmpty()) {
            warnings.add(multiColumnWarning(scan.columnPages()));
        }
        if (sections == null) {
            sections = pageWindows(pageCount, split.pagesPerUnit());
        }
        return new Structure(sections, scan.tokens(), used, warnings);
    }

    /**
     * Each page's dictionary to its 1-based number, by identity: the pages as the
     * page tree really holds them, whatever its {@code /Count} claims, in the order
     * the text engine counts them.
     *
     * @throws UnreadableDocumentException
     *             when the tree lists one page twice: the text engine would count
     *             it twice, and a page number here would name a different page
     *             there
     */
    private static Map<COSDictionary, Integer> numberPages(PDDocument document, Instant deadline) {
        Map<COSDictionary, Integer> numbers = new IdentityHashMap<>();
        int position = 0;
        for (PDPage page : document.getPages()) {
            if (position++ % OBJECTS_PER_DEADLINE_CHECK == 0) {
                requireBefore(deadline);
            }
            if (numbers.putIfAbsent(page.getCOSObject(), position) != null) {
                throw new UnreadableDocumentException("This PDF lists the same page more than once in its page "
                        + "tree, so its pages cannot be numbered reliably.");
            }
        }
        return numbers;
    }

    /**
     * Walks the page tree exactly as PDFBox's page iterator ({@code PDPageTree}'s
     * {@code enqueueKids}) will: depth first in kid order, a node with
     * {@code /Kids} or of type {@code /Pages} a branch, a kid skipped when it is a
     * branch-with-kids already entered, a {@code null} kid counted as the empty
     * page PDFBox makes of it. The iterator recurses where this keeps a stack of
     * positions, so the stack's height is the recursion it would need.
     *
     * @throws UnreadableDocumentException
     *             when that recursion would be deeper than
     *             {@link #MAX_PAGE_TREE_DEPTH}, or the tree holds more than
     *             {@link #MAX_PAGES} pages — before the iterator runs on it
     */
    static void requireReadablePageTree(PDDocument document, Instant deadline) {
        requireReadablePageTree(document, deadline, MAX_PAGES);
    }

    /**
     * The same, refusing more than {@code maxPages} pages (at most
     * {@link #MAX_PAGES}).
     */
    static void requireReadablePageTree(PDDocument document, Instant deadline, int maxPages) {
        int pageCap = Math.min(maxPages, MAX_PAGES);
        COSDictionary root = document.getDocumentCatalog().getCOSObject().getCOSDictionary(COSName.PAGES);
        if (root == null || !isBranch(root)) {
            return;
        }
        final class Position {
            final COSArray kids;
            int next;

            Position(COSDictionary branch) {
                COSArray array = branch.getCOSArray(COSName.KIDS);
                this.kids = array == null ? new COSArray() : array;
            }
        }
        Set<COSDictionary> entered = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Position> stack = new ArrayDeque<>();
        stack.push(new Position(root));
        long pages = 0;
        long steps = 0;
        while (!stack.isEmpty()) {
            Position position = stack.peek();
            if (position.next >= position.kids.size()) {
                stack.pop();
                continue;
            }
            if (++steps % OBJECTS_PER_DEADLINE_CHECK == 0) {
                requireBefore(deadline);
            }
            // Every entry costs PDFBox's iterator the same step (and a WARN for one that
            // is no dictionary), outside any deadline; a /Kids array shared by many
            // branches multiplies them beyond the file's size.
            if (steps > MAX_PAGE_TREE_ENTRIES) {
                throw new UnreadableDocumentException("This PDF's page tree has more than " + MAX_PAGE_TREE_ENTRIES
                        + " entries, which is more than one document may have.");
            }
            COSBase kid = position.kids.getObject(position.next++);
            if (kid instanceof COSDictionary dictionary && isBranch(dictionary)) {
                if (dictionary.containsKey(COSName.KIDS) && !entered.add(dictionary)) {
                    continue;
                }
                if (stack.size() >= MAX_PAGE_TREE_DEPTH) {
                    throw new UnreadableDocumentException("This PDF's page tree is nested more than "
                            + MAX_PAGE_TREE_DEPTH + " levels deep, which no genuine document needs.");
                }
                stack.push(new Position(dictionary));
            } else if ((kid == null || kid instanceof COSDictionary) && ++pages > pageCap) {
                throw new UnreadableDocumentException("This PDF has more than " + pageCap
                        + " pages, which is more than one document may have.");
            }
        }
    }

    private static boolean isBranch(COSDictionary node) {
        return COSName.PAGES.equals(node.getCOSName(COSName.TYPE)) || node.containsKey(COSName.KIDS);
    }

    /**
     * A heading as the page scan found it: its page, cleaned text and font size.
     * Plain data, so a window's headings can be stored and the cut decided later
     * ({@link #assemble}).
     */
    public record Heading(int page, String title, float fontSize) {
    }

    /**
     * One pass over the measured pages: the estimate for every page, the headings
     * in reading order, and the pages whose text stands in columns.
     */
    private record PageScan(int[] tokens, List<Heading> headings, boolean headingsTruncated,
            List<Integer> columnPages) {
    }

    /**
     * Characters laid out per page, divided by four, and — from the same layout
     * pass — each page's columns and, when {@code findHeadings}, its headings.
     * Bounded as text extraction is: the page's content charged to the decode
     * budget, its glyphs capped at {@link ExtractionLimits#maxCharacters()}, the
     * deadline checked. Only one page's lines are held at a time.
     *
     * <p>
     * Pages are scanned in order, all at once from one open document or a window at
     * a time from several; the result is the same. Holds plain data only, so it
     * outlives the documents it scanned.
     */
    private static final class PageScanner {
        private final int[] tokens;
        private final boolean findHeadings;
        private final List<Heading> headings = new ArrayList<>();
        private final List<Integer> columnPages = new ArrayList<>();
        private boolean headingsTruncated;
        private long total;
        private int scannedTo;
        /** Each ended page's text blocks, when {@code keepBlocks}; else null. */
        private final List<Block> blocks;

        /**
         * @param findHeadings
         *            whether to look for headings; PAGES and OUTLINE never cut at them
         */
        PageScanner(int pageCount, boolean findHeadings) {
            this(pageCount, findHeadings, 0, false);
        }

        /**
         * A scanner that starts after page {@code startAfter} — one window of a
         * document scanned on its own ({@link #window}) — and, when {@code keepBlocks},
         * keeps each page's text as the blocks a read of it gives.
         */
        PageScanner(int pageCount, boolean findHeadings, int startAfter, boolean keepBlocks) {
            this.tokens = new int[pageCount];
            this.findHeadings = findHeadings;
            this.scannedTo = startAfter;
            this.blocks = keepBlocks ? new ArrayList<>() : null;
        }

        /**
         * How many pages are measured: the first {@link ExtractionLimits#maxParts()}.
         */
        int measured(ExtractionLimits limits) {
            return Math.min(tokens.length, limits.maxParts());
        }

        /** Scans pages {@code from..to}, which must follow the pages scanned so far. */
        void scan(PDDocument document, int from, int to, ExtractionLimits limits, Instant deadline)
                throws IOException {
            if (from != scannedTo + 1 || to > tokens.length) {
                throw new IllegalStateException("Pages " + from + ".." + to + " do not follow page " + scannedTo);
            }
            requireBefore(deadline);
            var stripper = new BoundedTextStripper(deadline);
            List<Line> lines = new ArrayList<>();
            stripper.setLineListener((page, text, x, xEnd, top, fontSize, segments) -> lines
                    .add(new Line(text, x, xEnd, top, fontSize, segments)));
            // One pass over the page tree for these pages, each with its own glyph
            // allowance (the stripper checks the deadline at every page and operator). A
            // page's lines are read as it ends and then dropped.
            stripper.readPages(document, from, to, new BoundedTextStripper.PageVisitor() {
                @Override
                public long allowance() {
                    return limits.maxCharacters();
                }

                @Override
                public boolean ended(int page, String text, boolean cut) {
                    endPage(page, text, lines);
                    if (cut && blocks != null) {
                        blocks.add(endNote(blocks, page, NOTE_PAGE_CLIPPED + ": the page is longer than one read may take.]"));
                    }
                    lines.clear();
                    return true;
                }
            });
            // PDFBox skips a page without a content stream: it is not ended, and keeps
            // its estimate of zero, but it was scanned.
            scannedTo = to;
        }

        private void endPage(int page, String text, List<Line> lines) {
            if (blocks != null) {
                blocks.addAll(pageBlocks(page, lines, null));
            }
            tokens[page - 1] = (text.strip().length() + 3) / 4;
            total += tokens[page - 1];
            float bodySize = PageLayout.bodySize(lines);
            if (PageLayout.multiColumn(lines, bodySize)) {
                columnPages.add(page);
            }
            List<Line> candidates = findHeadings ? PageLayout.readingOrder(lines) : List.of();
            Set<Line> standing = PageLayout.headings(candidates, bodySize);
            for (Line line : candidates) {
                if (headingsTruncated || !standing.contains(line)) {
                    continue;
                }
                String title = cleanTitle(line.text());
                if (title == null) {
                    continue;
                }
                if (headings.size() >= MAX_HEADINGS) {
                    headingsTruncated = true;
                    continue;
                }
                headings.add(new Heading(page, title, line.fontSize()));
            }
        }

        /**
         * The scan, with the pages past the measured ones given the average of those,
         * and a warning saying so.
         */
        PageScan finish(ExtractionLimits limits, Set<String> warnings) {
            int pageCount = tokens.length;
            int measured = measured(limits);
            if (scannedTo != measured) {
                throw new IllegalStateException("Scanned " + scannedTo + " of " + measured + " pages");
            }
            if (measured < pageCount) {
                int average = (int) Math.round((double) total / measured);
                for (int page = measured + 1; page <= pageCount; page++) {
                    tokens[page - 1] = average;
                }
                warnings.add("Only the first " + measured + " of " + pageCount + " pages were measured; the "
                        + "estimates for the rest are the average of those.");
            }
            return new PageScan(tokens, List.copyOf(headings), headingsTruncated, List.copyOf(columnPages));
        }
    }

    /**
     * The chapters the headings make, placed as outline entries are, or null when
     * no level of them is found on two or more pages.
     */
    private static List<Section> headingSections(List<Heading> headings, int pageCount) {
        // Levels, largest size first; a level holds the sizes within 5 % of its own
        // largest.
        List<Float> sizes = headings.stream().map(Heading::fontSize).distinct()
                .sorted(Comparator.reverseOrder()).toList();
        List<Float> levels = new ArrayList<>();
        for (float size : sizes) {
            if (levels.isEmpty() || size < levels.getLast() * SAME_LEVEL) {
                levels.add(size);
            }
        }
        // Each heading's level once, and per level whether its headings stand on two
        // or more pages: linear in the headings, whatever the number of sizes.
        int[] levelOf = new int[headings.size()];
        int[] firstPage = new int[levels.size()];
        boolean[] onTwoPages = new boolean[levels.size()];
        for (int i = 0; i < headings.size(); i++) {
            Heading heading = headings.get(i);
            int level = levelOf(heading, levels);
            levelOf[i] = level;
            if (firstPage[level] == 0) {
                firstPage[level] = heading.page();
            } else if (firstPage[level] != heading.page()) {
                onTwoPages[level] = true;
            }
        }
        int chapterLevel = -1;
        for (int level = 0; level < levels.size() && chapterLevel < 0; level++) {
            if (onTwoPages[level]) {
                chapterLevel = level;
            }
        }
        if (chapterLevel < 0) {
            return null;
        }
        List<Entry> chapters = new ArrayList<>();
        String firstOnPage = null;
        // Whether the last chapter stands for several that start on one page, and the
        // first part of it on each page: the parts of such a chapter are joined the
        // same way, or placing would keep one of a page and drop the others.
        boolean severalChapters = false;
        Map<Integer, String> firstPartOnPage = new HashMap<>();
        for (int i = 0; i < headings.size(); i++) {
            Heading heading = headings.get(i);
            int level = levelOf[i];
            if (level == chapterLevel && !chapters.isEmpty() && chapters.getLast().page == heading.page()) {
                // Chapters starting on one page are one unit, titled as the budget
                // fitter joins titles (the first and the last, "A – C"), with the parts
                // of all: placing keeps one entry per page and would drop the later
                // ones with their parts.
                Entry merged = new Entry(mergedTitle(firstOnPage, heading.title()), heading.page());
                for (Entry part : chapters.getLast().children) {
                    addPart(merged.children, part, firstPartOnPage, true);
                }
                chapters.set(chapters.size() - 1, merged);
                severalChapters = true;
            } else if (level == chapterLevel) {
                chapters.add(new Entry(heading.title(), heading.page()));
                firstOnPage = heading.title();
                severalChapters = false;
                firstPartOnPage.clear();
            } else if (level == chapterLevel + 1 && !chapters.isEmpty()) {
                addPart(chapters.getLast().children, new Entry(heading.title(), heading.page()), firstPartOnPage, severalChapters);
            }
        }
        return OutlineReader.place(chapters, 1, pageCount, true);
    }

    /**
     * Adds a part to its chapter. In a chapter that stands for several
     * ({@code join}), a part starting on the page the one before it starts on is
     * joined with it into one entry, titled like the chapters themselves
     * ({@link #mergedTitle}); parts on different pages stay separate.
     */
    private static void addPart(List<Entry> parts, Entry part, Map<Integer, String> firstPartOnPage, boolean join) {
        String first = firstPartOnPage.putIfAbsent(part.page, part.title);
        if (join && first != null && !parts.isEmpty() && parts.getLast().page == part.page) {
            parts.set(parts.size() - 1, new Entry(mergedTitle(first, part.title), part.page));
        } else {
            parts.add(part);
        }
    }

    /** Longest title of a unit merged from several chapters, in code points. */
    static final int MAX_MERGED_TITLE_CODE_POINTS = 200;

    /**
     * The title of the chapters that start on one page: the first joined with the
     * last, however many stand between them, and no more than
     * {@value #MAX_MERGED_TITLE_CODE_POINTS} code points, the last an ellipsis when
     * it was cut — the length {@link UnitBudgetFitter} shows.
     */
    static String mergedTitle(String first, String last) {
        String title = first.equals(last) ? first : first + " – " + last;
        if (title.codePointCount(0, title.length()) <= MAX_MERGED_TITLE_CODE_POINTS) {
            return title;
        }
        return title.substring(0, title.offsetByCodePoints(0, MAX_MERGED_TITLE_CODE_POINTS - 1)) + "…";
    }

    private static int levelOf(Heading heading, List<Float> levels) {
        for (int level = 0; level < levels.size(); level++) {
            if (heading.fontSize() >= levels.get(level) * SAME_LEVEL) {
                return level;
            }
        }
        return levels.size() - 1;
    }

    /**
     * One unit's blocks, read page by page in order — from one open document or a
     * window at a time from several, with the same result: the character allowance,
     * the notes and what the unit's images have taken (draws, decode allowance, the
     * outcome of each image stream) carry across windows. Holds plain data only.
     */
    private static final class BlockRead {
        private final DocumentUnit unit;
        private final BlockOptions options;
        private final ExtractionLimits limits;
        private final ImageNormalizer normalizer;
        private final int last;
        private final List<Block> blocks = new ArrayList<>();
        private long characters;
        private int read;
        private boolean cut;
        private boolean stopped;
        private boolean imagesTruncated;
        /** The unit's image caps, spent across all of its windows. */
        private final UnitImages.Allowance imageAllowance;
        private final int pageCount;
        /** What the unit's audio has used of the decode allowance, across windows. */
        private final PdfEmbeddedFileCollector.Allowance audioAllowance;
        /** Embedded files looked at so far, across windows. */
        private int filesEnumerated;
        /** The window's audio blocks by page, merged when the page ends. */
        private final Map<Integer, List<Block>> pageAudio = new HashMap<>();
        /** The name tree's audio, which trails a unit that starts on page 1. */
        private final List<Block> trailingAudio = new ArrayList<>();
        private boolean filesTruncated;
        /** What to render, or null: never set for a read that cannot render. */
        private final BlockOptions.Renders renders;
        /** The renders this read asked for, in reading order. */
        private final List<PdfPageRenderer.Request> pending = new ArrayList<>();
        /** Renderings asked for of pages never tried before. */
        private int untried;
        /** The open document and the window's regions, while a window is read. */
        private PDDocument document;
        /** When the window being read must be done. */
        private Instant windowEnd;
        private Map<Integer, RuledRegionFinder.PageRegions> regions = Map.of();
        /** The unit's tables, or null when tables are not detected. */
        private final PageTables tables;

        /**
         * @throws UnreadableDocumentException
         *             when the unit runs past the document's last page
         */
        BlockRead(DocumentUnit unit, int pageCount, BlockOptions options, ExtractionLimits limits, ImageNormalizer normalizer,
                boolean canRender) {
            if (unit.lastPage() > pageCount) {
                throw new UnreadableDocumentException("This part runs to page " + unit.lastPage() + ", but the PDF "
                        + "has " + pageCount + (pageCount == 1 ? " page" : " pages") + ": it belongs to another file.");
            }
            this.unit = unit;
            this.options = options;
            this.limits = limits;
            this.normalizer = normalizer;
            this.last = (int) Math.min(unit.lastPage(), (long) unit.firstPage() + limits.maxParts() - 1);
            this.read = unit.firstPage() - 1;
            // One decode allowance for the unit's images, the whole read's, however
            // many windows it is read in.
            this.imageAllowance = new UnitImages.Allowance(limits.maxDecodedBytes());
            this.pageCount = pageCount;
            this.audioAllowance = new PdfEmbeddedFileCollector.Allowance(limits.maxDecodedBytes());
            this.renders = canRender && options.renders() != null && options.renders().any() ? options.renders() : null;
            this.tables = options.tables() != null ? new PageTables(options.tables()) : null;
        }

        /** The last page that may be read: the unit's, or the page cap's. */
        int last() {
            return last;
        }

        /**
         * Whether the character allowance stopped the read: no page after it is read.
         */
        boolean stopped() {
            return stopped;
        }

        /** Reads pages {@code from..to}, which must follow the pages read so far. */
        void pages(PDDocument document, int from, int to, Instant deadline) throws IOException {
            this.windowEnd = deadline;
            if (stopped) {
                return;
            }
            if (from != read + 1 || to > last) {
                throw new IllegalStateException("Pages " + from + ".." + to + " do not follow page " + read);
            }
            // The window's images are listed once, and each page's blocks are merged with
            // its images when the page ends: a caption needs the page's lines.
            UnitImages images = options.images() == null
                    ? null
                    : new UnitImages(document, from, to, options.images(), deadline, normalizer, imageAllowance);
            int windowStart = blocks.size();
            this.document = document;
            boolean regionsForRenders = renders != null
                    && (renders.tableRegions() || renders.pages().includes(BlockOptions.Pages.VECTOR));
            this.regions = regionsForRenders || tables != null ? RuledRegionFinder.find(document, from, to, deadline) : Map.of();
            var stripper = new BoundedTextStripper(deadline);
            List<Line> lines = new ArrayList<>();
            stripper.setLineListener((page, text, x, xEnd, top, fontSize, segments) -> lines
                    .add(new Line(text, x, xEnd, top, fontSize, segments)));
            if (tables != null) {
                stripper.setGlyphListener((page, text, x, right, top, bottom) -> tables.glyph(text, x, right, top, bottom));
            }
            // One pass over the page tree for these pages, as for the manifest: each
            // page's allowance is what the unit has left of the character cap, plus
            // slack for the whitespace the blocks drop.
            stripper.readPages(document, from, to, new BoundedTextStripper.PageVisitor() {
                @Override
                public long allowance() {
                    return limits.maxCharacters() - characters + GLYPH_SLACK;
                }

                @Override
                public boolean ended(int page, String text, boolean pageCut) {
                    boolean more = endPage(page, lines, pageCut, images);
                    lines.clear();
                    return more;
                }
            });
            // PDFBox skips a page without a content stream, so it is never ended; read
            // to the window's end unless the allowance stopped the read on a page.
            if (!stopped) {
                read = to;
            }
            // Audio after the text: what the text needs of the decode budget comes first,
            // and audio takes only what is left, so it can never make the document
            // unreadable. Only the pages read.
            if (options.audio() != null) {
                takeAudio(document, from, read, deadline);
                mergeAudio(windowStart, from, read);
            }
            if (images != null && images.truncated()) {
                imagesTruncated = true;
            }
            this.document = null;
            this.regions = Map.of();
        }

        /**
         * Takes the audio files of pages {@code from..to} — and, in the last window of
         * a unit starting on page 1, the name tree's — after the pages' text: each
         * page's are merged into its blocks in reading order, the name tree's go at the
         * end of the unit.
         */
        private void takeAudio(PDDocument document, int from, int to, Instant deadline) throws IOException {
            BlockOptions.Audio audio = options.audio();
            // The name tree's files trail the unit, so they are taken in its last window:
            // the same order as one read of the whole unit, whatever the windows.
            boolean nameTree = unit.firstPage() == 1 && (stopped || read >= last);
            // With nothing left the collector still runs, so a window that has files past
            // the allowance is reported as truncated rather than passed over silently.
            int left = Math.max(0, audio.maxEnumerated() - filesEnumerated);
            var listing = PdfEmbeddedFileCollector.collect(document, from, to, nameTree,
                    Math.min(pageCount, limits.maxParts()), left, deadline);
            filesEnumerated += listing.files().size();
            filesTruncated |= listing.truncated();
            for (Block block : PdfEmbeddedFileCollector.takeAudio(listing.files(), audio, audioAllowance,
                    limits.maxUncompressedBytes(), to, deadline)) {
                if (block instanceof AudioBlock taken && taken.y() == Float.MAX_VALUE
                        || block instanceof TextBlock note && note.y() == Float.MAX_VALUE) {
                    trailingAudio.add(block);
                } else {
                    pageAudio.computeIfAbsent(block.page(), page -> new ArrayList<>()).add(block);
                }
            }
        }

        /**
         * Merges each page's audio into the blocks this window added, from
         * {@code windowStart}, page by page in reading order; a page without blocks of
         * its own (no content stream) gets its audio alone.
         */
        private void mergeAudio(int windowStart, int from, int to) {
            if (pageAudio.isEmpty()) {
                return;
            }
            List<Block> window = new ArrayList<>(blocks.subList(windowStart, blocks.size()));
            blocks.subList(windowStart, blocks.size()).clear();
            Map<Integer, List<Block>> byPage = new LinkedHashMap<>();
            for (Block block : window) {
                byPage.computeIfAbsent(block.page(), page -> new ArrayList<>()).add(block);
            }
            for (int page = from; page <= to; page++) {
                List<Block> text = byPage.remove(page);
                List<Block> audio = pageAudio.remove(page);
                if (audio == null) {
                    blocks.addAll(text == null ? List.of() : text);
                } else {
                    blocks.addAll(UnitImages.merge(text == null ? List.of() : text, audio));
                }
            }
            // Blocks of any other page keep their place after the window's pages.
            byPage.values().forEach(blocks::addAll);
            pageAudio.clear();
        }

        /**
         * Takes the unit's pages from blocks stored by a document job: page by page, as
         * {@link #pages} would read them, under the same allowance.
         */
        void stored(List<Block> stored) {
            int page = unit.firstPage();
            int i = 0;
            while (i < stored.size() && stored.get(i).page() < page) {
                i++;
            }
            for (; page <= last; page++) {
                List<Block> pageBlocks = new ArrayList<>();
                while (i < stored.size() && stored.get(i).page() == page) {
                    pageBlocks.add(stored.get(i++));
                }
                long allowance = limits.maxCharacters() - characters;
                long pageCharacters = pageBlocks.stream().mapToLong(PdfStructureExtractor::textLength).sum();
                if (pageCharacters > allowance + GLYPH_SLACK) {
                    pageBlocks = cutTo(pageBlocks, allowance);
                    take(page, pageBlocks);
                    cut = true;
                    stopped = true;
                    return;
                }
                if (!take(page, pageBlocks)) {
                    return;
                }
            }
            read = last;
        }

        /** Says of each page that was left out, among those read, that it was. */
        void name(Map<Integer, Long> leftOut, long budget) {
            for (var left : leftOut.entrySet()) {
                int page = left.getKey();
                if (page <= read) {
                    int at = 0;
                    while (at < blocks.size() && blocks.get(at).page() < page) {
                        at++;
                    }
                    blocks.add(at, new NoteBlock(page, 0f, 0, "[Page " + page + " " + PAGE_TOO_LARGE
                            + (left.getValue() <= budget ? " " + PAGE_ALONE : "") + "]"));
                }
            }
        }

        private boolean take(int page, List<Block> pageBlocks) {
            for (Block block : pageBlocks) {
                characters += textLength(block);
            }
            blocks.addAll(pageBlocks);
            read = page;
            if (characters >= limits.maxCharacters()) {
                cut = cut || page < unit.lastPage();
                stopped = true;
                return false;
            }
            return true;
        }

        /** A page's blocks up to {@code allowance} characters, the last one cut. */
        private static List<Block> cutTo(List<Block> pageBlocks, long allowance) {
            List<Block> kept = new ArrayList<>();
            long left = Math.max(0, allowance);
            for (Block block : pageBlocks) {
                if (left <= 0) {
                    break;
                }
                if (block instanceof TextBlock textBlock) {
                    String text = textBlock.text().length() > left ? textBlock.text().substring(0, (int) left) : textBlock.text();
                    kept.add(new TextBlock(block.page(), block.y(), block.order(), text, textBlock.heading()));
                    left -= text.length();
                } else if (block instanceof NoteBlock note) {
                    String text = note.text().length() > left ? note.text().substring(0, (int) left) : note.text();
                    kept.add(new NoteBlock(block.page(), block.y(), block.order(), text));
                    left -= text.length();
                }
            }
            return kept;
        }

        /** Takes one page's blocks; false once the character allowance is spent. */
        private boolean endPage(int page, List<Line> lines, boolean pageCut, UnitImages images) {
            // Only a top-level unit gets the mid-page note: the first part of a chapter
            // starts where its chapter starts, above its own heading, and this read
            // cannot see the chapter's title to say so.
            String noteTitle = page == unit.firstPage() && unit.parentId() == null ? unit.title() : null;
            PageTables.Result found = tables == null ? PageTables.Result.untouched(lines) : pageTables(page, lines);
            List<Block> pageBlocks = pageBlocks(page, found.textLines(), noteTitle);
            for (Block block : pageBlocks) {
                characters += textLength(block);
            }
            for (TableBlock table : found.tables()) {
                characters += textLength(table);
            }
            if (found.joined() != null) {
                characters += found.joinedCharacters();
                replaceTable(found.joined());
            }
            // The page's images need its lines for their captions, so the lines are
            // cleared only after them. A page rendered whole takes none of its embedded
            // images: they are in the rendering.
            // A page the parser could not read has no text and draws as white paper: said,
            // rather than shown as if the document had a blank page there.
            boolean unreadable = lines.isEmpty() && PdfPageDamage.unreadable(document.getPage(page - 1), windowEnd);
            List<Block> rendered;
            if (unreadable) {
                rendered = List.of(new NoteBlock(page, 0f, 0, "[Page " + page + " " + PAGE_UNREADABLE + "]"));
            } else {
                rendered = renders == null ? List.of() : renderBlocks(page, lines, found);
            }
            boolean wholePage = !rendered.isEmpty() && rendered.getFirst() instanceof ImageBlock first
                    && first.origin() == ImageBlock.Origin.PAGE_RENDER;
            List<Block> extra = new ArrayList<>(rendered);
            extra.addAll(found.tables());
            if (images != null && !wholePage) {
                extra.addAll(images.page(page, lines));
            }
            blocks.addAll(extra.isEmpty() ? pageBlocks : UnitImages.merge(pageBlocks, extra));
            read = page;
            if (pageCut || characters >= limits.maxCharacters()) {
                cut = pageCut || page < unit.lastPage();
                stopped = true;
                return false;
            }
            return true;
        }

        /** The page's tables, from its glyphs, lines and ruled regions. */
        private PageTables.Result pageTables(int page, List<Line> lines) {
            PDPage pdPage = document.getPage(page - 1);
            PDRectangle crop = pdPage.getCropBox();
            return tables.page(page, lines, regions.get(page), crop.getWidth(), crop.getHeight(), pdPage.getRotation() % 360 != 0);
        }

        /** Puts a table joined with its continuation where its first part stands. */
        private void replaceTable(TableBlock joined) {
            for (int i = blocks.size() - 1; i >= 0; i--) {
                if (blocks.get(i) instanceof TableBlock table && table.tableId().equals(joined.tableId())) {
                    blocks.set(i, new TableBlock(table.page(), table.y(), table.order(), joined.tableId(), joined.rows(), joined.confidence(),
                            joined.firstPage(), joined.lastPage()));
                    return;
                }
            }
        }

        /**
         * The renderings one page gets, as blocks at their positions: an
         * {@link ImageBlock} for each one kept already or asked for (its size the one
         * it will be rendered at), a placeholder for each one past the cap or while
         * rendering is unavailable. A page rendered whole comes first. A ruled region
         * that became a sure table is left out under {@code LOW_CONFIDENCE}; an unruled
         * table that was not sure gets its region rendered.
         */
        private List<Block> renderBlocks(int page, List<Line> lines, PageTables.Result found) {
            PDPage pdPage = document.getPage(page - 1);
            // A scan: no text layer, and something drawn from an XObject (the scanned
            // image, or a form holding it). A blank page is no scan.
            boolean scanned = lines.isEmpty() && pdPage.getResources() != null
                    && pdPage.getResources().getXObjectNames().iterator().hasNext();
            boolean whole = renders.pages() == BlockOptions.Pages.ALWAYS
                    || (scanned && renders.pages().includes(BlockOptions.Pages.SCANNED));
            PDRectangle crop = pdPage.getCropBox();
            boolean rotated = pdPage.getRotation() % 180 != 0;
            boolean turned = pdPage.getRotation() % 360 != 0;
            List<Block> out = new ArrayList<>();
            if (whole) {
                float w = rotated ? crop.getHeight() : crop.getWidth();
                float h = rotated ? crop.getWidth() : crop.getHeight();
                out.add(render(page, null, "p-" + page, ImageBlock.Origin.PAGE_RENDER, w, h, 0f, null));
                return out;
            }
            var pageRegions = regions.getOrDefault(page, RuledRegionFinder.PageRegions.NONE);
            List<PdfPageRenderer.Region> wanted = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            if (renders.pages().includes(BlockOptions.Pages.VECTOR)) {
                for (int n = 0; n < pageRegions.figures().size(); n++) {
                    wanted.add(pageRegions.figures().get(n));
                    ids.add("f-" + page + "-" + (n + 1));
                }
            }
            if (renders.tableRegions()) {
                // With tables detected and LOW_CONFIDENCE asked for, a table that became a
                // grid needs no picture; one that did not still gets its rendering.
                boolean onlyUnsure = tables != null && options.tables().renderOnlyUnsure();
                int n = 0;
                for (; n < pageRegions.tables().size(); n++) {
                    if (onlyUnsure && found.sureRuled().contains(n)) {
                        continue;
                    }
                    wanted.add(pageRegions.tables().get(n));
                    ids.add("t-" + page + "-" + (n + 1));
                }
                for (PdfPageRenderer.Region region : found.unsure()) {
                    n++;
                    wanted.add(region);
                    ids.add("t-" + page + "-" + n);
                }
            }
            if (wanted.isEmpty()) {
                return out;
            }
            if (turned) {
                // A region is measured on the unrotated page; a turned page is rendered whole.
                float w = rotated ? crop.getHeight() : crop.getWidth();
                float h = rotated ? crop.getWidth() : crop.getHeight();
                out.add(render(page, null, "p-" + page, ImageBlock.Origin.PAGE_RENDER, w, h, 0f, null));
                return out;
            }
            for (int i = 0; i < wanted.size(); i++) {
                PdfPageRenderer.Region region = wanted.get(i);
                String caption = CaptionFinder.find(lines, region.x(), region.y(), region.width(), region.height());
                out.add(render(page, region, ids.get(i), ImageBlock.Origin.REGION_RENDER, region.width(), region.height(), region.y(),
                        caption));
            }
            return out;
        }

        /** One rendering's block: kept already, asked for, or a placeholder. */
        private Block render(int page, PdfPageRenderer.Region region, String imageId, ImageBlock.Origin origin, float widthPt,
                             float heightPt, float y, String caption) {
            PdfPageRenderer.Size size = PdfPageRenderer.size(widthPt, heightPt, renders.dpi(), renders.maxEdgePx(), renders.maxPixels());
            if (renders.sink().has(imageId, renders.dpi())) {
                return new ImageBlock(page, y, 0, imageId, size.width(), size.height(), caption, origin);
            }
            if (renders.limitReached() != null) {
                return renderPlaceholder(page, y, caption, origin, renders.limitReached());
            }
            String notNow = renders.sink().whyNotRendered(page);
            if (notNow != null) {
                return renderPlaceholder(page, y, caption, origin, notNow);
            }
            // A page tried before gets a slot only when those never tried leave one, which
            // is known at the end: pages that fail each time would else keep the others
            // from ever being drawn.
            if (renders.sink().renderTimeHad(page).isZero() && ++untried > renders.maxRenders()) {
                return renderPlaceholder(page, y, caption, origin, maxReached());
            }
            pending.add(new PdfPageRenderer.Request(page, region, imageId, origin, size));
            return new ImageBlock(page, y, 0, imageId, size.width(), size.height(), caption, origin);
        }

        private String maxReached() {
            return renders.maxReached() != null
                    ? renders.maxReached()
                    : "this read's limit of " + renders.maxRenders() + (renders.maxRenders() == 1 ? " rendering" : " renderings") + " was reached";
        }

        /**
         * Renders what the read asked for, on the render executor, and puts each
         * outcome where its block stands: the image kept by the sink, or a placeholder
         * saying why not. A page too slow to draw, or work the executor abandoned, is
         * told to the sink.
         */
        private void renderPending(byte[] pdf, PdfPageRenderer pageRenderer, List<Block> result) {
            ImageSink sink = renders.sink();
            // Pages never tried first, then those with the least time so far, then those
            // that failed, each in page order: a slow page costs a read only what the
            // others leave of it, and pages that fail each time cost it nothing.
            Map<Integer, Duration> had = new HashMap<>();
            Map<Integer, Boolean> failed = new HashMap<>();
            for (PdfPageRenderer.Request request : pending) {
                had.computeIfAbsent(request.page(), sink::renderTimeHad);
                failed.computeIfAbsent(request.page(), sink::renderFailedBefore);
            }
            pending.sort(Comparator.comparing((PdfPageRenderer.Request request) -> failed.get(request.page()))
                    .thenComparing(request -> had.get(request.page())));
            Map<String, String> failures = new HashMap<>();
            Map<String, int[]> sizes = new HashMap<>();
            List<PdfPageRenderer.Request> now = pending.subList(0, Math.min(pending.size(), renders.maxRenders()));
            for (PdfPageRenderer.Request later : pending.subList(now.size(), pending.size())) {
                failures.put(later.imageId(), maxReached());
            }
            // What reading the file took of the turn is no longer there to draw in.
            RenderTime time = renders.time().startingAt(Instant.now());
            String all = time.noTimeLeft() ? RENDER_NO_TIME : null;
            // Nothing to draw, nothing to open: an opening that ran out of time would be
            // recorded against the whole document.
            var outcome = all == null && !now.isEmpty() ? pageRenderer.render(pdf, now, time, limits, renders.maxPixels()) : null;
            if (outcome instanceof RenderExecutor.Done<PdfPageRenderer.Result> done && done.value() != null) {
                PdfPageRenderer.Cut cut = done.value().cut();
                boolean shortened = time.shortened(done.value().given());
                boolean wholeLimit = !shortened && cut != null && time.nearlyWhole(cut.had());
                for (PdfPageRenderer.Rendered one : done.value().images()) {
                    PdfPageRenderer.Request request = one.request();
                    if (one.failure() != null) {
                        String why = one.failure();
                        if (PdfPageRenderer.TOO_SLOW.equals(why) && !wholeLimit) {
                            why = shortened ? RENDER_NO_TIME : PdfPageRenderer.OUT_OF_TIME;
                        }
                        failures.put(request.imageId(), why);
                        continue;
                    }
                    ImageSink.Kept kept = sink.accept(new ExtractedImage(request.imageId(), request.page(), one.bytes(), one.mimeType(),
                            one.width(), one.height(), false, request.origin(), renders.dpi()));
                    if (kept == null || !kept.kept()) {
                        failures.put(request.imageId(),
                                kept == null || kept.reason() == null ? "it could not be stored" : kept.reason());
                    } else {
                        sizes.put(request.imageId(), new int[]{one.width(), one.height()});
                    }
                }
                done.value().failedPages().forEach(sink::renderFailed);
                if (cut != null && cut.page() == 0) {
                    all = notOpened(time, done.value().given());
                } else if (cut != null) {
                    sink.renderCut(cut.page(), cut.had(), cut.alone(), done.value().given());
                    // "Ask again" only where asking again brings something.
                    for (PdfPageRenderer.Rendered one : done.value().images()) {
                        String why = failures.get(one.request().imageId());
                        String notNow = PdfPageRenderer.OUT_OF_TIME.equals(why) || RENDER_NO_TIME.equals(why)
                                ? sink.whyNotRendered(one.request().page())
                                : null;
                        if (notNow != null) {
                            failures.put(one.request().imageId(), notNow);
                        }
                    }
                }
            } else if (outcome instanceof RenderExecutor.TimedOut<PdfPageRenderer.Result> late) {
                // Before any page: the document itself could not be opened in this time.
                all = notOpened(time, time.drawingAfter(late.waited()));
            } else if (outcome instanceof RenderExecutor.Failed<PdfPageRenderer.Result>) {
                all = PdfPageRenderer.COULD_NOT_RENDER;
            } else if (all == null) {
                // Busy, or started only once the caller had gone
                all = RENDER_BUSY;
            }
            for (PdfPageRenderer.Request request : now) {
                if (all != null) {
                    failures.put(request.imageId(), all);
                } else if (!sizes.containsKey(request.imageId()) && !failures.containsKey(request.imageId())) {
                    failures.put(request.imageId(), PdfPageRenderer.COULD_NOT_RENDER);
                }
            }
            for (int i = 0; i < result.size(); i++) {
                if (!(result.get(i) instanceof ImageBlock image) || image.origin() == ImageBlock.Origin.EMBEDDED) {
                    continue;
                }
                String why = failures.get(image.imageId());
                int[] size = sizes.get(image.imageId());
                if (why != null) {
                    TextBlock placeholder = (TextBlock) renderPlaceholder(image.page(), image.y(), image.caption(), image.origin(), why);
                    result.set(i, new TextBlock(image.page(), image.y(), image.order(), placeholder.text(), false));
                } else if (size != null) {
                    result.set(i, new ImageBlock(image.page(), image.y(), image.order(), image.imageId(), size[0], size[1], image.caption(),
                            image.origin()));
                }
            }
        }

        /** The document could not be opened in this time: what to say of its pages. */
        private String notOpened(RenderTime time, Duration given) {
            renders.sink().renderCut(0, given, true, given);
            return time.shortened(given) ? RENDER_NO_TIME : RENDER_TIMED_OUT;
        }

        /** The blocks read, with a note at the end when the read stopped early. */
        List<Block> finish(byte[] pdf, PdfPageRenderer pageRenderer) {
            List<Block> result = new ArrayList<>(blocks);
            if (!pending.isEmpty() && pdf != null && pageRenderer != null) {
                renderPending(pdf, pageRenderer, result);
            }
            int order = result.isEmpty() ? 0 : result.getLast().order() + 1;
            for (Block audio : trailingAudio) {
                result.add(UnitImages.withOrder(audio, order++));
            }
            if (filesTruncated) {
                result.add(endNote(result, read, "[This document embeds more files than are looked at in one read; "
                        + "audio files past that point are not included.]"));
            }
            if (cut) {
                result.add(endNote(result, read, NOTE_TEXT_CUT + ": it is longer than the "
                        + limits.maxCharacters() + " characters one read may take. Ask for fewer pages to read the "
                        + "rest.]"));
            } else if (read < unit.lastPage()) {
                result.add(endNote(result, read, NOTE_PAGES_CUT + (read - unit.firstPage() + 1) + " pages of "
                        + "this part were read; pages " + (read + 1) + "–" + unit.lastPage() + " are not included.]"));
            }
            if (imagesTruncated) {
                result.add(endNote(result, read, "[This part draws more images than are looked at in one read; "
                        + "images past that point are not included.]"));
            }
            return List.copyOf(result);
        }
    }

    /**
     * One unit's blocks read from one open document: the whole read in one window.
     */
    List<Block> readBlocks(PDDocument document, int pageCount, DocumentUnit unit, BlockOptions options,
                           ExtractionLimits limits, Instant deadline)
            throws IOException {
        var read = new BlockRead(unit, pageCount, options, limits, normalizer, false);
        read.pages(document, unit.firstPage(), read.last(), deadline);
        return read.finish(null, null);
    }

    /** What the note in place of a page says that is too much for the read. */
    static final String PAGE_TOO_LARGE = "is not included: what it draws expands to more data than one read of these pages may take. It "
            + "is not blank.";
    /** Added when a read of that page alone may do. */
    static final String PAGE_ALONE = "Asked for by itself, it may be readable.";

    /** What the note in place of a damaged page says of it. */
    static final String PAGE_UNREADABLE = "could not be read: its content is damaged in the file. It may not be blank.";

    /** Why no page of this read was rendered: it timed out. */
    static final String RENDER_TIMED_OUT = "rendering this document took too long, so its pages are not rendered again";

    /** Why a page of this read was not rendered: the turn had little time left. */
    public static final String RENDER_NO_TIME = "the time limit of this turn left no more time to draw it; ask again to see it";

    /** Why no page of this read was rendered: every render thread is taken. */
    static final String RENDER_BUSY = "the server is busy rendering other documents; ask again later";

    /**
     * A note where a rendering would stand, saying why it does not; it starts as an
     * embedded image's placeholder does, so a reader counts both alike.
     */
    static Block renderPlaceholder(int page, float y, String caption, ImageBlock.Origin origin, String why) {
        String what = origin == ImageBlock.Origin.PAGE_RENDER ? "the page, rendered" : "a rendered region";
        String text = "[Image on page " + page + " (" + what + (caption == null ? "" : ": " + caption) + ") not included: " + why
                + ".]";
        return new TextBlock(page, y, 0, text, false);
    }

    /** A note after every block read, on the last page read. */
    private static NoteBlock endNote(List<Block> blocks, int page, String text) {
        if (blocks.isEmpty() || blocks.getLast().page() != page) {
            return new NoteBlock(page, 0f, 0, text);
        }
        Block last = blocks.getLast();
        return new NoteBlock(page, last.y(), last.order() + 1, text);
    }

    /** The characters a block counts toward the character cap. */
    private static int textLength(Block block) {
        return switch (block) {
            case TextBlock text -> text.text().length();
            case NoteBlock note -> note.text().length();
            case TableBlock table -> (int) Math.min(Integer.MAX_VALUE, PageTables.charge(table.rows()));
            // Media count no characters: an audio file's name is not text of the page.
            case AudioBlock audio -> 0;
            default -> 0;
        };
    }

    /**
     * One page's lines as blocks in reading order: a heading alone, consecutive
     * body lines together, {@code order} counting up from 0. On a unit's first page
     * ({@code unitTitle} set), a note goes first when the unit's heading stands
     * below other text.
     */
    private static List<Block> pageBlocks(int page, List<Line> lines, String unitTitle) {
        float bodySize = PageLayout.bodySize(lines);
        List<TextBlock> blocks = new ArrayList<>();
        // Per block, how many rows of the page it covers: readingOrder gives the lines
        // of one row the same top.
        List<Integer> rows = new ArrayList<>();
        StringBuilder paragraph = null;
        float paragraphTop = 0f;
        int paragraphRows = 0;
        Line previous = null;
        List<Line> ordered = PageLayout.readingOrder(lines);
        Set<Line> headings = PageLayout.headings(ordered, bodySize);
        for (Line line : ordered) {
            String text = line.text().strip();
            if (text.isEmpty()) {
                continue;
            }
            if (headings.contains(line)) {
                if (paragraph != null) {
                    blocks.add(new TextBlock(page, paragraphTop, blocks.size(), paragraph.toString(), false));
                    rows.add(paragraphRows);
                    paragraph = null;
                }
                blocks.add(new TextBlock(page, line.top(), blocks.size(), text, true));
                rows.add(1);
                previous = null;
                continue;
            }
            if (paragraph != null && previous != null
                    && line.top() - previous.top() <= PARAGRAPH_LEADING * Math.max(previous.fontSize(), line.fontSize())) {
                paragraph.append('\n').append(text);
                if (line.top() != previous.top()) {
                    paragraphRows++;
                }
            } else {
                if (paragraph != null) {
                    blocks.add(new TextBlock(page, paragraphTop, blocks.size(), paragraph.toString(), false));
                    rows.add(paragraphRows);
                }
                paragraph = new StringBuilder(text);
                paragraphTop = line.top();
                paragraphRows = 1;
            }
            previous = line;
        }
        if (paragraph != null) {
            blocks.add(new TextBlock(page, paragraphTop, blocks.size(), paragraph.toString(), false));
            rows.add(paragraphRows);
        }
        List<Block> result = new ArrayList<>(blocks);
        if (blocks.isEmpty()) {
            return result;
        }
        // Notes go before the page's first block, the column note first.
        TextBlock first = blocks.getFirst();
        // Page 1 has no part before it: text above the first heading there is the
        // unit's own.
        String midPage = unitTitle == null || page == 1 ? null : midPageNote(page, blocks, rows, unitTitle);
        boolean columns = PageLayout.multiColumn(lines, bodySize);
        if (midPage != null) {
            result.addFirst(new NoteBlock(page, first.y(), first.order() - 1, midPage));
        }
        if (columns) {
            result.addFirst(new NoteBlock(page, first.y(), first.order() - (midPage != null ? 2 : 1), "[Page " + page
                    + " has text in columns; it is read top to bottom across them, so their lines alternate.]"));
        }
        return result;
    }

    /**
     * The text of the note for a unit that starts below other text on its first
     * page, or null: which heading the unit starts at, and which heading on that
     * page — if any — the text above belongs to. Only body text of at least
     * {@value #MIN_ROWS_ABOVE} rows above the heading counts: a running header, a
     * page number or a larger heading of an enclosing level is not the end of the
     * part before.
     */
    private static String midPageNote(int page, List<TextBlock> blocks, List<Integer> rows, String unitTitle) {
        // The first heading that names the unit is where it starts, block 0 included:
        // a later one of the same name is not its start.
        int bodyRows = 0;
        for (int i = 0; i < blocks.size(); i++) {
            TextBlock block = blocks.get(i);
            if (!block.heading()) {
                bodyRows += rows.get(i);
                continue;
            }
            if (!namesUnit(block.text(), unitTitle)) {
                continue;
            }
            if (i == 0 || bodyRows < MIN_ROWS_ABOVE) {
                return null;
            }
            String before = null;
            for (int j = i - 1; j >= 0 && before == null; j--) {
                before = blocks.get(j).heading() ? blocks.get(j).text() : null;
            }
            return "[Page " + page + " begins with the end of the part before"
                    + (before == null ? "" : " (under the heading \"" + quotable(before) + "\")")
                    + "; this part starts at the heading \"" + quotable(block.text()) + "\".]";
        }
        return null;
    }

    /**
     * A heading as a note quotes it: cleaned like a title, its quotes and brackets
     * replaced, so the document's text cannot close the note's quote or bracket.
     */
    static String quotable(String heading) {
        String cleaned = cleanTitle(heading);
        if (cleaned == null) {
            return "";
        }
        return cleaned.replace('"', '\'').replace('[', '(').replace(']', ')');
    }

    /**
     * Whether a heading's text is the start of a unit with this title: the title
     * itself, the first of two merged titles ({@code "A – B"}), or the start of a
     * title cut to length ({@code "A long titl…"}).
     */
    static boolean namesUnit(String headingText, String unitTitle) {
        String heading = cleanTitle(headingText);
        if (heading == null || unitTitle == null) {
            return false;
        }
        if (unitTitle.equals(heading) || unitTitle.startsWith(heading + " – ")) {
            return true;
        }
        return unitTitle.endsWith("…") && heading.startsWith(unitTitle.substring(0, unitTitle.length() - 1));
    }

    private static boolean hasNoText(int[] tokens) {
        for (int estimate : tokens) {
            if (estimate > 0) {
                return false;
            }
        }
        return true;
    }

    private static List<Section> pageWindows(int pageCount, int pagesPerUnit) {
        List<Section> windows = new ArrayList<>();
        // In long arithmetic: a window of nearly Integer.MAX_VALUE pages would wrap.
        for (long first = 1; first <= pageCount; first += pagesPerUnit) {
            windows.add(Section.of(null, (int) first, (int) Math.min(pageCount, first + pagesPerUnit - 1)));
        }
        return windows;
    }

    private static void requireBefore(Instant deadline) {
        if (Instant.now().isAfter(deadline) || Thread.currentThread().isInterrupted()) {
            throw new UnreadableDocumentException(BoundedTextStripper.TOO_LONG);
        }
    }

    /** The file's SHA-256, computed as it streams through a small buffer. */
    private static String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            for (int n; (n = in.read(buffer)) > 0;) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UnreadableDocumentException("This file could not be read as a PDF.", e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every Java runtime", e);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every Java runtime", e);
        }
    }

    /**
     * An outline title as a unit title: control and formatting characters (line
     * breaks, bidirectional overrides) become spaces, runs of space one, and no
     * more than 256 code points are kept — a little above the 200
     * {@link UnitBudgetFitter} shows, so that its cut, and the ellipsis that marks
     * it, is the one a reader sees. Null when nothing is left.
     */
    static String cleanTitle(String raw) {
        if (raw == null) {
            return null;
        }
        var cleaned = new StringBuilder(Math.min(raw.length(), 1024));
        boolean space = false;
        int kept = 0;
        for (int i = 0; i < raw.length() && kept < 256;) {
            int codePoint = raw.codePointAt(i);
            i += Character.charCount(codePoint);
            int type = Character.getType(codePoint);
            boolean blank = Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)
                    || Character.isISOControl(codePoint) || type == Character.FORMAT
                    || type == Character.SURROGATE || type == Character.UNASSIGNED;
            if (blank) {
                space = !cleaned.isEmpty();
                continue;
            }
            if (space) {
                cleaned.append(' ');
                space = false;
            }
            cleaned.appendCodePoint(codePoint);
            kept++;
        }
        return cleaned.isEmpty() ? null : cleaned.toString();
    }

    /** One outline entry or heading as read, before it is placed. */
    private static final class Entry {
        final String title;
        final int page;
        final List<Entry> children = new ArrayList<>();

        Entry(String title, int page) {
            this.title = title;
            this.page = page;
        }
    }

    /** Walks one document's outline into sections. One use. */
    private static final class OutlineReader {
        private final PDDocument document;
        private final Map<COSDictionary, Integer> pageNumbers;
        private final int pageCount;
        private final Instant deadline;
        private final Set<String> warnings;
        private Map<String, COSBase> namedDestinations;
        /**
         * Name-tree entries examined so far, against {@link #MAX_NAMED_DESTINATIONS}.
         */
        private int namesExamined;
        private int unresolved;

        OutlineReader(PDDocument document, Map<COSDictionary, Integer> pageNumbers, int pageCount,
                Instant deadline, Set<String> warnings) {
            this.document = document;
            this.pageNumbers = pageNumbers;
            this.pageCount = pageCount;
            this.deadline = deadline;
            this.warnings = warnings;
        }

        /** The top-level sections, or null when the outline is not usable. */
        List<Section> sections() {
            COSDictionary outlines = document.getDocumentCatalog().getCOSObject().getCOSDictionary(COSName.OUTLINES);
            if (outlines == null) {
                return null;
            }
            List<Entry> top = resolved(read(outlines));
            if (unresolved > 0) {
                warnings.add(unresolved + (unresolved == 1 ? " outline entry points" : " outline entries point")
                        + " to no page of this PDF and " + (unresolved == 1 ? "was" : "were") + " skipped.");
            }
            while (top.size() == 1 && !top.get(0).children.isEmpty()) {
                top = top.get(0).children;
            }
            // Chapters, not placed sections: the front-matter section placed before a
            // single chapter makes two sections out of an outline with one entry.
            long chapters = top.stream().mapToInt(entry -> entry.page).distinct().count();
            return chapters >= 2 ? place(top, 1, pageCount, true) : null;
        }

        /**
         * The outline as a tree of entries, level by level, each item once: every
         * top-level entry, then every entry one level below, and so on. The
         * {@link #MAX_OUTLINE_ITEMS} cap is therefore spent on the levels that become
         * units first — read depth first, a deeply nested outline used it up inside its
         * first chapters, and the last chapter read ran to the end of the document. An
         * item seen before — a {@code /Next} or {@code /First} pointing back — ends
         * that list of siblings.
         */
        private List<Entry> read(COSDictionary outlines) {
            record Siblings(COSDictionary first, Entry parent) {
            }
            var root = new Entry(null, 0);
            Set<COSDictionary> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            seen.add(outlines);
            Deque<Siblings> pending = new ArrayDeque<>();
            pending.add(new Siblings(outlines.getCOSDictionary(COSName.FIRST), root));
            int items = 0;
            while (!pending.isEmpty()) {
                Siblings siblings = pending.poll();
                for (COSDictionary item = siblings.first(); item != null; item = item.getCOSDictionary(COSName.NEXT)) {
                    if (!seen.add(item)) {
                        warnings.add(WARNING_OUTLINE_LOOP);
                        break;
                    }
                    if (++items > MAX_OUTLINE_ITEMS) {
                        warnings.add(WARNING_OUTLINE_TRUNCATED);
                        return root.children;
                    }
                    if (items % OBJECTS_PER_DEADLINE_CHECK == 0) {
                        requireBefore(deadline);
                    }
                    var entry = new Entry(cleanTitle(item.getString(COSName.TITLE)), pageOf(item));
                    siblings.parent().children.add(entry);
                    COSDictionary firstChild = item.getCOSDictionary(COSName.FIRST);
                    if (firstChild != null) {
                        pending.add(new Siblings(firstChild, entry));
                    }
                }
            }
            return root.children;
        }

        /** Entries that point nowhere are replaced by their own children. */
        private List<Entry> resolved(List<Entry> entries) {
            List<Entry> out = new ArrayList<>();
            for (Entry entry : entries) {
                List<Entry> children = resolved(entry.children);
                if (entry.page > 0) {
                    entry.children.clear();
                    entry.children.addAll(children);
                    out.add(entry);
                } else {
                    unresolved++;
                    out.addAll(children);
                }
            }
            return out;
        }

        /**
         * Sections for the entries whose page lies in {@code from..to}, covering those
         * pages once: ordered by page, one per starting page, each running to the page
         * before the next. At the top level the pages before the first entry are a
         * section of their own; below it they join the first part.
         */
        static List<Section> place(List<Entry> entries, int from, int to, boolean topLevel) {
            List<Entry> starts = new ArrayList<>();
            int lastStart = 0;
            List<Entry> ordered = new ArrayList<>(entries);
            ordered.sort(Comparator.comparingInt(entry -> entry.page));
            for (Entry entry : ordered) {
                if (entry.page >= from && entry.page <= to && entry.page != lastStart) {
                    starts.add(entry);
                    lastStart = entry.page;
                }
            }
            List<Section> sections = new ArrayList<>();
            if (starts.isEmpty()) {
                return sections;
            }
            if (topLevel && starts.get(0).page > from) {
                sections.add(Section.of(FRONT_MATTER, from, starts.get(0).page - 1));
            }
            for (int i = 0; i < starts.size(); i++) {
                Entry entry = starts.get(i);
                int first = i == 0 && !topLevel ? from : entry.page;
                int last = i + 1 < starts.size() ? starts.get(i + 1).page - 1 : to;
                List<Section> parts = topLevel ? place(entry.children, first, last, false) : List.of();
                sections.add(new Section(entry.title, first, last, parts.size() >= 2 ? parts : List.of()));
            }
            return sections;
        }

        /** The 1-based page an outline item leads to, or 0. */
        private int pageOf(COSDictionary item) {
            COSBase destination = item.getDictionaryObject(COSName.DEST);
            if (destination == null) {
                COSDictionary action = item.getCOSDictionary(COSName.A);
                if (action != null && GO_TO.equals(action.getCOSName(COSName.S))) {
                    destination = action.getDictionaryObject(COSName.D);
                }
            }
            return pageOf(destination, 0);
        }

        /**
         * An explicit destination's page; a name looked up once; a dictionary's
         * {@code /D} followed once. Depth-limited, so names naming names end.
         */
        private int pageOf(COSBase destination, int depth) {
            if (destination instanceof COSArray array && array.size() > 0) {
                COSBase target = array.getObject(0);
                if (target instanceof COSDictionary page) {
                    return pageNumbers.getOrDefault(page, 0);
                }
                if (target instanceof COSNumber number) {
                    // Malformed: a page index where a page belongs. PDFBox reads it as 0-based.
                    int index = number.intValue();
                    return index >= 0 && index < pageCount ? index + 1 : 0;
                }
                return 0;
            }
            if (depth >= 2) {
                return 0;
            }
            if (destination instanceof COSDictionary dictionary) {
                return pageOf(dictionary.getDictionaryObject(COSName.D), depth + 1);
            }
            String name = destination instanceof COSName cosName
                    ? cosName.getName()
                    : destination instanceof COSString string ? string.getString() : null;
            return name == null ? 0 : pageOf(namedDestinations().get(name), depth + 1);
        }

        /**
         * Every named destination: the {@code /Dests} name tree, then the older catalog
         * {@code /Dests} dictionary. Read once, iteratively, each node once. Every
         * entry examined — a tree node, a {@code /Kids} entry, a name pair, a legacy
         * key — is charged as it is examined, up to {@link #MAX_NAMED_DESTINATIONS},
         * with the deadline checked at the same cadence for all of them; a node's
         * {@code /Kids} are walked by a cursor, so a wide node is never queued whole.
         */
        private Map<String, COSBase> namedDestinations() {
            if (namedDestinations != null) {
                return namedDestinations;
            }
            namedDestinations = new HashMap<>();
            COSDictionary catalog = document.getDocumentCatalog().getCOSObject();
            COSDictionary names = catalog.getCOSDictionary(COSName.NAMES);
            COSDictionary tree = names == null ? null : names.getCOSDictionary(COSName.DESTS);
            final class Cursor {
                final COSArray kids;
                int next;

                Cursor(COSDictionary node) {
                    this.kids = node.getCOSArray(COSName.KIDS);
                }
            }
            Set<COSDictionary> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            Deque<Cursor> stack = new ArrayDeque<>();
            if (tree != null) {
                if (!charge()) {
                    return namedDestinations;
                }
                seen.add(tree);
                if (!readPairs(tree)) {
                    return namedDestinations;
                }
                stack.push(new Cursor(tree));
            }
            while (!stack.isEmpty()) {
                Cursor cursor = stack.peek();
                if (cursor.kids == null || cursor.next >= cursor.kids.size()) {
                    stack.pop();
                    continue;
                }
                if (!charge()) {
                    return namedDestinations;
                }
                // Depth first in kid order, as before: a kid's names come before its
                // next sibling's.
                if (cursor.kids.getObject(cursor.next++) instanceof COSDictionary kid && seen.add(kid)) {
                    if (!readPairs(kid)) {
                        return namedDestinations;
                    }
                    stack.push(new Cursor(kid));
                }
            }
            COSDictionary legacy = catalog.getCOSDictionary(COSName.DESTS);
            if (legacy != null) {
                for (COSName key : legacy.keySet()) {
                    if (!charge()) {
                        return namedDestinations;
                    }
                    namedDestinations.putIfAbsent(key.getName(), legacy.getDictionaryObject(key));
                }
            }
            return namedDestinations;
        }

        /**
         * A node's {@code /Names} pairs, each charged; false once the budget is spent.
         */
        private boolean readPairs(COSDictionary node) {
            COSArray pairs = node.getCOSArray(COSName.NAMES);
            if (pairs != null) {
                for (int i = 0; i + 1 < pairs.size(); i += 2) {
                    if (!charge()) {
                        return false;
                    }
                    if (pairs.getObject(i) instanceof COSString key) {
                        namedDestinations.putIfAbsent(key.getString(), pairs.getObject(i + 1));
                    }
                }
            }
            return true;
        }

        /**
         * One more entry examined. False, with the warning, once more than
         * {@link #MAX_NAMED_DESTINATIONS} have been; the deadline is checked every
         * {@code OBJECTS_PER_DEADLINE_CHECK} entries.
         */
        private boolean charge() {
            if (++namesExamined > MAX_NAMED_DESTINATIONS) {
                warnings.add(WARNING_NAMES_TRUNCATED);
                return false;
            }
            if (namesExamined % OBJECTS_PER_DEADLINE_CHECK == 0) {
                requireBefore(deadline);
            }
            return true;
        }
    }

    // --- WP-4.3b: structure from parts, for documents read by a background job ---

    /**
     * What stage 0 of a document job learns in seconds: the page count, the file's
     * SHA-256 and the outline's sections. Plain data, stored as a derived blob of
     * the file, from which — with every {@link WindowPart} — a manifest is
     * {@linkplain #assemble assembled} under any split.
     *
     * @param pageCount
     *            pages in the document
     * @param sha256
     *            hex SHA-256 of the file
     * @param sections
     *            the outline's top-level sections, or null when the outline is not
     *            usable
     * @param warnings
     *            what reading the outline found wrong with it; they reach a
     *            manifest only when its cut asks for the outline, as on a single
     *            read
     */
    public record OutlinePart(int pageCount, String sha256, List<Section> sections, List<String> warnings) {

        public OutlinePart {
            sections = sections == null ? null : List.copyOf(sections);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    /**
     * What one window of pages gives when it is read on its own: what the
     * manifest's page scan measures there, and the text a read of those pages
     * gives, as blocks in reading order. Plain data, stored as derived blobs of the
     * file.
     *
     * @param firstPage
     *            1-based, inclusive
     * @param lastPage
     *            inclusive
     * @param tokens
     *            per page of the window, at index page − firstPage: the estimate
     * @param headings
     *            headings found by their font size, in reading order
     * @param headingsTruncated
     *            whether the window had more headings than are kept
     * @param columnPages
     *            pages whose text stands in columns
     * @param blocks
     *            the window's text, as {@link #blocks} gives it, without the
     *            mid-page note of a unit's first page; empty for {@link #unread}
     * @param unread
     *            whether the window could not be read: its estimates are zero and a
     *            manifest says so
     */
    public record WindowPart(int firstPage, int lastPage, int[] tokens, List<Heading> headings, boolean headingsTruncated,
            List<Integer> columnPages, List<Block> blocks, boolean unread) {

        public WindowPart {
            if (firstPage < 1 || lastPage < firstPage) {
                throw new IllegalArgumentException("A window covers pages first..last, first >= 1");
            }
            tokens = tokens == null ? new int[lastPage - firstPage + 1] : tokens.clone();
            if (tokens.length != lastPage - firstPage + 1) {
                throw new IllegalArgumentException("A window has one estimate per page");
            }
            headings = headings == null ? List.of() : List.copyOf(headings);
            columnPages = columnPages == null ? List.of() : List.copyOf(columnPages);
            blocks = blocks == null ? List.of() : List.copyOf(blocks);
        }

        /** A window that could not be read: zero estimates, no text. */
        public static WindowPart unreadable(int firstPage, int lastPage) {
            return new WindowPart(firstPage, lastPage, null, List.of(), false, List.of(), List.of(), true);
        }

        /** The window's text, page by page, as one string. */
        public String text() {
            var text = new StringBuilder();
            int page = 0;
            for (Block block : blocks) {
                if (!text.isEmpty()) {
                    text.append(block.page() != page ? "\n\n" : "\n");
                }
                text.append(block instanceof TextBlock textBlock ? textBlock.text() : block instanceof NoteBlock note ? note.text() : "");
                page = block.page();
            }
            return text.toString();
        }
    }

    /**
     * Stage 0 of a document job: the raw-byte scan over the file, its pages
     * numbered, and its outline read — each a pass under {@code reading}'s
     * per-window bounds. No page's content is read.
     *
     * @throws UnreadableDocumentException
     *             as {@link #manifest} does
     */
    public OutlinePart outline(Path pdf, ExtractionLimits limits, PdfWindowReader.Options reading) {
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        var reader = new PdfWindowReader(reading);
        int pageCount = prepare(pdf, bounds, reader, 1, true);
        Set<String> warnings = new LinkedHashSet<>();
        List<Section> sections = reader.withDocument(pdf, (document, window) -> {
            Map<COSDictionary, Integer> pageNumbers = numberPages(document, window.deadline());
            if (pageNumbers.size() != pageCount) {
                throw new UnreadableDocumentException("This PDF changed while it was read.");
            }
            return new OutlineReader(document, pageNumbers, pageCount, window.deadline(), warnings).sections();
        });
        String hash = sha256(pdf);
        reader.requireBeforeReadDeadline();
        return new OutlinePart(pageCount, hash, sections, List.copyOf(warnings));
    }

    /**
     * One window of a stage-1 read: pages {@code firstPage..lastPage} of a document
     * of {@code pageCount} pages, in one open of the file under {@code reading}'s
     * per-window bounds. Headings are always looked for, so the window serves every
     * split. The raw-byte scan is not run: stage 0 ran it over the same file.
     *
     * @throws UnreadableDocumentException
     *             when the window cannot be read within its bounds
     */
    public WindowPart window(Path pdf, int pageCount, int firstPage, int lastPage, ExtractionLimits limits,
                             PdfWindowReader.Options reading) {
        if (firstPage < 1 || lastPage < firstPage || lastPage > pageCount) {
            throw new IllegalArgumentException("A window covers pages first..last of the document, first >= 1");
        }
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        var reader = new PdfWindowReader(reading);
        var scanner = new PageScanner(pageCount, true, firstPage - 1, true);
        reader.withWindow(pdf, firstPage, lastPage, (document, window) -> {
            scanner.scan(document, window.firstPage(), window.lastPage(), bounds, window.deadline());
            return null;
        });
        int[] tokens = new int[lastPage - firstPage + 1];
        System.arraycopy(scanner.tokens, firstPage - 1, tokens, 0, tokens.length);
        return new WindowPart(firstPage, lastPage, tokens, scanner.headings, scanner.headingsTruncated, scanner.columnPages,
                scanner.blocks, false);
    }

    /**
     * The manifest of a document read in parts — its outline and windows that
     * between them cover every page — under {@code split}: the manifest a single
     * read of the file gives, except that every page is measured (a single read
     * measures the first {@link ExtractionLimits#maxParts()} and estimates the
     * rest), and that a window that could not be read counts zero, with a warning
     * naming its pages. Pure: nothing is read from the file.
     *
     * @param windows
     *            in any order; where two cover the same page, the one that starts
     *            first is taken
     * @throws IllegalArgumentException
     *             when the windows leave a page uncovered or run past the last page
     */
    public DocumentManifest assemble(String rootRef, OutlinePart outline, List<WindowPart> windows, SplitConfig split) {
        Objects.requireNonNull(outline, "outline");
        SplitConfig config = split == null ? SplitConfig.defaults() : split;
        int pageCount = outline.pageCount();
        int[] tokens = new int[pageCount];
        boolean[] covered = new boolean[pageCount];
        List<Integer> unread = new ArrayList<>();
        List<Heading> headings = new ArrayList<>();
        boolean headingsTruncated = false;
        Set<Integer> columnPages = new TreeSet<>();
        List<WindowPart> ordered = new ArrayList<>(windows);
        ordered.sort(Comparator.comparingInt(WindowPart::firstPage).thenComparingInt(WindowPart::lastPage));
        for (WindowPart window : ordered) {
            if (window.lastPage() > pageCount) {
                throw new IllegalArgumentException("A window runs to page " + window.lastPage() + " of " + pageCount);
            }
            for (int page = window.firstPage(); page <= window.lastPage(); page++) {
                if (covered[page - 1]) {
                    continue;
                }
                covered[page - 1] = true;
                tokens[page - 1] = window.tokens()[page - window.firstPage()];
                if (window.unread()) {
                    unread.add(page);
                }
                for (Heading heading : window.headings()) {
                    if (heading.page() == page) {
                        headings.add(heading);
                    }
                }
                if (window.columnPages().contains(page)) {
                    columnPages.add(page);
                }
            }
            headingsTruncated |= window.headingsTruncated();
        }
        for (int page = 1; page <= pageCount; page++) {
            if (!covered[page - 1]) {
                throw new IllegalArgumentException("Page " + page + " is in no window");
            }
        }
        if (headings.size() > MAX_HEADINGS) {
            headings = new ArrayList<>(headings.subList(0, MAX_HEADINGS));
            headingsTruncated = true;
        }
        Set<String> warnings = new LinkedHashSet<>();
        if (!unread.isEmpty()) {
            warnings.add(unreadWarning(unread));
        }
        PageScan scan = new PageScan(tokens, List.copyOf(headings), headingsTruncated, List.copyOf(columnPages));
        ExtractionLimits defaults = ExtractionLimits.defaults();
        // Every page was measured: the no-text warning names them all.
        ExtractionLimits measuredAll = new ExtractionLimits(defaults.maxCharacters(), Math.max(defaults.maxParts(), pageCount),
                defaults.maxRowsPerSheet(), defaults.maxColumnsPerSheet(), defaults.maxUncompressedBytes());
        Structure structure = structure(scan, pageCount, config, measuredAll, warnings, found -> {
            found.addAll(outline.warnings());
            return outline.sections();
        });
        return fitted(structure, rootRef, outline.sha256(), config);
    }

    /** The warning for pages a document job could not read. */
    static String unreadWarning(List<Integer> pages) {
        return pageList(pages, "could not be read, so their estimates are zero and their text is missing.",
                "could not be read, so its estimate is zero and its text is missing.");
    }

    private static String pageList(List<Integer> pages, String pluralTail, String singularTail) {
        List<Integer> shown = pages.subList(0, Math.min(pages.size(), MAX_PAGES_NAMED));
        var named = new StringBuilder();
        for (int i = 0; i < shown.size(); i++) {
            int first = shown.get(i);
            while (i + 1 < shown.size() && shown.get(i + 1) == shown.get(i) + 1) {
                i++;
            }
            int last = shown.get(i);
            if (!named.isEmpty()) {
                named.append(", ");
            }
            named.append(first == last ? String.valueOf(first) : first + "–" + last);
        }
        int more = pages.size() - shown.size();
        boolean one = pages.size() == 1;
        return (one ? "Page " : "Pages ") + named + (more > 0 ? " and " + more + " more" : "") + " of this PDF "
                + (one ? singularTail : pluralTail);
    }

    /**
     * One unit's blocks from text stored by a document job, instead of from the
     * file: the same character and page caps as {@link #blocks}, and the same notes
     * when they stop the read.
     *
     * @param stored
     *            the stored blocks of (at least) the unit's pages, in page order
     * @param pageCount
     *            pages in the document
     */
    public static List<Block> blocksFromText(DocumentUnit unit, List<Block> stored, int pageCount, ExtractionLimits limits) {
        Objects.requireNonNull(unit, "unit");
        if (unit.firstPage() < 1 || unit.lastPage() < unit.firstPage()) {
            throw new IllegalArgumentException("A unit covers pages first..last, first >= 1");
        }
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        var read = new BlockRead(unit, pageCount, BlockOptions.textOnly(), bounds, null, false);
        read.stored(stored);
        return read.finish(null, null);
    }
}
