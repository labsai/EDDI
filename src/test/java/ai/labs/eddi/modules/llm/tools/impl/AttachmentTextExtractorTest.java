/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.modules.ingestion.extract.BoundedPdfLoaderTest;
import ai.labs.eddi.modules.ingestion.extract.BoundedTextStripper;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor.AttachmentExtractionException;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor.PdfInfo;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.GregorianCalendar;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link AttachmentTextExtractor}.
 */
class AttachmentTextExtractorTest {

    private final AttachmentTextExtractor extractor = new AttachmentTextExtractor(10_000);

    @Test
    void shouldRefuseAPageTreeNestedTooDeeplyWithAReason() {
        byte[] pdf = PdfFixtures.deepPageTree(20_000);
        for (Executable read : List.<Executable>of(() -> extractor.extractPdfText(pdf, 100), () -> extractor.extractPdfText(pdf, 1, 1, 100),
                () -> extractor.extractPdfInfo(pdf))) {
            var refused = assertThrows(AttachmentExtractionException.class, read);
            assertTrue(refused.getMessage().contains("page tree is nested"), refused.getMessage());
        }
    }

    // ==================== canExtractText ====================

    @Nested
    class CanExtractText {

        @ParameterizedTest
        @ValueSource(strings = {
                "application/pdf", "text/plain", "text/csv", "text/markdown",
                "application/json", "application/xml", "application/csv",
                "application/yaml", "application/x-yaml", "application/x-ndjson",
                "application/ld+json", "image/svg+xml", "text/plain; charset=utf-8"})
        void shouldSupportTextLikeAndPdf(String mime) {
            assertTrue(extractor.canExtractText(mime), "should extract text for " + mime);
        }

        @ParameterizedTest
        @ValueSource(strings = {"image/png", "image/jpeg", "audio/mpeg", "video/mp4",
                "application/octet-stream", "application/zip"})
        void shouldNotSupportBinaryTypes(String mime) {
            assertFalse(extractor.canExtractText(mime), "should not extract text for " + mime);
        }

        @Test
        void shouldHandleNullMime() {
            assertFalse(extractor.canExtractText(null));
        }
    }

    @Nested
    class ProtectedPdf {

        @Test
        void textOfAPdfWithAnOwnerPasswordSaysThatItIsNotAll() throws Exception {
            byte[] pdf = PdfFixtures.ownerProtected(PdfFixtures.plain(2), "");
            for (String text : List.of(extractor.extractPdfText(pdf), extractor.extractPdfText(pdf, 1, 1, 0),
                    extractor.extractPdfTextInReadingOrder(pdf, 1, 1, 0, null))) {
                assertTrue(text.startsWith(AttachmentTextExtractor.PROTECTED_NOTE), text);
                assertTrue(text.length() > AttachmentTextExtractor.PROTECTED_NOTE.length(), "the text is still delivered");
            }
            assertFalse(extractor.extractPdfText(PdfFixtures.plain(2)).contains("protected"));
        }

        @Test
        void aPdfThatNeedsAPasswordStaysRefused() {
            byte[] pdf = PdfFixtures.ownerProtected(PdfFixtures.plain(2), "secret");
            assertThrows(AttachmentExtractionException.class, () -> extractor.extractPdfText(pdf));
        }
    }

    // ==================== Text-like extraction ====================

    @Nested
    class TextExtraction {

        @Test
        void shouldDecodePlainText() throws Exception {
            byte[] bytes = "Hello, EDDI!".getBytes(StandardCharsets.UTF_8);
            assertEquals("Hello, EDDI!", extractor.extractText(bytes, "text/plain"));
        }

        @Test
        void shouldReadTextThatIsNotUtf8() throws Exception {
            String text = "Größe;Übersicht";
            assertEquals(text, extractor.extractText(text.getBytes(Charset.forName("windows-1252")), "text/csv"), "a German Excel export");
            byte[] mark = {(byte) 0xFF, (byte) 0xFE};
            byte[] body = text.getBytes(StandardCharsets.UTF_16LE);
            byte[] utf16 = Arrays.copyOf(mark, mark.length + body.length);
            System.arraycopy(body, 0, utf16, mark.length, body.length);
            assertEquals(text, extractor.extractText(utf16, "text/plain"), "Excel's Unicode text");
            assertEquals(text, extractor.extractText(text.getBytes(StandardCharsets.UTF_8), "text/plain"));
        }

        @Test
        void shouldDecodeJson() throws Exception {
            byte[] bytes = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
            assertEquals("{\"a\":1}", extractor.extractText(bytes, "application/json"));
        }

        @Test
        void shouldDecodeTextWithCharsetParam() throws Exception {
            byte[] bytes = "csv,data\n1,2".getBytes(StandardCharsets.UTF_8);
            assertEquals("csv,data\n1,2", extractor.extractText(bytes, "text/csv; charset=utf-8"));
        }

        @Test
        void shouldReturnEmptyForNullBytes() throws Exception {
            assertEquals("", extractor.extractText(null, "text/plain"));
        }

        @Test
        void shouldReturnEmptyForEmptyBytes() throws Exception {
            assertEquals("", extractor.extractText(new byte[0], "text/plain"));
        }

        @Test
        void shouldThrowForUnsupportedType() {
            byte[] bytes = "x".getBytes(StandardCharsets.UTF_8);
            var ex = assertThrows(AttachmentExtractionException.class,
                    () -> extractor.extractText(bytes, "image/png"));
            assertTrue(ex.getMessage().contains("image/png"));
        }

        @Test
        void shouldCapTextToMaxChars() throws Exception {
            byte[] bytes = "ABCDEFGHIJ".repeat(50).getBytes(StandardCharsets.UTF_8); // 500 chars
            String result = extractor.extractText(bytes, "text/plain", 100);
            assertTrue(result.startsWith("ABCDEFGHIJ"));
            assertTrue(result.contains("[Content truncated - showing first 100 characters]"));
        }

        @Test
        void shouldUseDefaultCapWhenMaxCharsNonPositive() throws Exception {
            var smallExtractor = new AttachmentTextExtractor(20);
            byte[] bytes = "ABCDEFGHIJ".repeat(10).getBytes(StandardCharsets.UTF_8); // 100 chars
            String result = smallExtractor.extractText(bytes, "text/plain", 0);
            assertTrue(result.contains("[Content truncated - showing first 20 characters]"));
        }
    }

    // ==================== Config cap ====================

    @Test
    void nonPositiveConfiguredCapFallsBackToDefault() {
        var ex = new AttachmentTextExtractor(0);
        assertEquals(AttachmentTextExtractor.DEFAULT_MAX_CHARS, ex.getDefaultMaxChars());
    }

    @Test
    void positiveConfiguredCapIsHonored() {
        var ex = new AttachmentTextExtractor(500);
        assertEquals(500, ex.getDefaultMaxChars());
    }

    // ==================== PDF extraction ====================

    @Nested
    class PdfExtraction {

        @Test
        void shouldExtractPdfTextViaGenericDispatch() throws Exception {
            byte[] pdf = createPdf("Hello EDDI World");
            String result = extractor.extractText(pdf, "application/pdf");
            assertTrue(result.contains("Hello EDDI World"), "got: " + result);
        }

        @Test
        void shouldExtractFullPdfText() throws Exception {
            byte[] pdf = createPdf("Some page content");
            String result = extractor.extractPdfText(pdf);
            assertTrue(result.contains("Some page content"));
        }

        @Test
        void shouldTruncateLongPdfText() throws Exception {
            var smallExtractor = new AttachmentTextExtractor(50);
            byte[] pdf = createPdf("ABCDEFGHIJ ".repeat(20)); // ~220 chars
            String result = smallExtractor.extractPdfText(pdf);
            assertTrue(result.contains("[Content truncated - showing first 50 characters]"), "got: " + result);
        }

        @Test
        void shouldExtractPageRange() throws Exception {
            byte[] pdf = createMultiPagePdf("First page", "Second page", "Third page");
            String result = extractor.extractPdfText(pdf, 2, 2, 10_000);
            assertTrue(result.contains("Second page"));
            assertFalse(result.contains("First page"));
            assertFalse(result.contains("Third page"));
        }

        @Test
        void shouldClampEndPageBeyondTotal() throws Exception {
            byte[] pdf = createMultiPagePdf("Page one", "Page two");
            String result = extractor.extractPdfText(pdf, 1, 99, 10_000);
            assertTrue(result.contains("Page one"));
            assertTrue(result.contains("Page two"));
        }

        @Test
        void shouldThrowWhenStartPageOutOfRange() throws Exception {
            byte[] pdf = createPdf("only page");
            var ex = assertThrows(AttachmentExtractionException.class,
                    () -> extractor.extractPdfText(pdf, 5, 10, 10_000));
            assertTrue(ex.getMessage().contains("out of range"));
        }

        @Test
        void shouldExtractPdfInfo() throws Exception {
            byte[] pdf = createPdfWithMetadata("My Title", "Jane Author", "The Subject", "The Creator");
            PdfInfo info = extractor.extractPdfInfo(pdf);
            assertEquals(1, info.numberOfPages());
            assertEquals("My Title", info.title());
            assertEquals("Jane Author", info.author());
            assertEquals("The Subject", info.subject());
            assertEquals("The Creator", info.creator());
            assertNotNull(info.creationDate());
        }

        @Test
        void shouldExtractPdfInfoWithoutMetadata() throws Exception {
            byte[] pdf = createPdf("bare");
            PdfInfo info = extractor.extractPdfInfo(pdf);
            assertEquals(1, info.numberOfPages());
            assertNull(info.title());
            assertNull(info.author());
        }

        @Test
        void shouldThrowOnCorruptPdf() {
            byte[] notAPdf = "this is not a pdf".getBytes(StandardCharsets.UTF_8);
            assertThrows(AttachmentExtractionException.class, () -> extractor.extractPdfText(notAPdf));
        }

        @Test
        void shouldThrowOnCorruptPdfInfo() {
            byte[] notAPdf = "still not a pdf".getBytes(StandardCharsets.UTF_8);
            assertThrows(AttachmentExtractionException.class, () -> extractor.extractPdfInfo(notAPdf));
        }
    }

    // ==================== Decode budgets (security review M11)
    // ====================

    @Nested
    class DecodeBudgets {

        private static final long ONE_MB = 1024L * 1024;

        @Test
        void shouldRefuseAFlateStreamThatExpandsPastTheCap() throws Exception {
            var bounded = new AttachmentTextExtractor(10_000, 500, ONE_MB);
            byte[] bomb = pdfWithFlateContents(3 * (int) ONE_MB);
            assertTrue(bomb.length < 100_000, "the bomb is small on disk: " + bomb.length);

            var e = assertThrows(AttachmentExtractionException.class, () -> bounded.extractPdfText(bomb));
            assertTrue(e.getMessage().contains("expands to more than"), e.getMessage());
            assertThrows(AttachmentExtractionException.class, () -> bounded.extractPdfText(bomb, 1, 1, 10_000));
            assertThrows(AttachmentExtractionException.class, () -> bounded.extractPdfInfo(bomb));
        }

        @Test
        void shouldRefuseStreamsThatTogetherExpandPastTheDocumentBudget() throws Exception {
            // each stream passes the per-stream pre-scan; together they pass twice the cap
            var bounded = new AttachmentTextExtractor(10_000, 500, ONE_MB);
            int each = (int) (ONE_MB * 9 / 10);
            byte[] pdf = pdfWithFlateContents(each, each, each);

            var e = assertThrows(AttachmentExtractionException.class, () -> bounded.extractPdfText(pdf));
            assertTrue(e.getMessage().contains("expands to more than 2 MB"), e.getMessage());
        }

        @Test
        void shouldStillReadAnOrdinaryPdfUnderTheBudget() throws Exception {
            var bounded = new AttachmentTextExtractor(10_000, 500, ONE_MB);
            assertTrue(bounded.extractPdfText(createPdf("small and fine")).contains("small and fine"));
        }

        @Test
        void shouldApplyThePageCapToAPageRange() throws Exception {
            var twoPages = new AttachmentTextExtractor(10_000, 2, ONE_MB);
            byte[] pdf = createMultiPagePdf("Alpha page", "Bravo page", "Charlie page", "Delta page", "Echo page");

            String result = twoPages.extractPdfText(pdf, 2, 5, 10_000);

            assertTrue(result.contains("Bravo page"), result);
            assertTrue(result.contains("Charlie page"), result);
            assertFalse(result.contains("Delta page"), "only maxPages pages are read from the start page: " + result);
            assertFalse(result.contains("Echo page"), result);
        }
    }

    @Nested
    class WorkBudget {

        @Test
        void extractionPastTheOperatorBudgetIsRefused() throws Exception {
            // Repeated references to an unfiltered form spend no decode budget; the
            // stripper's own operator count is what bounds the interpretation work.
            try (PDDocument document = Loader.loadPDF(createMultiPagePdf("one", "two", "three"))) {
                var stripper = new BoundedTextStripper(5, Duration.ofMinutes(1));

                var e = assertThrows(IOException.class, () -> stripper.getText(document));
                assertTrue(e.getMessage().contains("content operators"), e.getMessage());
            }
        }

        @Test
        void interruptedExtractionStops() throws Exception {
            try (PDDocument document = Loader.loadPDF(createPdf("hello"))) {
                var stripper = new BoundedTextStripper(Long.MAX_VALUE, Duration.ofMinutes(1));
                Thread.currentThread().interrupt();
                try {
                    var e = assertThrows(IOException.class, () -> stripper.getText(document));
                    assertTrue(e.getMessage().contains("interrupted"), e.getMessage());
                } finally {
                    Thread.interrupted();
                }
            }
        }

        @Test
        void repeatedUnfilteredContentReferencesSpendTheDecodeBudget() throws Exception {
            // One unfiltered 200 KB stream referenced 16 times from /Contents: nothing is
            // decoded through a counted filter, yet PDFBox parses all 3.2 MB of it.
            var bounded = new AttachmentTextExtractor(10_000, 500, 1024L * 1024);
            byte[] pdf = pdfWithRepeatedUnfilteredContent(200 * 1024, 16);

            var e = assertThrows(AttachmentExtractionException.class, () -> bounded.extractPdfText(pdf));
            assertTrue(e.getMessage().contains("expands to more than 2 MB"), e.getMessage());
        }

        @Test
        void aPageOutsideTheRequestedRangeIsNotCharged() throws Exception {
            // Page 1 would spend the whole document budget; only page 2 is asked for.
            var bounded = new AttachmentTextExtractor(10_000, 500, 1024L * 1024);
            byte[] pdf = pdfWithHeavyPageThenText(200 * 1024, 16, "Bravo page");

            assertTrue(bounded.extractPdfText(pdf, 2, 2, 10_000).contains("Bravo page"));
            assertThrows(AttachmentExtractionException.class, () -> bounded.extractPdfText(pdf, 1, 2, 10_000),
                    "the heavy page is still charged when it is requested");
        }

        @Test
        void glyphAllowanceStopsLayoutAndKeepsWhatWasLaidOut() throws Exception {
            try (PDDocument document = Loader.loadPDF(createMultiPagePdf("Alpha page", "Bravo page"))) {
                var stripper = new BoundedTextStripper(Long.MAX_VALUE, Duration.ofMinutes(1), 3);

                String text = stripper.getText(document);

                assertTrue(text.contains("Alp"), text);
                assertFalse(text.contains("Alpha"), text);
                assertFalse(text.contains("Bravo"), "no page is read past the allowance: " + text);
            }
        }

        @Test
        void textLongerThanTheCapIsStillCappedNotRefused() throws Exception {
            String result = new AttachmentTextExtractor(10_000).extractPdfText(createMultiPagePdf("Alpha page", "Bravo page"), 5);

            assertTrue(result.startsWith("Alpha"), result);
            assertTrue(result.contains("Content truncated"), result);
        }

        @Test
        void ordinaryDocumentsStillExtract() throws Exception {
            assertTrue(new AttachmentTextExtractor(10_000).extractPdfText(createPdf("hello budget"), 10_000).contains("hello budget"));
        }
    }

    // ==================== Helpers ====================

    /**
     * One page whose content streams are FlateDecode-compressed runs of spaces
     * (valid, empty page content) of the given decoded sizes, after a line of text
     * — a deflate bomb in miniature.
     */
    private static byte[] pdfWithFlateContents(int... decodedSizes) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var page = new PDPage();
            doc.addPage(page);
            List<PDStream> contents = new ArrayList<>();
            for (int size : decodedSizes) {
                var stream = new PDStream(doc);
                try (OutputStream os = stream.createOutputStream(COSName.FLATE_DECODE)) {
                    byte[] spaces = new byte[size];
                    Arrays.fill(spaces, (byte) ' ');
                    os.write(spaces);
                }
                contents.add(stream);
            }
            page.setContents(contents);
            doc.save(out);
            return out.toByteArray();
        }
    }

    /**
     * One page whose /Contents references the same unfiltered stream
     * {@code references} times.
     */
    private static byte[] pdfWithRepeatedUnfilteredContent(int size, int references) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var page = new PDPage();
            doc.addPage(page);
            var stream = new PDStream(doc);
            try (OutputStream os = stream.createOutputStream()) {
                byte[] spaces = new byte[size];
                Arrays.fill(spaces, (byte) ' ');
                os.write(spaces);
            }
            List<PDStream> contents = new ArrayList<>();
            for (int i = 0; i < references; i++) {
                contents.add(stream);
            }
            page.setContents(contents);
            doc.save(out);
            return out.toByteArray();
        }
    }

    /**
     * Page 1 references one unfiltered stream {@code references} times; page 2
     * carries {@code text}.
     */
    private static byte[] pdfWithHeavyPageThenText(int size, int references, String text) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var heavy = new PDPage();
            doc.addPage(heavy);
            var stream = new PDStream(doc);
            try (OutputStream os = stream.createOutputStream()) {
                byte[] spaces = new byte[size];
                Arrays.fill(spaces, (byte) ' ');
                os.write(spaces);
            }
            List<PDStream> contents = new ArrayList<>();
            for (int i = 0; i < references; i++) {
                contents.add(stream);
            }
            heavy.setContents(contents);
            var page = new PDPage();
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText(text);
                cs.endText();
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static byte[] createPdf(String text) throws Exception {
        return createMultiPagePdf(text);
    }

    private static byte[] createMultiPagePdf(String... texts) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String text : texts) {
                var page = new PDPage();
                doc.addPage(page);
                try (var cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.newLineAtOffset(50, 700);
                    cs.showText(text);
                    cs.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    /**
     * A ~150-byte cross-reference stream declaring two billion entries. Unbounded,
     * PDFBox stores every one and exhausts a 256 MB heap in seconds.
     */
    @Nested
    class CrossReferenceBomb {

        private static final byte[] BOMB = ("%PDF-1.5\n1 0 obj\n<</Type /XRef /W [0 0 0] /Size 2000000000 /Length 1>>"
                + "stream\nX\nendstream\nendobj\nstartxref\n9\n%%EOF\n").getBytes(StandardCharsets.ISO_8859_1);

        private void assertRefused(Executable call) {
            var refused = assertTimeoutPreemptively(Duration.ofSeconds(30),
                    () -> assertThrows(AttachmentExtractionException.class, call));
            assertTrue(refused.getMessage().contains("declares more than"), refused.getMessage());
        }

        @Test
        void extractPdfTextRefusesIt() {
            assertRefused(() -> extractor.extractPdfText(BOMB));
        }

        @Test
        void extractPdfPageRangeRefusesIt() {
            assertRefused(() -> extractor.extractPdfText(BOMB, 1, 1, 1_000));
        }

        @Test
        void extractPdfInfoRefusesIt() {
            assertRefused(() -> extractor.extractPdfInfo(BOMB));
        }

        /**
         * An object stream over the cap, first read inside
         * {@code PDFont.getSpaceWidth()}, which catches the refusal and carries on.
         */
        private static final byte[] SWALLOWED = BoundedPdfLoaderTest.spaceWidthInObjectStreamPdf(1_000_000);

        @Test
        void extractPdfTextRefusesAFileWhoseRefusalPdfBoxSwallowed() throws Exception {
            assertRefused(() -> extractor.extractPdfText(SWALLOWED));
            assertTrue(extractor.extractPdfText(BoundedPdfLoaderTest.spaceWidthInObjectStreamPdf(1)).contains("Hello"));
        }

        @Test
        void extractPdfPageRangeRefusesAFileWhoseRefusalPdfBoxSwallowed() {
            assertRefused(() -> extractor.extractPdfText(SWALLOWED, 1, 1, 1_000));
        }
    }

    private static byte[] createPdfWithMetadata(String title, String author,
                                                String subject, String creator)
            throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var page = new PDPage();
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText("content");
                cs.endText();
            }
            var info = doc.getDocumentInformation();
            info.setTitle(title);
            info.setAuthor(author);
            info.setSubject(subject);
            info.setCreator(creator);
            info.setCreationDate(GregorianCalendar.from(
                    ZonedDateTime.of(2025, 1, 15, 10, 30, 0, 0, ZoneId.of("UTC"))));
            doc.setDocumentInformation(info);
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("a read that must end by a time already past does not read")
    void aPageReadEndsByTheGivenTime() throws Exception {
        var extractor = new AttachmentTextExtractor(50_000);
        byte[] pdf = PdfFixtures.plain(2);
        Instant past = Instant.now().minusSeconds(1);

        assertThrows(AttachmentTextExtractor.AttachmentExtractionException.class, () -> extractor.extractPdfText(pdf, 1, 2, 1_000, past));
        assertThrows(AttachmentTextExtractor.AttachmentExtractionException.class, () -> extractor.extractPdfInfo(pdf, past));
        assertEquals(2, extractor.extractPdfInfo(pdf, Instant.now().plusSeconds(60)).numberOfPages());
    }
}
