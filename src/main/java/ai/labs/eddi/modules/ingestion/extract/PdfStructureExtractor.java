/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PageLayout.Line;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.NoteBlock;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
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
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
 * <p>
 * With {@link BlockOptions#images()} set, the unit's embedded images join its
 * blocks at their reading position ({@link UnitImages}): small images, rules
 * and the document's repeated images (logos) left out, captions attached, each
 * image handed to the caller's sink as it is encoded, and a placeholder where
 * one cannot be taken. {@link #imageCensus} finds the repeated images and
 * counts figures per page, without decoding; the manifest holds no image counts
 * until a caller adds them from it. Tables and audio are not counted yet.
 * Warnings never quote the document: outline titles, headings and captions are
 * data and go only into the units' titles and the blocks, cleaned of control
 * characters and cut to length.
 */
@ApplicationScoped
public class PdfStructureExtractor {

    private final ImageNormalizer normalizer;

    /** Decodes images with PDFBox. */
    public PdfStructureExtractor() {
        this(new ImageNormalizer());
    }

    /** With the normalizer a test supplies. */
    PdfStructureExtractor(ImageNormalizer normalizer) {
        this.normalizer = normalizer;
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
        Structure structure = guarded(pdf, bounds, preFilter,
                (document, pageNumbers, deadline) -> structure(document, pageNumbers, config, bounds, deadline));
        // Outside the read, with the document closed: the fitting is pure, and a fault
        // in it is this code's, not the file's — it must not be reported as an
        // unreadable PDF.
        UnitBudgetFitter.Result fitted = UnitBudgetFitter.fit(structure.sections(), structure.tokens(), config);
        Set<String> warnings = new LinkedHashSet<>(structure.warnings());
        warnings.addAll(fitted.warnings());
        return new DocumentManifest(rootRef, sha256(pdf), structure.tokens().length, structure.used(),
                fitted.units(), List.of(), List.copyOf(warnings));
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
        return guarded(pdf, bounds, preFilter, (document, pageNumbers, deadline) -> readBlocks(document,
                pageNumbers.size(), unit, blockOptions, bounds, deadline));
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
        if (pdf == null) {
            throw new UnreadableDocumentException("This file could not be read as a PDF.");
        }
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        return guarded(pdf, bounds, true, (document, pageNumbers, deadline) -> {
            int pageCount = pageNumbers.size();
            int looked = Math.min(pageCount, bounds.maxParts());
            var collection = PdfImageCollector.collect(document, 1, looked, ImageLimits.defaults(), deadline);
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
     */
    private static <T> T guarded(byte[] pdf, ExtractionLimits bounds, boolean preFilter, DocumentWork<T> work) {
        Instant deadline = Instant.now().plus(bounds.maxDuration());
        if (preFilter) {
            PdfStreamBudget.requireWithin(pdf, bounds.maxUncompressedBytes(), deadline);
        }
        T result;
        try (var budget = PdfDecodeBudget.open(bounds.maxDecodedBytes())) {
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

    private static UnreadableDocumentException tooMuchToDecode(PdfDecodeBudget.Budget budget) {
        return new UnreadableDocumentException("This PDF expands to more than " + budget.max() / (1024 * 1024)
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
                throw new UnreadableDocumentException("This PDF is encrypted. Upload a copy without a password.");
            }
            requireReadablePageTree(document, deadline);
            Map<COSDictionary, Integer> pageNumbers = numberPages(document, deadline);
            if (pageNumbers.isEmpty()) {
                throw new UnreadableDocumentException("This PDF has no pages.");
            }
            T result = work.run(document, pageNumbers, deadline);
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

    private static Structure structure(PDDocument document, Map<COSDictionary, Integer> pageNumbers,
                                       SplitConfig split, ExtractionLimits limits, Instant deadline)
            throws IOException {
        int pageCount = pageNumbers.size();
        Set<String> warnings = new LinkedHashSet<>();
        SplitStrategy wanted = split.strategy();
        // PAGES and OUTLINE never cut at headings: the scan does not look for them.
        boolean findHeadings = wanted == SplitStrategy.AUTO || wanted == SplitStrategy.HEADINGS;
        PageScan scan = scanPages(document, pageCount, limits, deadline, findHeadings, warnings);

        List<Section> sections = null;
        SplitStrategy used = SplitStrategy.PAGES;
        if (wanted == SplitStrategy.AUTO && hasNoText(scan.tokens())) {
            warnings.add(noTextWarning(Math.min(pageCount, limits.maxParts()), pageCount));
        } else if (wanted != SplitStrategy.PAGES) {
            if (wanted != SplitStrategy.HEADINGS) {
                sections = new OutlineReader(document, pageNumbers, pageCount, deadline, warnings).sections();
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
    private static void requireReadablePageTree(PDDocument document, Instant deadline) {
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
            } else if ((kid == null || kid instanceof COSDictionary) && ++pages > MAX_PAGES) {
                throw new UnreadableDocumentException("This PDF has more than " + MAX_PAGES
                        + " pages, which is more than one document may have.");
            }
        }
    }

    private static boolean isBranch(COSDictionary node) {
        return COSName.PAGES.equals(node.getCOSName(COSName.TYPE)) || node.containsKey(COSName.KIDS);
    }

    /**
     * A heading as the page scan found it: its page, cleaned text and font size.
     */
    private record Heading(int page, String title, float fontSize) {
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
     */
    private static PageScan scanPages(PDDocument document, int pageCount, ExtractionLimits limits,
                                      Instant deadline, boolean findHeadings, Set<String> warnings)
            throws IOException {
        int[] tokens = new int[pageCount];
        int measured = Math.min(pageCount, limits.maxParts());
        requireBefore(deadline);
        List<Line> lines = new ArrayList<>();
        List<Heading> headings = new ArrayList<>();
        List<Integer> columnPages = new ArrayList<>();
        boolean[] headingsTruncated = {false};
        long[] total = {0};
        var stripper = new BoundedTextStripper(deadline);
        stripper.setLineListener((page, text, x, xEnd, top, fontSize, segments) -> lines
                .add(new Line(text, x, xEnd, top, fontSize, segments)));
        // One pass over the page tree for all measured pages, each with its own glyph
        // allowance (the stripper checks the deadline at every page and operator). A
        // page's lines are read as it ends and then dropped.
        stripper.readPages(document, 1, measured, new BoundedTextStripper.PageVisitor() {
            @Override
            public long allowance() {
                return limits.maxCharacters();
            }

            @Override
            public boolean ended(int page, String text, boolean cut) {
                tokens[page - 1] = (text.strip().length() + 3) / 4;
                total[0] += tokens[page - 1];
                float bodySize = PageLayout.bodySize(lines);
                if (PageLayout.multiColumn(lines, bodySize)) {
                    columnPages.add(page);
                }
                List<Line> candidates = findHeadings ? PageLayout.readingOrder(lines) : List.of();
                Set<Line> standing = PageLayout.headings(candidates, bodySize);
                for (Line line : candidates) {
                    if (headingsTruncated[0] || !standing.contains(line)) {
                        continue;
                    }
                    String title = cleanTitle(line.text());
                    if (title == null) {
                        continue;
                    }
                    if (headings.size() >= MAX_HEADINGS) {
                        headingsTruncated[0] = true;
                        continue;
                    }
                    headings.add(new Heading(page, title, line.fontSize()));
                }
                lines.clear();
                return true;
            }
        });
        if (measured < pageCount) {
            int average = (int) Math.round((double) total[0] / measured);
            for (int page = measured + 1; page <= pageCount; page++) {
                tokens[page - 1] = average;
            }
            warnings.add("Only the first " + measured + " of " + pageCount + " pages were measured; the "
                    + "estimates for the rest are the average of those.");
        }
        return new PageScan(tokens, headings, headingsTruncated[0], columnPages);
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

    List<Block> readBlocks(PDDocument document, int pageCount, DocumentUnit unit, BlockOptions options,
                           ExtractionLimits limits, Instant deadline)
            throws IOException {
        if (unit.lastPage() > pageCount) {
            throw new UnreadableDocumentException("This part runs to page " + unit.lastPage() + ", but the PDF has "
                    + pageCount + (pageCount == 1 ? " page" : " pages") + ": it belongs to another file.");
        }
        int last = (int) Math.min(unit.lastPage(), (long) unit.firstPage() + limits.maxParts() - 1);
        UnitImages images = options.images() == null
                ? null
                : new UnitImages(document, unit.firstPage(), last, options.images(), deadline, normalizer);
        var stripper = new BoundedTextStripper(deadline);
        List<Line> lines = new ArrayList<>();
        stripper.setLineListener((page, text, x, xEnd, top, fontSize, segments) -> lines
                .add(new Line(text, x, xEnd, top, fontSize, segments)));
        List<Block> blocks = new ArrayList<>();
        long[] characters = {0};
        // The last page read, and whether the character cap cut the unit there.
        int[] stoppedAt = {0};
        boolean[] capped = {false};
        // One pass over the page tree, as for the manifest: each page's allowance is
        // what the unit has left of the character cap, plus slack for the whitespace
        // the blocks drop.
        stripper.readPages(document, unit.firstPage(), last, new BoundedTextStripper.PageVisitor() {
            @Override
            public long allowance() {
                return limits.maxCharacters() - characters[0] + GLYPH_SLACK;
            }

            @Override
            public boolean ended(int page, String text, boolean cut) {
                // Only a top-level unit gets the mid-page note: the first part of a
                // chapter starts where its chapter starts, above its own heading, and
                // this read cannot see the chapter's title to say so.
                String noteTitle = page == unit.firstPage() && unit.parentId() == null ? unit.title() : null;
                List<Block> pageBlocks = pageBlocks(page, lines, noteTitle);
                for (Block block : pageBlocks) {
                    characters[0] += textLength(block);
                }
                // The page's images need its lines for their captions, so the lines are
                // cleared only after them.
                blocks.addAll(images == null ? pageBlocks : UnitImages.merge(pageBlocks, images.page(page, lines)));
                lines.clear();
                if (cut || characters[0] >= limits.maxCharacters()) {
                    stoppedAt[0] = page;
                    capped[0] = cut || page < unit.lastPage();
                    return false;
                }
                return true;
            }
        });
        int read = stoppedAt[0] > 0 ? stoppedAt[0] : last;
        boolean cut = capped[0];
        if (cut) {
            blocks.add(endNote(blocks, read, "[The text of this part stops here: it is longer than the "
                    + limits.maxCharacters() + " characters one read may take. Ask for fewer pages to read the rest.]"));
        } else if (read < unit.lastPage()) {
            blocks.add(endNote(blocks, read, "[Only the first " + (read - unit.firstPage() + 1) + " pages of this "
                    + "part were read; pages " + (read + 1) + "–" + unit.lastPage() + " are not included.]"));
        }
        if (images != null && images.truncated()) {
            blocks.add(endNote(blocks, read, "[This part draws more images than are looked at in one read; "
                    + "images past that point are not included.]"));
        }
        return List.copyOf(blocks);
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
}
