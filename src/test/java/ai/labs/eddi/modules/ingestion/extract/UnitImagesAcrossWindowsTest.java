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
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a unit read in windows carries across them: an image stream taken once,
 * however many windows draw it, and one decode allowance for the unit's images
 * rather than one per window.
 */
@DisplayName("UnitImages — across the windows of one unit")
class UnitImagesAcrossWindowsTest {

    @TempDir
    Path dir;

    private PdfWindowReader.Options reading;

    @BeforeEach
    void setUp() throws IOException {
        reading = PdfWindowReader.Options.of(Files.createDirectories(dir.resolve("scratch")), null, null);
    }

    private static final class RecordingSink implements ImageSink {
        final List<String> calls = new ArrayList<>();

        @Override
        public Kept accept(ExtractedImage image) {
            calls.add("accept " + image.imageId() + " p" + image.page() + " " + image.width() + "x" + image.height());
            return Kept.KEPT;
        }

        @Override
        public void notExtracted(int page, String reason) {
            calls.add("notExtracted p" + page + " " + reason);
        }
    }

    private static BlockOptions images(ImageSink sink, int maxPerUnit) {
        return BlockOptions.withImages(new BlockOptions.Images(maxPerUnit, ImageLimits.DEFAULT_MAX_EDGE_PX,
                ImageFilters.DEFAULT_MIN_EDGE_PX, ImageLimits.DEFAULT_MAX_PIXELS, Set.of(), sink));
    }

    private static DocumentUnit pages(int first, int last) {
        return new DocumentUnit("u1", null, 1, null, first, last, 0, 0, 0, 0);
    }

    /** A normalizer that counts its decodes and decodes nothing. */
    private static ImageNormalizer counting(AtomicInteger decodes) {
        return new ImageNormalizer((placement, subsampling) -> {
            decodes.incrementAndGet();
            return new BufferedImage(120, 90, BufferedImage.TYPE_INT_RGB);
        });
    }

    @Test
    @DisplayName("the same image on page 1 and page 3, in windows of two pages, is decoded and handed to the sink once")
    void sameStreamInTwoWindowsDecodedOnce() {
        byte[] pdf = sharedFigure();
        Path file = PdfFixtures.writeTo(dir.resolve("shared.pdf"), pdf);
        DocumentUnit unit = pages(1, 3);

        var arrayDecodes = new AtomicInteger();
        var arraySink = new RecordingSink();
        List<Block> expected = new PdfStructureExtractor(counting(arrayDecodes)).blocks(pdf, unit,
                images(arraySink, 20), null);
        assertEquals(1, arrayDecodes.get(), "one window: one decode");
        assertEquals(List.of("accept i-1-1 p1 120x90"), arraySink.calls);

        for (int windowPages : new int[]{1, 2, 3}) {
            var decodes = new AtomicInteger();
            var sink = new RecordingSink();
            List<Block> actual = new PdfStructureExtractor(counting(decodes)).blocks(file, unit, images(sink, 20),
                    null, reading, windowPages);
            assertEquals(1, decodes.get(), "decodes in windows of " + windowPages);
            assertEquals(arraySink.calls, sink.calls, "sink calls in windows of " + windowPages);
            assertEquals(expected, actual, "blocks in windows of " + windowPages);
        }
        List<ImageBlock> figures = expected.stream().filter(ImageBlock.class::isInstance).map(ImageBlock.class::cast)
                .toList();
        assertEquals(3, figures.size(), "page 1 twice, page 3 once: " + expected);
        for (ImageBlock figure : figures) {
            assertEquals("i-1-1", figure.imageId(), "every draw names the image the sink was given");
            assertEquals(120, figure.w());
        }
        assertEquals(List.of(1, 1, 3), figures.stream().map(Block::page).toList());
    }

    @Test
    @DisplayName("a repeated draw still counts against maxPerUnit, in one window or several")
    void repeatedDrawCountsAgainstMaxPerUnit() {
        byte[] pdf = sharedFigure();
        Path file = PdfFixtures.writeTo(dir.resolve("shared.pdf"), pdf);

        var arraySink = new RecordingSink();
        List<Block> expected = new PdfStructureExtractor(counting(new AtomicInteger())).blocks(pdf, pages(1, 3),
                images(arraySink, 2), null);
        assertTrue(lastImageText(expected).contains("this part's limit of 2 images was reached"),
                expected.toString());
        var sink = new RecordingSink();
        assertEquals(expected, new PdfStructureExtractor(counting(new AtomicInteger())).blocks(file, pages(1, 3),
                images(sink, 2), null, reading, 2));
        assertEquals(arraySink.calls, sink.calls);
    }

    @Test
    @DisplayName("an image the sink refused is a placeholder again where it is drawn again, without asking the sink")
    void refusalRemembered() {
        byte[] pdf = sharedFigure();
        Path file = PdfFixtures.writeTo(dir.resolve("shared.pdf"), pdf);
        var asked = new AtomicInteger();
        ImageSink refusing = image -> {
            asked.incrementAndGet();
            return ImageSink.Kept.refused("the shelf is full");
        };

        List<Block> blocks = new PdfStructureExtractor(counting(new AtomicInteger())).blocks(file, pages(1, 3),
                images(refusing, 20), null, reading, 1);
        assertEquals(1, asked.get());
        long placeholders = blocks.stream().filter(TextBlock.class::isInstance).map(TextBlock.class::cast)
                .filter(block -> block.text().endsWith("not included: the shelf is full.]")).count();
        assertEquals(3, placeholders, blocks.toString());
    }

    @Test
    @DisplayName("one decode allowance for the unit: past it the remaining images are placeholders and the text goes on")
    void decodeAllowanceAcrossWindows() {
        // Six pages, each with its own 200 × 200 RGB figure: 120,000 bytes decoded
        // each. The unit's allowance is 400 KB (twice the 200 KB per-stream bound);
        // each window has a roomy budget of its own, so only the unit's allowance
        // can stop an image.
        byte[] pdf = distinctFigures(6);
        Path file = PdfFixtures.writeTo(dir.resolve("figures.pdf"), pdf);
        var limits = new ExtractionLimits(200_000, 500, 5_000, 64, 200 * 1024);
        assertEquals(400 * 1024, limits.maxDecodedBytes());
        var roomy = new ExtractionLimits(200_000, 500, 5_000, 64, 64L * 1024 * 1024);
        var tight = PdfWindowReader.Options.of(reading.scratchDir(), roomy, null);
        var extractor = new PdfStructureExtractor();

        List<Block> reference = null;
        for (int windowPages : new int[]{1, 2}) {
            var sink = new RecordingSink();
            List<Block> blocks = extractor.blocks(file, pages(1, 6), images(sink, 20), limits, tight, windowPages);
            long kept = blocks.stream().filter(ImageBlock.class::isInstance).count();
            long over = blocks.stream().filter(TextBlock.class::isInstance).map(TextBlock.class::cast)
                    .filter(block -> block.text().contains(UnitImages.OVER_ALLOWANCE)).count();
            // 120,000 × 4 passes 409,600: the fourth image is the last one decoded.
            assertEquals(4, kept, "kept in windows of " + windowPages + ": " + blocks);
            assertEquals(6, kept + over, "every figure is a block or a placeholder: " + blocks);
            assertTrue(blocks.stream().anyMatch(block -> block instanceof TextBlock text
                    && text.text().contains("Text on page 6")), "the text read goes on: " + blocks);
            assertEquals(kept, sink.calls.stream().filter(call -> call.startsWith("accept")).count(), sink.calls.toString());
            assertEquals(List.of("notExtracted p5 OVER_BUDGET", "notExtracted p6 OVER_BUDGET"),
                    sink.calls.stream().filter(call -> call.startsWith("notExtracted")).toList(),
                    "the images past the allowance are reported as over the decode budget");
            if (reference == null) {
                reference = blocks;
            } else {
                assertEquals(reference, blocks, "the same in windows of " + windowPages);
            }
        }
        // With a roomy allowance every figure is kept, window by window.
        List<Block> all = extractor.blocks(file, pages(1, 6), images(new RecordingSink(), 20), roomy, tight, 1);
        assertEquals(6, all.stream().filter(ImageBlock.class::isInstance).count(), all.toString());
    }

    private static String lastImageText(List<Block> blocks) {
        return blocks.stream().filter(TextBlock.class::isInstance).map(TextBlock.class::cast).map(TextBlock::text)
                .filter(text -> text.startsWith("[Image")).reduce((a, b) -> b).orElse("");
    }

    /**
     * Three pages: one 120 × 90 figure drawn twice on page 1 and once on page 3;
     * page 2 has text only.
     */
    static byte[] sharedFigure() {
        try (var document = new PDDocument()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            PDImageXObject figure = LosslessFactory.createFromImage(document, noise(120, 90, 7));
            for (int p = 1; p <= 3; p++) {
                var page = new PDPage(PDRectangle.LETTER);
                document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    text(content, font, "Text on page " + p);
                    if (p == 1) {
                        content.drawImage(figure, 72, 450, 240, 180);
                        content.drawImage(figure, 72, 150, 240, 180);
                    } else if (p == 3) {
                        content.drawImage(figure, 72, 450, 240, 180);
                    }
                }
            }
            return save(document);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {@code pages} pages, each with text and a 200 × 200 figure of its own. */
    static byte[] distinctFigures(int pages) {
        try (var document = new PDDocument()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (int p = 1; p <= pages; p++) {
                var page = new PDPage(PDRectangle.LETTER);
                document.addPage(page);
                PDImageXObject figure = LosslessFactory.createFromImage(document, noise(200, 200, p));
                try (var content = new PDPageContentStream(document, page)) {
                    text(content, font, "Text on page " + p);
                    content.drawImage(figure, 72, 400, 200, 200);
                }
            }
            return save(document);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void text(PDPageContentStream content, PDType1Font font, String text) throws IOException {
        content.beginText();
        content.setFont(font, 11);
        content.newLineAtOffset(72, 720);
        content.showText(text);
        content.endText();
    }

    private static BufferedImage noise(int width, int height, long seed) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var random = new Random(seed);
        for (int x = 0; x < width; x++) {
            for (int y = 0; y < height; y++) {
                image.setRGB(x, y, random.nextInt(0x1000000));
            }
        }
        return image;
    }

    private static byte[] save(PDDocument document) throws IOException {
        var out = new ByteArrayOutputStream();
        document.save(out);
        return out.toByteArray();
    }
}
