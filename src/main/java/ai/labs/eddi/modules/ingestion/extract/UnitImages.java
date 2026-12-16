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
 * The pages' images are listed once, up front and without decoding
 * ({@link PdfImageCollector}). Then, for each page the text read reaches, in
 * drawing order:
 * <ol>
 * <li>small images, rules and the document's repeated images are left out
 * ({@link ImageFilters}) — never decoded to decide;</li>
 * <li>past {@link BlockOptions.Images#maxPerUnit()} the rest become
 * placeholders, undecoded;</li>
 * <li>the others are normalized ({@link ImageNormalizer}) — a stream drawn
 * twice is decoded once — and handed to the {@link ImageSink} one at a time, so
 * the unit's images are never all in memory;</li>
 * <li>a kept image becomes an {@link ImageBlock}, with its caption
 * ({@link CaptionFinder}); one the normalizer refuses, or the sink does not
 * keep, a placeholder {@link TextBlock} at its position saying why.</li>
 * </ol>
 * Single-threaded, on the thread the decode budget is armed on, while the
 * document is open.
 */
final class UnitImages {

    private final BlockOptions.Images options;
    private final ImageLimits limits;
    private final Instant deadline;
    private final ImageNormalizer normalizer;
    private final ImageFilters.Hasher hasher = new ImageFilters.Hasher();
    private final Map<Integer, List<Placement>> byPage = new TreeMap<>();
    private final Map<COSStream, Result> decoded = new IdentityHashMap<>();
    private final boolean truncated;
    private final Allowance allowance;

    /**
     * Lists the images of pages {@code firstPage..lastPage}.
     */
    UnitImages(PDDocument document, int firstPage, int lastPage, BlockOptions.Images options, Instant deadline,
            ImageNormalizer normalizer, Allowance allowance)
            throws IOException {
        this.allowance = allowance;
        this.options = options;
        this.deadline = deadline;
        this.normalizer = normalizer;
        this.limits = ImageLimits.defaults().withMaxPixels(options.maxPixels()).withMaxEdgePx(options.maxEdgePx());
        // The unit's draw allowance is what earlier windows left of it, as one pass
        // over all the pages would have it. The collector reads a limit of 0 as "the
        // default", so an empty allowance asks for one draw, and drops it.
        int remaining = allowance.remainingDraws(limits.maxImages());
        PdfImageCollector.Collection collection = PdfImageCollector.collect(document, firstPage, lastPage,
                limits.withMaxImages(Math.max(1, remaining)), deadline);
        boolean cut = collection.truncated();
        if (remaining <= 0) {
            cut = cut || !collection.images().isEmpty();
        } else {
            for (Placement placement : collection.images()) {
                byPage.computeIfAbsent(placement.page(), page -> new ArrayList<>()).add(placement);
            }
            allowance.listed += collection.images().size();
        }
        this.truncated = cut;
    }

    /**
     * What one unit's read has used of its image caps, carried across the windows
     * of a read so the caps hold for the unit and not for each window.
     */
    static final class Allowance {
        private int listed;
        private int taken;

        private int remainingDraws(int max) {
            return max - listed;
        }
    }

    /** Whether the listing stopped at a cap before the last page. */
    boolean truncated() {
        return truncated;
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
            if (allowance.taken >= options.maxPerUnit()) {
                blocks.add(placeholder(placement, caption, "this part's limit of " + options.maxPerUnit()
                        + (options.maxPerUnit() == 1 ? " image" : " images") + " was reached"));
                continue;
            }
            allowance.taken++;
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
     * its top — but never before the notes that open a page, whose orders are
     * negative.
     */
    static List<Block> merge(List<? extends Block> text, List<Block> images) {
        if (images.isEmpty()) {
            return List.copyOf(text);
        }
        List<Block> sorted = new ArrayList<>(images);
        sorted.sort((a, b) -> Float.compare(a.y(), b.y())); // stable: drawing order among equals
        List<Block> merged = new ArrayList<>(text.size() + sorted.size());
        int t = 0;
        // The notes that open the page (a column note, the mid-page note), whose orders
        // are negative, stay in front.
        while (t < text.size() && text.get(t).order() < 0) {
            merged.add(text.get(t++));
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
