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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A unit's images are the same whether its document is read whole or a window
 * of pages at a time: the same blocks, and the same calls to the sink.
 */
@DisplayName("PdfStructureExtractor — embedded images, one window or many")
class PdfStructureExtractorWindowedImagesTest {

    @TempDir
    Path dir;

    private PdfWindowReader.Options reading;
    private final PdfStructureExtractor extractor = new PdfStructureExtractor();

    @BeforeEach
    void scratch() throws IOException {
        reading = PdfWindowReader.Options.of(Files.createDirectories(dir.resolve("scratch")), null, null);
    }

    /**
     * Every call the sink saw, as text: what was accepted, and what was refused.
     */
    private static final class RecordingSink implements ImageSink {
        final List<String> calls = new ArrayList<>();

        @Override
        public Kept accept(ExtractedImage image) {
            calls.add("accept " + image.imageId() + " p" + image.page() + " " + image.mimeType() + " " + image.width()
                    + "x" + image.height() + " " + HexFormat.of().formatHex(Arrays.copyOf(image.bytes(), 16)) + " "
                    + image.bytes().length);
            return Kept.KEPT;
        }

        @Override
        public void notExtracted(int page, String reason) {
            calls.add("notExtracted p" + page + " " + reason);
        }
    }

    private static DocumentUnit pages(int first, int last) {
        return new DocumentUnit("u1", null, 1, null, first, last, 0, 0, 0, 0);
    }

    private static BlockOptions options(RecordingSink sink, int maxPerUnit, Set<String> repeated) {
        return BlockOptions.withImages(new BlockOptions.Images(maxPerUnit, ImageLimits.DEFAULT_MAX_EDGE_PX,
                ImageFilters.DEFAULT_MIN_EDGE_PX, ImageLimits.DEFAULT_MAX_PIXELS, repeated, sink));
    }

    /** The array read, then the same read in windows of 1, 2 and the whole unit. */
    private void assertSameInEveryWindow(byte[] pdf, DocumentUnit unit, int maxPerUnit, Set<String> repeated,
                                         ExtractionLimits limits) {
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf);
        var arraySink = new RecordingSink();
        List<Block> expected = extractor.blocks(pdf, unit, options(arraySink, maxPerUnit, repeated), limits);
        assertTrue(expected.stream().anyMatch(ImageBlock.class::isInstance), "the fixture has images to compare");

        for (int windowPages : new int[]{1, 2, unit.lastPage() - unit.firstPage() + 1}) {
            var windowSink = new RecordingSink();
            List<Block> actual = extractor.blocks(file, unit, options(windowSink, maxPerUnit, repeated), limits,
                    reading, windowPages);
            assertEquals(expected, actual, "blocks in windows of " + windowPages);
            assertEquals(arraySink.calls, windowSink.calls, "sink calls in windows of " + windowPages);
        }
    }

    private Set<String> repeated(byte[] pdf) {
        return Set.copyOf(extractor.imageCensus(pdf, null).repeatedImages());
    }

    @Test
    @DisplayName("every image of every page, in windows of any size")
    void allImages() {
        byte[] pdf = PdfFixtures.figures(4);
        assertSameInEveryWindow(pdf, pages(1, 4), 20, repeated(pdf), null);
    }

    @Test
    @DisplayName("maxPerUnit counts across windows: the placeholders start on the same page")
    void maxPerUnitAcrossWindows() {
        // Page 1 takes two images and page 2 two more: a limit of 3 runs out in
        // the second window when a window is one page.
        byte[] pdf = PdfFixtures.figures(4);
        assertSameInEveryWindow(pdf, pages(1, 4), 3, repeated(pdf), null);
    }

    @Test
    @DisplayName("one stream drawn on pages in different windows gives the same blocks as in one window")
    void sameStreamInTwoWindows() {
        // Without the repeated set the logo, one stream drawn on every page, is
        // taken on each page.
        assertSameInEveryWindow(PdfFixtures.figures(3), pages(1, 3), 20, Set.of(), null);
    }

    @Test
    @DisplayName("when the character allowance stops the read, images stop on the same page")
    void characterAllowance() {
        byte[] pdf = PdfFixtures.figures(4);
        assertSameInEveryWindow(pdf, pages(1, 4), 20, repeated(pdf), ExtractionLimits.defaults().withMaxCharacters(150));
    }

    @Test
    @DisplayName("a unit that starts after page 1 reads the same in windows")
    void laterUnit() {
        byte[] pdf = PdfFixtures.figures(5);
        assertSameInEveryWindow(pdf, pages(2, 5), 4, repeated(pdf), null);
    }
}
