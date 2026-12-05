/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Encoded;
import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Reason;
import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Refused;
import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Result;
import ai.labs.eddi.modules.ingestion.extract.PageLayout.Line;
import ai.labs.eddi.modules.ingestion.extract.PdfImageCollector.Placement;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.ExtractedImage;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.ImageSink;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One unit's embedded images, page by page, as blocks: the read
 * {@code PdfStructureExtractor.blocks} does when images are asked for.
 *
 * <p>
 * A unit is read in one or more windows of pages, each from a document opened
 * for it ({@code PdfStructureExtractor.BlockRead}). Each window's images are
 * listed once, when the window is read and without decoding
 * ({@link PdfImageCollector}), into a {@link Window} that holds the window's
 * streams and is dropped with it; what carries from window to window is plain
 * data — how many images the unit has taken and whether a cap cut the listing.
 * Then, for each page the text read reaches, in drawing order:
 * <ol>
 * <li>small images, rules and the document's repeated images are left out
 * ({@link ImageFilters}) — never decoded to decide;</li>
 * <li>past {@link BlockOptions.Images#maxPerUnit()} the rest become
 * placeholders, undecoded;</li>
 * <li>the others are normalized ({@link ImageNormalizer}) — a stream drawn
 * twice in one window is decoded once — and handed to the {@link ImageSink} one
 * at a time, so the unit's images are never all in memory;</li>
 * <li>a kept image becomes an {@link ImageBlock}, with its caption
 * ({@link CaptionFinder}); one the normalizer refuses, or the sink does not
 * keep, a placeholder {@link TextBlock} at its position saying why.</li>
 * </ol>
 * Single-threaded, on the thread the decode budget is armed on; a window only
 * while its document is open.
 */
final class UnitImages {

    private final BlockOptions.Images options;
    private final ImageLimits limits;
    private final ImageNormalizer normalizer;
    /** What the unit's windows have used of the collector's caps. */
    private PdfImageCollector.Tally tally = PdfImageCollector.Tally.NONE;
    private int taken;

    UnitImages(BlockOptions.Images options, ImageNormalizer normalizer) {
        this.options = options;
        this.normalizer = normalizer;
        this.limits = ImageLimits.defaults().withMaxPixels(options.maxPixels()).withMaxEdgePx(options.maxEdgePx());
    }

    /**
     * Whether a cap stopped the listing on a page at or before {@code lastRead}:
     * images of the pages read are missing. A cap reached only on pages the text
     * read never got to does not count, so the answer is the same however the unit
     * was split into windows.
     */
    boolean truncatedBy(int lastRead) {
        return tally.stopped() && tally.stoppedOnPage() <= lastRead;
    }

    /**
     * Lists the images of pages {@code firstPage..lastPage} of an open document:
     * one window of the unit.
     */
    Window window(PDDocument document, int firstPage, int lastPage, Instant deadline) throws IOException {
        PdfImageCollector.Collection collection = PdfImageCollector.collect(document, firstPage, lastPage, limits,
                deadline, tally);
        tally = collection.tally();
        return new Window(collection, deadline);
    }

    /**
     * One window's images. Holds the window's streams: use it only while its
     * document is open.
     */
    final class Window {
        private final Instant deadline;
        private final ImageFilters.Hasher hasher = new ImageFilters.Hasher();
        private final Map<Integer, List<Placement>> byPage = new TreeMap<>();
        private final Map<COSStream, Result> decoded = new IdentityHashMap<>();

        private Window(PdfImageCollector.Collection collection, Instant deadline) {
            this.deadline = deadline;
            for (Placement placement : collection.images()) {
                byPage.computeIfAbsent(placement.page(), page -> new ArrayList<>()).add(placement);
            }
        }

        /**
         * The blocks for one page's images, in drawing order, each at its image's top;
         * {@code order} is 0 and set when the page's blocks are merged.
         *
         * @param lines
         *            the page's laid-out lines, for captions
         */
        List<Block> page(int page, List<Line> lines) {
            List<Placement> placements = byPage.getOrDefault(page, List.of());
            if (placements.isEmpty()) {
                return List.of();
            }
            ImageSink sink = options.sink();
            List<Block> blocks = new ArrayList<>();
            for (Placement placement : placements) {
                if (ImageFilters.tooSmall(placement, options.minEdgePx()) || ImageFilters.ruleLike(placement)
                        || isRepeated(placement)) {
                    continue;
                }
                String caption = CaptionFinder.find(lines, placement.x(), placement.y(), placement.width(),
                        placement.height());
                if (taken >= options.maxPerUnit()) {
                    blocks.add(placeholder(placement, caption, "this part's limit of " + options.maxPerUnit()
                            + (options.maxPerUnit() == 1 ? " image" : " images") + " was reached"));
                    continue;
                }
                taken++;
                Result result = placement.inline()
                        ? normalizer.normalize(placement, limits, deadline)
                        : decoded.computeIfAbsent(placement.stream(), stream -> normalizer.normalize(placement, limits,
                                deadline));
                if (result instanceof Refused refused) {
                    sink.notExtracted(page, refused.reason().name());
                    blocks.add(placeholder(placement, caption, why(refused.reason())));
                    continue;
                }
                Encoded encoded = (Encoded) result;
                ImageSink.Kept kept = sink.accept(new ExtractedImage(placement.imageId(), page, encoded.bytes(),
                        encoded.mimeType(), encoded.width(), encoded.height(), encoded.passThrough()));
                if (kept == null || !kept.kept()) {
                    blocks.add(placeholder(placement, caption,
                            kept == null || kept.reason() == null ? "it could not be stored" : kept.reason()));
                    continue;
                }
                blocks.add(new ImageBlock(page, placement.y(), 0, placement.imageId(), encoded.width(), encoded.height(),
                        caption, ImageBlock.Origin.EMBEDDED));
            }
            return Collections.unmodifiableList(blocks);
        }

        private boolean isRepeated(Placement placement) {
            if (options.repeatedImages().isEmpty()) {
                return false;
            }
            String hash = hasher.hash(placement);
            return hash != null && options.repeatedImages().contains(hash);
        }
    }

    /** A note where an image would stand, saying why it does not. */
    static TextBlock placeholder(Placement placement, String caption, String why) {
        String text = "[Image on page " + placement.page() + (caption == null ? "" : " (" + caption + ")")
                + " not included: " + why + ".]";
        return new TextBlock(placement.page(), placement.y(), 0, text, false);
    }

    /** Why the normalizer refused an image, in words. */
    static String why(Reason reason) {
        return switch (reason) {
            case UNSUPPORTED_FORMAT -> "its format (JPEG 2000, or a kind of JBIG2 not read here) cannot be decoded";
            case TOO_MANY_PIXELS -> "it has more pixels than one image may have";
            case OVER_BUDGET -> "decoding it would take more than this document may use";
            case INLINE_TOO_LARGE -> "it is too large to keep";
            case TOO_LARGE -> "even scaled down it is larger than one image may be";
            case BAD_DIMENSIONS, TOO_MANY_COMPONENTS, BAD_COLOUR_SPACE, UNDECODABLE -> "it could not be decoded";
        };
    }

    /**
     * One page's text blocks and image blocks in reading order, {@code order}
     * counted from 0: each image goes before the first text block that starts below
     * its top — but never before the note that opens a unit mid-page, whose order
     * is negative.
     */
    static List<Block> merge(List<TextBlock> text, List<Block> images) {
        if (images.isEmpty()) {
            return List.copyOf(text);
        }
        List<Block> sorted = new ArrayList<>(images);
        sorted.sort((a, b) -> Float.compare(a.y(), b.y())); // stable: drawing order among equals
        List<Block> merged = new ArrayList<>(text.size() + sorted.size());
        int t = 0;
        if (!text.isEmpty() && text.getFirst().order() < 0) {
            merged.add(text.getFirst());
            t = 1;
        }
        int i = 0;
        while (t < text.size() || i < sorted.size()) {
            if (i < sorted.size() && (t >= text.size() || text.get(t).y() > sorted.get(i).y())) {
                merged.add(sorted.get(i++));
            } else {
                merged.add(text.get(t++));
            }
        }
        List<Block> numbered = new ArrayList<>(merged.size());
        for (int n = 0; n < merged.size(); n++) {
            numbered.add(withOrder(merged.get(n), n));
        }
        return numbered;
    }

    private static Block withOrder(Block block, int order) {
        return switch (block) {
            case TextBlock b -> new TextBlock(b.page(), b.y(), order, b.text(), b.heading());
            case ImageBlock b -> new ImageBlock(b.page(), b.y(), order, b.imageId(), b.w(), b.h(), b.caption(),
                    b.origin());
            default -> block;
        };
    }
}
