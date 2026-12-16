/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.ExtractedImage;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.ImageSink;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PdfStructureExtractor — embedded images in a unit's blocks")
class PdfStructureExtractorImagesTest {

    private final ExtractionLimits limits = ExtractionLimits.defaults();

    /** What the sink saw. */
    private static final class RecordingSink implements ImageSink {
        final List<ExtractedImage> accepted = new ArrayList<>();
        final List<String> notExtracted = new ArrayList<>();
        Function<ExtractedImage, Kept> answer = image -> Kept.KEPT;

        @Override
        public Kept accept(ExtractedImage image) {
            accepted.add(image);
            return answer.apply(image);
        }

        @Override
        public void notExtracted(int page, String reason) {
            notExtracted.add(page + ":" + reason);
        }
    }

    private static DocumentUnit pages(int first, int last) {
        return new DocumentUnit("u1", null, 1, null, first, last, 0, 0, 0, 0);
    }

    private static BlockOptions.Images images(RecordingSink sink, int maxPerUnit, int minEdgePx, Set<String> repeated) {
        return new BlockOptions.Images(maxPerUnit, ImageLimits.DEFAULT_MAX_EDGE_PX, minEdgePx,
                ImageLimits.DEFAULT_MAX_PIXELS, repeated, sink);
    }

    private List<Block> blocks(PdfStructureExtractor extractor, byte[] pdf, DocumentUnit unit,
                               BlockOptions.Images images) {
        return extractor.blocks(pdf, unit, BlockOptions.withImages(images), limits);
    }

    private Set<String> repeated(byte[] pdf) {
        return Set.copyOf(new PdfStructureExtractor().imageCensus(pdf, limits).repeatedImages());
    }

    /**
     * {@code page:T:text} or {@code page:I:imageId:caption} per block, in order.
     */
    private static List<String> outline(List<Block> blocks) {
        return blocks.stream().map(block -> switch (block) {
            case TextBlock text -> text.page() + ":T:" + text.text().lines().findFirst().orElse("");
            case ImageBlock image -> image.page() + ":I:" + image.imageId() + ":" + image.caption();
            default -> block.toString();
        }).toList();
    }

    @Nested
    @DisplayName("reading order and filters")
    class Order {

        @Test
        @DisplayName("images stand at their reading position, captioned; logo, rule and icon are left out")
        void positionsAndFilters() {
            byte[] pdf = PdfFixtures.figures(3);
            var sink = new RecordingSink();

            List<Block> blocks = blocks(new PdfStructureExtractor(), pdf, pages(1, 1),
                    images(sink, 20, ImageFilters.DEFAULT_MIN_EDGE_PX, repeated(pdf)));

            assertEquals(List.of("1:T:Fig. 7 A photo", "1:I:i-1-2:Fig. 7 A photo", "1:T:Intro text on page 1",
                    "1:I:i-1-3:Figure 1: Revenue by region", "1:T:Figure 1: Revenue by region",
                    "1:T:After the figure on page 1"), outline(blocks));
            for (int i = 0; i < blocks.size(); i++) {
                assertEquals(i, blocks.get(i).order(), "orders count up from 0 after the merge");
            }
            assertEquals(List.of("i-1-2", "i-1-3"), sink.accepted.stream().map(ExtractedImage::imageId).toList());
        }

        @Test
        @DisplayName("the embedded JPEG reaches the sink byte for byte")
        void passThrough() {
            byte[] pdf = PdfFixtures.figures(2);
            var sink = new RecordingSink();

            blocks(new PdfStructureExtractor(), pdf, pages(1, 1), images(sink, 20, 48, repeated(pdf)));

            ExtractedImage photo = sink.accepted.getFirst();
            assertEquals("i-1-2", photo.imageId());
            assertTrue(photo.passThrough());
            assertEquals("image/jpeg", photo.mimeType());
            assertArrayEquals(PdfFixtures.photoJpeg(), photo.bytes());
            ImageBlock block = (ImageBlock) blocks(new PdfStructureExtractor(), pdf, pages(1, 1),
                    images(new RecordingSink(), 20, 48, repeated(pdf))).get(1);
            assertEquals(PdfFixtures.PHOTO_WIDTH, block.w());
            assertEquals(PdfFixtures.PHOTO_HEIGHT, block.h());
            assertEquals(ImageBlock.Origin.EMBEDDED, block.origin());
        }

        @Test
        @DisplayName("without the repeated set the logo comes in; a lower minimum edge lets the icon in")
        void filtersAreTheOptions() {
            byte[] pdf = PdfFixtures.figures(3);
            var sink = new RecordingSink();

            blocks(new PdfStructureExtractor(), pdf, pages(1, 1), images(sink, 20, 8, Set.of()));

            assertEquals(List.of("i-1-1", "i-1-2", "i-1-3", "i-1-5"),
                    sink.accepted.stream().map(ExtractedImage::imageId).toList(), "the rule stays out by its shape");
        }

        @Test
        @DisplayName("a stream drawn twice in a unit is decoded and handed to the sink once, and gives two blocks naming it")
        void decodedOnce() {
            byte[] pdf = PdfFixtures.figures(2);
            var decodes = new AtomicInteger();
            var normalizer = new ImageNormalizer((placement, subsampling) -> {
                decodes.incrementAndGet();
                return new BufferedImage(100, 80, BufferedImage.TYPE_INT_RGB);
            });
            var sink = new RecordingSink();

            List<Block> blocks = blocks(new PdfStructureExtractor(normalizer), pdf, pages(2, 2),
                    images(sink, 20, 48, repeated(pdf)));

            assertEquals(1, decodes.get());
            // The second draw names the image the sink was given: it is stored once.
            assertEquals(List.of("2:T:Intro text on page 2", "2:I:i-2-2:Figure 2: Revenue by region",
                    "2:T:Figure 2: Revenue by region", "2:T:After the figure on page 2", "2:I:i-2-2:null"),
                    outline(blocks));
        }

        @Test
        @DisplayName("text only, nothing is collected or decoded and no image block appears")
        void textOnly() {
            byte[] pdf = PdfFixtures.figures(2);
            var decodes = new AtomicInteger();
            var normalizer = new ImageNormalizer((placement, subsampling) -> {
                decodes.incrementAndGet();
                return null;
            });

            List<Block> blocks = new PdfStructureExtractor(normalizer).blocks(pdf, pages(1, 2),
                    BlockOptions.textOnly(), limits);

            assertTrue(blocks.stream().allMatch(TextBlock.class::isInstance));
            assertEquals(0, decodes.get());
        }
    }

    @Nested
    @DisplayName("placeholders")
    class Placeholders {

        @Test
        @DisplayName("past maxPerUnit the rest are placeholders with their captions, never decoded")
        void maxPerUnit() {
            byte[] pdf = PdfFixtures.figures(2);
            var decodes = new AtomicInteger();
            var normalizer = new ImageNormalizer((placement, subsampling) -> {
                decodes.incrementAndGet();
                return new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
            });
            var sink = new RecordingSink();

            List<Block> blocks = blocks(new PdfStructureExtractor(normalizer), pdf, pages(1, 1),
                    images(sink, 1, 48, repeated(pdf)));

            assertEquals(0, decodes.get(), "the photo passes through; the figure is over the limit");
            assertInstanceOf(ImageBlock.class, blocks.get(1));
            TextBlock placeholder = assertInstanceOf(TextBlock.class, blocks.get(3));
            assertEquals("[Image on page 1 (Figure 1: Revenue by region) not included: this part's limit of 1 image "
                    + "was reached.]", placeholder.text());
            assertFalse(placeholder.heading());
        }

        @Test
        @DisplayName("an image the sink does not keep is a placeholder giving the sink's reason")
        void sinkRefuses() {
            byte[] pdf = PdfFixtures.figures(2);
            var sink = new RecordingSink();
            sink.answer = image -> ImageSink.Kept.refused("the file has reached its limit of stored views");

            List<Block> blocks = blocks(new PdfStructureExtractor(), pdf, pages(1, 1), images(sink, 20, 48,
                    repeated(pdf)));

            assertTrue(blocks.stream().noneMatch(ImageBlock.class::isInstance));
            assertEquals("[Image on page 1 (Fig. 7 A photo) not included: the file has reached its limit of stored "
                    + "views.]", ((TextBlock) blocks.get(1)).text());
        }

        @Test
        @DisplayName("an image the normalizer refuses is a placeholder, and the sink hears the reason")
        void normalizerRefuses() {
            byte[] pdf = PdfFixtures.singleImage("/Width 100 /Height 100 /BitsPerComponent 8 /ColorSpace /DeviceRGB",
                    new byte[64], "/JPXDecode");
            var sink = new RecordingSink();

            List<Block> blocks = blocks(new PdfStructureExtractor(), pdf, pages(1, 1), images(sink, 20, 48, Set.of()));

            assertEquals(List.of("1:T:[Image on page 1 not included: its format (JPEG 2000, or a kind of JBIG2 not "
                    + "read here) cannot be decoded.]"), outline(blocks));
            assertEquals(List.of("1:UNSUPPORTED_FORMAT"), sink.notExtracted);
            assertTrue(sink.accepted.isEmpty());
        }
    }

    @Nested
    @DisplayName("the image census")
    class Census {

        @Test
        @DisplayName("finds the logo by its raw bytes and counts figures per page, decoding nothing")
        void census() {
            byte[] pdf = PdfFixtures.figures(3);

            PdfStructureExtractor.ImageCensus census = new PdfStructureExtractor().imageCensus(pdf, limits);

            assertEquals(3, census.repeatedImages().size(), "logo, rule and icon: each one stream drawn on every page");
            assertArrayEquals(new int[]{2, 2, 1}, census.figuresPerPage());
            assertEquals(5, census.figures(1, 3));
            assertEquals(2, census.figures(2, 2));
            assertFalse(census.truncated());
        }

        @Test
        @DisplayName("on a one-page document nothing is repeated: being on 100 % of one page is not recurring")
        void onePage() {
            PdfStructureExtractor.ImageCensus census = new PdfStructureExtractor().imageCensus(PdfFixtures.figures(1),
                    limits);

            assertEquals(List.of(), census.repeatedImages());
            assertArrayEquals(new int[]{3}, census.figuresPerPage(), "logo, photo and figure");
        }

        @Test
        @DisplayName("a document without images counts nothing")
        void none() {
            PdfStructureExtractor.ImageCensus census = new PdfStructureExtractor().imageCensus(PdfFixtures.plain(2),
                    limits);

            assertEquals(List.of(), census.repeatedImages());
            assertArrayEquals(new int[]{0, 0}, census.figuresPerPage());
        }
    }
}
