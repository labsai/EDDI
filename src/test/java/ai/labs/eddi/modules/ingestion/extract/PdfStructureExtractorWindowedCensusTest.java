/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The image census of a file read in windows equals the array read's, at every
 * window size: the same repeated images, the same figures per page, the same
 * {@code truncated}.
 */
@DisplayName("PdfStructureExtractor — the image census of a file, window by window")
class PdfStructureExtractorWindowedCensusTest {

    @TempDir
    Path dir;

    private PdfWindowReader.Options reading;
    private final PdfStructureExtractor extractor = new PdfStructureExtractor();

    @BeforeEach
    void setUp() throws IOException {
        reading = PdfWindowReader.Options.of(Files.createDirectories(dir.resolve("scratch")), null, null);
    }

    static Stream<Arguments> documents() {
        return Stream.concat(PdfStructureExtractorWindowedTest.documents().map(arguments -> Arguments.of(
                arguments.get()[0], arguments.get()[1], null)),
                Stream.of(
                        Arguments.of("figures on four pages", PdfFixtures.figures(4), null),
                        Arguments.of("figures on seven pages", PdfFixtures.figures(7), null),
                        Arguments.of("images on three pages", PdfFixtures.withImages(3), null),
                        Arguments.of("inline images", PdfFixtures.inlineImages(30, 60, 60), null),
                        Arguments.of("the shared figure", UnitImagesAcrossWindowsTest.sharedFigure(), null),
                        Arguments.of("only the first pages looked at", PdfFixtures.figures(7),
                                new ExtractionLimits(200_000, 3, 5_000, 64, 64L * 1024 * 1024)),
                        Arguments.of("the draw cap stops the listing",
                                PdfFixtures.imageBombMany(ImageLimits.DEFAULT_MAX_IMAGES + 300, 1_000, 2), null)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("documents")
    @DisplayName("the census equals the array overload's, at every window size")
    void sameCensus(String name, byte[] pdf, ExtractionLimits limits) {
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf);
        PdfStructureExtractor.ImageCensus expected = extractor.imageCensus(pdf, limits);

        for (int windowPages : new int[]{1, 2, 3, 50}) {
            assertEquals(expected, extractor.imageCensus(file, limits, reading, windowPages),
                    name + " in windows of " + windowPages);
        }
    }

    @Test
    @DisplayName("the fixtures cover what the census can say: repeated images, figures, and both kinds of truncated")
    void fixturesCoverTheCensus() {
        var figures = extractor.imageCensus(PdfFixtures.figures(4), null);
        assertFalse(figures.repeatedImages().isEmpty(), "the logo recurs");
        assertTrue(figures.figures(1, 4) > 0);
        assertFalse(figures.truncated());
        assertTrue(extractor.imageCensus(PdfFixtures.figures(7), new ExtractionLimits(200_000, 3, 5_000, 64, 64L * 1024 * 1024))
                .truncated());
        assertTrue(extractor.imageCensus(PdfFixtures.imageBombMany(ImageLimits.DEFAULT_MAX_IMAGES + 300, 1_000, 2),
                null).truncated());
    }

    @Test
    @DisplayName("ImageCensus compares its per-page counts by content")
    void censusEquality() {
        var a = new PdfStructureExtractor.ImageCensus(List.of("x"), new int[]{1, 2}, false);
        var b = new PdfStructureExtractor.ImageCensus(List.of("x"), new int[]{1, 2}, false);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, new PdfStructureExtractor.ImageCensus(List.of("x"), new int[]{1, 3}, false));
        assertNotEquals(a, new PdfStructureExtractor.ImageCensus(List.of("x"), new int[]{1, 2}, true));
        assertTrue(a.toString().contains("[1, 2]"), a.toString());
    }

    @Test
    @DisplayName("the census is read under the read deadline and the raw-byte scan, as the manifest is")
    void sameBounds() {
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), PdfFixtures.figures(3));
        var refused = assertThrows(UnreadableDocumentException.class,
                () -> extractor.imageCensus(file, null, reading.withReadDeadline(Duration.ofNanos(1)), 1));
        assertEquals(PdfWindowReader.readTooLong(Duration.ofNanos(1)), refused.getMessage());

        Path bomb = PdfFixtures.writeTo(dir.resolve("bomb.pdf"), PdfFixtures.flateBomb(8 * 1024 * 1024));
        var scanned = assertThrows(UnreadableDocumentException.class, () -> extractor.imageCensus(bomb,
                new ExtractionLimits(200_000, 500, 5_000, 64, 1024 * 1024), reading, 50));
        assertTrue(scanned.getMessage().contains("compressed stream that expands"), scanned.getMessage());
        assertThrows(IllegalArgumentException.class, () -> extractor.imageCensus(file, null, reading, 0));
    }

    @Test
    @DisplayName("the operator allowance is the read's, not each window's: windows of one page truncate as the whole read does")
    void operatorAllowanceCarriesAcrossWindows() throws IOException {
        byte[] pdf = PdfFixtures.figures(2);
        long all;
        try (PDDocument document = Loader.loadPDF(pdf)) {
            all = PdfImageCollector.collect(document, 1, 2, ImageLimits.defaults(), Instant.now().plus(Duration.ofMinutes(1))).operators();
        }
        // Each page alone fits under this cap; both together do not.
        ImageLimits tight = ImageLimits.defaults().withMaxOperators(all - 1);
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf);

        PdfStructureExtractor.ImageCensus expected = extractor.imageCensus(pdf, null, tight);
        assertTrue(expected.truncated(), "the whole read exceeds the operator cap");
        assertEquals(expected, extractor.imageCensus(file, null, reading, 2, tight));
        assertEquals(expected, extractor.imageCensus(file, null, reading, 1, tight));
    }

    @Test
    @DisplayName("a window that exceeds the operator cap once the draw cap is spent keeps truncated")
    void operatorCapAfterDrawCapIsTruncated() throws IOException {
        byte[] pdf = PdfFixtures.figures(2);
        PdfImageCollector.Collection first;
        try (PDDocument document = Loader.loadPDF(pdf)) {
            first = PdfImageCollector.collect(document, 1, 1, ImageLimits.defaults(), Instant.now().plus(Duration.ofMinutes(1)));
        }
        // Page 1 uses the draw allowance exactly; page 2 runs out of operators before
        // its first draw, so its window comes back empty and truncated.
        ImageLimits tight = ImageLimits.defaults().withMaxImages(first.images().size()).withMaxOperators(first.operators() + 2);
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf);

        assertTrue(extractor.imageCensus(pdf, null, tight).truncated());
        assertTrue(extractor.imageCensus(file, null, reading, 1, tight).truncated());
    }
}
