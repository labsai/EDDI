/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every reader of untrusted PDF bytes or files parses through
 * {@link BoundedPdfLoader}: the window reader, the structure reader's array
 * overloads and the slice builder get the same caps as the upload path —
 * entries, object-stream {@code /N}, cross-reference sections — and the same
 * check after the read for a refusal PDFBox swallowed.
 */
@DisplayName("BoundedPdfLoader — the one parser of every PDF reader")
class BoundedPdfLoaderEveryReaderTest {

    @TempDir
    Path dir;

    private PdfWindowReader.Options reading;
    private final PdfStructureExtractor extractor = new PdfStructureExtractor();

    @BeforeEach
    void setUp() throws IOException {
        reading = PdfWindowReader.Options.of(Files.createDirectories(dir.resolve("scratch")), null, null);
    }

    private static String declaresMore(long cap) {
        return "declares more than " + cap + " objects";
    }

    @ParameterizedTest(name = "lenient parse: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("the window reader refuses an object stream declaring a million objects, lenient or strict")
    void windowReaderRefusesObjectStreamBomb(boolean lenient) {
        Path pdf = PdfFixtures.writeTo(dir.resolve("bomb.pdf"),
                BoundedPdfLoaderTest.compressedCatalogPdf(1_000_000, false));
        var reader = new PdfWindowReader(lenient ? reading : reading.withLenientParseMaxBytes(16));

        var refused = assertTimeoutPreemptively(Duration.ofSeconds(30), () -> assertThrows(
                UnreadableDocumentException.class, () -> reader.withWindow(pdf, 1, 1, (document, window) -> null)));
        assertTrue(refused.getMessage().contains(declaresMore(PdfWindowReader.DEFAULT_MAX_XREF_ENTRIES)),
                refused.getMessage());
        Path fine = PdfFixtures.writeTo(dir.resolve("fine.pdf"), BoundedPdfLoaderTest.compressedCatalogPdf(1, false));
        reader.withWindow(fine, 1, 1, (document, window) -> null);
    }

    @ParameterizedTest(name = "lenient parse: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("the window reader refuses a file whose cap refusal PDFBox swallowed during the operation")
    void windowReaderRefusesSwallowedRefusal(boolean lenient) {
        Path pdf = PdfFixtures.writeTo(dir.resolve("swallowed.pdf"),
                BoundedPdfLoaderTest.spaceWidthInObjectStreamPdf(60));
        var options = (lenient ? reading : reading.withLenientParseMaxBytes(16)).withCaps(50, 1_000);

        // The operation reads the text, inside which PDFBox catches the refusal and
        // carries on: only the check after it can refuse the window.
        var refused = assertThrows(UnreadableDocumentException.class,
                () -> new PdfWindowReader(options).withWindow(pdf, 1, 1, BoundedPdfLoaderEveryReaderTest::text));
        assertTrue(refused.getMessage().contains(declaresMore(50)), refused.getMessage());

        Path fine = PdfFixtures.writeTo(dir.resolve("fine.pdf"), BoundedPdfLoaderTest.spaceWidthInObjectStreamPdf(1));
        String text = new PdfWindowReader(options).withWindow(fine, 1, 1, BoundedPdfLoaderEveryReaderTest::text);
        assertTrue(text.contains("Hello"), text);
    }

    @Test
    @DisplayName("the Path manifest refuses the object-stream bomb with the loader's message")
    void pathManifestRefusesObjectStreamBomb() {
        Path pdf = PdfFixtures.writeTo(dir.resolve("bomb.pdf"),
                BoundedPdfLoaderTest.compressedCatalogPdf(1_000_000, false));

        var refused = assertThrows(UnreadableDocumentException.class,
                () -> extractor.manifest(pdf, "ref", null, null, reading, 50));
        assertTrue(refused.getMessage().contains(declaresMore(PdfWindowReader.DEFAULT_MAX_XREF_ENTRIES)),
                refused.getMessage());
    }

    @Test
    @DisplayName("the upload path refuses more cross-reference sections than allowed, as the window reader does")
    void loaderRefusesTooManySections() throws IOException {
        byte[] chain = PdfWindowReaderTest.xrefChain(BoundedPdfLoader.MAX_XREF_SECTIONS + 10);

        for (boolean lenient : new boolean[]{true, false}) {
            var refused = assertThrows(UnreadableDocumentException.class,
                    () -> BoundedPdfLoader.load(new RandomAccessReadBuffer(chain), IOUtils.createMemoryOnlyStreamCache(),
                            BoundedPdfLoader.DEFAULT_MAX_XREF_ENTRIES, lenient).close());
            assertTrue(refused.getMessage().contains("more than " + BoundedPdfLoader.MAX_XREF_SECTIONS + " sections"),
                    refused.getMessage());
        }
        var text = assertThrows(UnreadableDocumentException.class,
                () -> new PdfTextExtractor().extract(chain, ExtractionLimits.defaults()));
        assertTrue(text.getMessage().contains("sections"), text.getMessage());
        BoundedPdfLoader.load(PdfWindowReaderTest.xrefChain(5), IOUtils.createMemoryOnlyStreamCache()).close();
    }

    @Test
    @DisplayName("the structure reader's array overloads refuse the object-stream bomb")
    void structureArrayRefusesObjectStreamBomb() {
        byte[] bomb = BoundedPdfLoaderTest.compressedCatalogPdf(1_000_000, false);
        var unit = new DocumentUnit("u1", null, 1, null, 1, 1, 0, 0, 0, 0);

        for (var read : new Runnable[]{() -> extractor.manifest(bomb, "ref", null, null),
                () -> extractor.blocks(bomb, unit, null, null), () -> extractor.imageCensus(bomb, null)}) {
            var refused = assertThrows(UnreadableDocumentException.class, read::run);
            assertTrue(refused.getMessage().contains(declaresMore(BoundedPdfLoader.DEFAULT_MAX_XREF_ENTRIES)),
                    refused.getMessage());
        }
        extractor.manifest(BoundedPdfLoaderTest.compressedCatalogPdf(1, false), "ref", null, null);
    }

    @Test
    @DisplayName("the structure reader's array overloads refuse a file whose refusal PDFBox swallowed")
    void structureArrayRefusesSwallowedRefusal() {
        byte[] swallowed = BoundedPdfLoaderTest.spaceWidthInObjectStreamPdf(1_000_000);
        var unit = new DocumentUnit("u1", null, 1, null, 1, 1, 0, 0, 0, 0);

        for (var read : new Runnable[]{() -> extractor.manifest(swallowed, "ref", null, null),
                () -> extractor.blocks(swallowed, unit, null, null)}) {
            var refused = assertThrows(UnreadableDocumentException.class, read::run);
            assertTrue(refused.getMessage().contains(declaresMore(BoundedPdfLoader.DEFAULT_MAX_XREF_ENTRIES)),
                    refused.getMessage());
        }
        extractor.blocks(BoundedPdfLoaderTest.spaceWidthInObjectStreamPdf(1), unit, null, null);
    }

    @Test
    @DisplayName("the slice builder refuses the object-stream bomb and a swallowed refusal")
    void sliceBuilderRefuses() throws IOException {
        var builder = new PdfSliceBuilder();
        Path work = Files.createDirectories(dir.resolve("slices"));

        for (byte[] pdf : new byte[][]{BoundedPdfLoaderTest.compressedCatalogPdf(1_000_000, false),
                BoundedPdfLoaderTest.spaceWidthInObjectStreamPdf(1_000_000)}) {
            var refused = assertThrows(UnreadableDocumentException.class,
                    () -> builder.slice(pdf, 1, 1, 10L * 1024 * 1024, work));
            assertTrue(refused.getMessage().contains(declaresMore(BoundedPdfLoader.DEFAULT_MAX_XREF_ENTRIES)),
                    refused.getMessage());
        }
        Files.delete(builder.slice(BoundedPdfLoaderTest.spaceWidthInObjectStreamPdf(1), 1, 1, 10L * 1024 * 1024, work));
    }

    /** The window's text, read as every production read reads it. */
    private static String text(PDDocument document, PdfWindowReader.Window window) throws IOException {
        var stripper = new BoundedTextStripper(window.deadline());
        stripper.allowGlyphs(1_000_000);
        stripper.setStartPage(window.firstPage());
        stripper.setEndPage(window.lastPage());
        return stripper.getText(document);
    }
}
