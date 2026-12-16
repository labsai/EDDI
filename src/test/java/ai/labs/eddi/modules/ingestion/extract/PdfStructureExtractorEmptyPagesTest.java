/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.ExtractedImage;
import ai.labs.eddi.modules.ingestion.extract.document.ImageSink;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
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
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pages with nothing to read, in a file read one page per window: a page
 * without a content stream, one whose content stream is empty, one that draws
 * but writes no text. PDFBox skips the first two without ending them, so the
 * windowed read must count them as read all the same; every Path result equals
 * the array read's.
 */
@DisplayName("PdfStructureExtractor — empty pages in windows of one page")
class PdfStructureExtractorEmptyPagesTest {

    @TempDir
    Path dir;

    private PdfWindowReader.Options reading;
    private final PdfStructureExtractor extractor = new PdfStructureExtractor();

    @BeforeEach
    void setUp() throws IOException {
        reading = PdfWindowReader.Options.of(Files.createDirectories(dir.resolve("scratch")), null, null);
    }

    /** What a page holds. */
    enum Kind {
        /** A heading, two lines of text and a figure. */
        TEXT,
        /** No {@code /Contents} at all. */
        NO_CONTENTS,
        /** A {@code /Contents} stream of zero bytes. */
        EMPTY_CONTENTS,
        /** Operators that draw nothing and write no text. */
        NO_TEXT
    }

    static Stream<Arguments> documents() {
        return Stream.of(
                Arguments.of("middle page has no content stream",
                        List.of(Kind.TEXT, Kind.NO_CONTENTS, Kind.TEXT)),
                Arguments.of("middle page has an empty content stream",
                        List.of(Kind.TEXT, Kind.EMPTY_CONTENTS, Kind.TEXT)),
                Arguments.of("last page has no content stream",
                        List.of(Kind.TEXT, Kind.TEXT, Kind.NO_CONTENTS)),
                Arguments.of("last page has an empty content stream",
                        List.of(Kind.TEXT, Kind.TEXT, Kind.EMPTY_CONTENTS)),
                Arguments.of("middle page draws but writes no text",
                        List.of(Kind.TEXT, Kind.NO_TEXT, Kind.TEXT)),
                Arguments.of("first page empty", List.of(Kind.NO_CONTENTS, Kind.TEXT, Kind.TEXT)),
                Arguments.of("two empty pages in a row, then the end",
                        List.of(Kind.TEXT, Kind.EMPTY_CONTENTS, Kind.NO_CONTENTS)),
                Arguments.of("no page has text", List.of(Kind.NO_CONTENTS, Kind.EMPTY_CONTENTS, Kind.NO_CONTENTS)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("documents")
    @DisplayName("manifest and blocks, text only and with images, equal the array read's in windows of one page")
    void sameAsTheArrayRead(String name, List<Kind> pages) {
        byte[] pdf = document(pages);
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf);

        for (SplitConfig split : new SplitConfig[]{SplitConfig.defaults(), new SplitConfig(SplitStrategy.PAGES, 1, 0, 0, 0),
                new SplitConfig(SplitStrategy.PAGES, 2, 0, 0, 0)}) {
            DocumentManifest expected = extractor.manifest(pdf, "ref", split, null);
            for (int windowPages : new int[]{1, 2}) {
                assertEquals(expected, extractor.manifest(file, "ref", split, null, reading, windowPages),
                        name + ", " + split + ", windows of " + windowPages);
            }
            for (DocumentUnit unit : expected.units()) {
                assertSameBlocks(pdf, file, unit, name + ", unit " + unit.firstPage() + "-" + unit.lastPage());
            }
        }
        // Every single page, and the whole file, as units of their own.
        for (int first = 1; first <= pages.size(); first++) {
            for (int last = first; last <= pages.size(); last++) {
                assertSameBlocks(pdf, file, new DocumentUnit("u1", null, 1, null, first, last, 0, 0, 0, 0),
                        name + ", pages " + first + "-" + last);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("documents")
    @DisplayName("an empty page's estimate is zero, and the no-text warning is the array read's")
    void emptyPagesMeasureZero(String name, List<Kind> pages) {
        byte[] pdf = document(pages);
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf);

        DocumentManifest manifest = extractor.manifest(file, "ref", new SplitConfig(SplitStrategy.PAGES, 1, 0, 0, 0),
                null, reading, 1);
        assertEquals(pages.size(), manifest.pageCount());
        assertEquals(pages.size(), manifest.units().size());
        for (int page = 1; page <= pages.size(); page++) {
            DocumentUnit unit = manifest.units().get(page - 1);
            assertEquals(page, unit.firstPage(), name);
            assertEquals(page, unit.lastPage(), name);
            assertEquals(pages.get(page - 1) == Kind.TEXT, unit.estimatedTokens() > 0, name + ", page " + page);
        }
        boolean noText = pages.stream().noneMatch(kind -> kind == Kind.TEXT);
        DocumentManifest auto = extractor.manifest(file, "ref", null, null, reading, 1);
        assertEquals(noText, auto.warnings().contains(PdfStructureExtractor.noTextWarning(pages.size(), pages.size())),
                auto.warnings().toString());
        assertEquals(extractor.manifest(pdf, "ref", null, null).warnings(), auto.warnings());
    }

    private void assertSameBlocks(byte[] pdf, Path file, DocumentUnit unit, String what) {
        List<Block> expected = extractor.blocks(pdf, unit, null, null);
        var arraySink = new RecordingSink();
        List<Block> expectedImages = extractor.blocks(pdf, unit, images(arraySink), null);
        for (int windowPages : new int[]{1, 2}) {
            assertEquals(expected, extractor.blocks(file, unit, null, null, reading, windowPages),
                    what + ", text, windows of " + windowPages);
            var windowSink = new RecordingSink();
            assertEquals(expectedImages, extractor.blocks(file, unit, images(windowSink), null, reading, windowPages),
                    what + ", images, windows of " + windowPages);
            assertEquals(arraySink.calls, windowSink.calls, what + ", sink calls, windows of " + windowPages);
        }
        for (Block block : expectedImages) {
            assertTrue(block.page() >= unit.firstPage() && block.page() <= unit.lastPage(), what + ": " + block);
        }
    }

    private static BlockOptions images(RecordingSink sink) {
        return BlockOptions.withImages(new BlockOptions.Images(20, ImageLimits.DEFAULT_MAX_EDGE_PX,
                ImageFilters.DEFAULT_MIN_EDGE_PX, ImageLimits.DEFAULT_MAX_PIXELS, Set.of(), sink));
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

    /** One page per kind, in order. */
    static byte[] document(List<Kind> kinds) {
        try (var document = new PDDocument()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (int p = 1; p <= kinds.size(); p++) {
                var page = new PDPage(PDRectangle.LETTER);
                document.addPage(page);
                switch (kinds.get(p - 1)) {
                    case TEXT -> {
                        var figure = new BufferedImage(120, 90, BufferedImage.TYPE_INT_RGB);
                        for (int x = 0; x < 120; x++) {
                            for (int y = 0; y < 90; y++) {
                                figure.setRGB(x, y, (x * 7 + y * 13 + p * 31) & 0xFFFFFF);
                            }
                        }
                        PDImageXObject image = LosslessFactory.createFromImage(document, figure);
                        try (var content = new PDPageContentStream(document, page)) {
                            content.beginText();
                            content.setFont(font, 24);
                            content.newLineAtOffset(72, 720);
                            content.showText("Heading " + p);
                            content.setFont(font, 11);
                            content.newLineAtOffset(0, -30);
                            content.showText("The first line of text on page " + p + ".");
                            content.newLineAtOffset(0, -14);
                            content.showText("The second line of text on page " + p + ".");
                            content.endText();
                            content.drawImage(image, 72, 450, 240, 180);
                        }
                    }
                    case NO_CONTENTS -> page.getCOSObject().removeItem(COSName.CONTENTS);
                    case EMPTY_CONTENTS -> {
                        COSStream empty = document.getDocument().createCOSStream();
                        try (var out = empty.createRawOutputStream()) {
                            out.flush();
                        }
                        page.getCOSObject().setItem(COSName.CONTENTS, empty);
                    }
                    case NO_TEXT -> {
                        try (var content = new PDPageContentStream(document, page)) {
                            content.saveGraphicsState();
                            content.restoreGraphicsState();
                        }
                    }
                }
            }
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
