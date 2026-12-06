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
import org.apache.pdfbox.cos.COSObjectKey;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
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
 * for it ({@code PdfStructureExtractor.BlockRead}); a document read whole is
 * one window. Each window's images are listed once, when the window is read and
 * without decoding ({@link PdfImageCollector}), into a {@link Window} that
 * holds the window's streams and is dropped with it. What carries from window
 * to window is plain data, never a PDFBox object: how much of the collector's
 * caps the unit has used, how many images it has taken, how many bytes their
 * decoding took, and what became of each image stream already taken. Then, for
 * each page the text read reaches, in drawing order:
 * <ol>
 * <li>small images, rules and the document's repeated images are left out
 * ({@link ImageFilters}) — never decoded to decide;</li>
 * <li>past {@link BlockOptions.Images#maxPerUnit()} the rest become
 * placeholders, undecoded;</li>
 * <li>an image stream the unit has already taken — drawn again on this page or
 * a later one, in this window or another — is neither decoded nor handed to the
 * sink again: the draw repeats the first draw's outcome, the {@link ImageBlock}
 * naming the image id the sink was given, or the same placeholder. Streams are
 * told apart by their object number, which is the same each time the file is
 * opened; an inline image has none and is taken at every draw;</li>
 * <li>once the images the unit decoded have taken {@code maxDecodedBytes} of
 * decode budget — the byte[] read's whole-document allowance, which a read in
 * windows would otherwise get once per window — the rest become placeholders,
 * undecoded, and reported to the sink as {@code OVER_BUDGET}; the text read
 * goes on;</li>
 * <li>the others are normalized ({@link ImageNormalizer}) within the window's
 * deadline, the earlier of its own and the read's, and handed to the
 * {@link ImageSink} one at a time, so the unit's images are never all in
 * memory;</li>
 * <li>a kept image becomes an {@link ImageBlock}, with its caption
 * ({@link CaptionFinder}); one the normalizer refuses, or the sink does not
 * keep, a placeholder {@link TextBlock} at its position saying why.</li>
 * </ol>
 * What is remembered per stream is an image id, two sizes and a reason, and
 * only for streams the unit took, so it is bounded by the collector's cap on
 * draws. Single-threaded, on the thread the decode budget is armed on; a window
 * only while its document is open.
 */
final class UnitImages {

    /** Why an image past the unit's decode allowance is not included. */
    static final String OVER_ALLOWANCE = "decoding the images of this part would take more than one read may use";

    private final BlockOptions.Images options;
    private final ImageLimits limits;
    private final ImageNormalizer normalizer;
    private final long maxDecodedBytes;
    /** What the unit's windows have used of the collector's caps. */
    private PdfImageCollector.Tally tally = PdfImageCollector.Tally.NONE;
    private int taken;
    /** Decode budget the unit's images have taken, over all its windows. */
    private long decodedBytes;
    /** What became of each image stream the unit took, by its object number. */
    private final Map<StreamKey, Outcome> outcomes = new HashMap<>();

    /**
     * @param maxDecodedBytes
     *            decode budget the unit's images may take over all its windows:
     *            {@link ExtractionLimits#maxDecodedBytes()}, as for a read of the
     *            whole document
     */
    UnitImages(BlockOptions.Images options, ImageNormalizer normalizer, long maxDecodedBytes) {
        this.options = options;
        this.normalizer = normalizer;
        this.maxDecodedBytes = maxDecodedBytes;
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
     * An image stream's object number and generation: plain data, the same however
     * often the document is opened.
     */
    private record StreamKey(long number, int generation) {
        static StreamKey of(COSStream stream) {
            COSObjectKey key = stream.getKey();
            return key == null ? null : new StreamKey(key.getNumber(), key.getGeneration());
        }
    }

    /**
     * What became of an image the unit took: kept under {@code imageId} at
     * {@code width} × {@code height}, or not included for {@code why}.
     */
    private record Outcome(String imageId, int width, int height, String why) {

        static Outcome kept(String imageId, int width, int height) {
            return new Outcome(imageId, width, height, null);
        }

        static Outcome notIncluded(String why) {
            return new Outcome(null, 0, 0, why);
        }

        Block block(Placement placement, String caption) {
            return why == null
                    ? new ImageBlock(placement.page(), placement.y(), 0, imageId, width, height, caption,
                            ImageBlock.Origin.EMBEDDED)
                    : placeholder(placement, caption, why);
        }
    }

    /**
     * One window's images. Holds the window's streams: use it only while its
     * document is open.
     */
    final class Window {
        private final Instant deadline;
        private final ImageFilters.Hasher hasher = new ImageFilters.Hasher();
        private final Map<Integer, List<Placement>> byPage = new TreeMap<>();
        /** Outcomes of streams without an object number, for this window only. */
        private final Map<COSStream, Outcome> unnumbered = new IdentityHashMap<>();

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
                Outcome known = remembered(placement);
                if (known == null) {
                    known = take(placement, page);
                    remember(placement, known);
                }
                blocks.add(known.block(placement, caption));
            }
            return Collections.unmodifiableList(blocks);
        }

        private Outcome remembered(Placement placement) {
            if (placement.inline()) {
                return null;
            }
            StreamKey key = StreamKey.of(placement.stream());
            return key == null ? unnumbered.get(placement.stream()) : outcomes.get(key);
        }

        private void remember(Placement placement, Outcome outcome) {
            if (placement.inline()) {
                return;
            }
            StreamKey key = StreamKey.of(placement.stream());
            if (key == null) {
                unnumbered.put(placement.stream(), outcome);
            } else {
                outcomes.put(key, outcome);
            }
        }

        /**
         * Decodes the image, within the unit's decode allowance, and hands it to the
         * sink: the outcome of its first draw.
         */
        private Outcome take(Placement placement, int page) {
            ImageSink sink = options.sink();
            if (decodedBytes >= maxDecodedBytes) {
                // Refused for the decode budget, as the normalizer refuses one that would
                // not fit, and counted as such.
                sink.notExtracted(page, Reason.OVER_BUDGET.name());
                return Outcome.notIncluded(OVER_ALLOWANCE);
            }
            long before = PdfDecodeBudget.remaining();
            Result result;
            try {
                result = normalizer.normalize(placement, limits, deadline);
            } finally {
                long after = PdfDecodeBudget.remaining();
                if (before >= 0 && after >= 0 && before > after) {
                    decodedBytes += before - after;
                }
            }
            if (result instanceof Refused refused) {
                sink.notExtracted(page, refused.reason().name());
                return Outcome.notIncluded(why(refused.reason()));
            }
            Encoded encoded = (Encoded) result;
            ImageSink.Kept kept = sink.accept(new ExtractedImage(placement.imageId(), page, encoded.bytes(),
                    encoded.mimeType(), encoded.width(), encoded.height(), encoded.passThrough()));
            if (kept == null || !kept.kept()) {
                return Outcome.notIncluded(
                        kept == null || kept.reason() == null ? "it could not be stored" : kept.reason());
            }
            return Outcome.kept(placement.imageId(), encoded.width(), encoded.height());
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
