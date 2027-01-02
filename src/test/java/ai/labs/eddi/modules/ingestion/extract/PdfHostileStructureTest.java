/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.engine.runtime.LogCaptureFilter;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor.AttachmentExtractionException;
import org.apache.fontbox.cmap.CMapParser;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What PDFBox builds out of a PDF is bounded, not only what the file unpacks
 * to. {@link PdfHeapTest} shows the same files on a small heap.
 */
@DisplayName("PDFs that hold more than they look like")
@Timeout(300)
class PdfHostileStructureTest {

    private static final String REFUSAL = "more objects than one document may have";

    private final AttachmentTextExtractor chat = new AttachmentTextExtractor(50_000);

    private static String extracted(byte[] pdf) {
        return new PdfTextExtractor().extract(pdf, ExtractionLimits.defaults()).strip();
    }

    @Test
    @DisplayName("each is refused by a knowledge base and by chat, for what it holds")
    void refused() {
        for (Map.Entry<String, byte[]> file : HostilePdfs.refused().entrySet()) {
            var ingested = assertThrows(UnreadableDocumentException.class, () -> extracted(file.getValue()), file.getKey());
            assertTrue(ingested.getMessage().contains(REFUSAL), file.getKey() + ": " + ingested.getMessage());
            var inChat = assertThrows(AttachmentExtractionException.class, () -> chat.extractPdfText(file.getValue()), file.getKey());
            assertTrue(inChat.getMessage().contains(REFUSAL), file.getKey() + ": " + inChat.getMessage());
        }
    }

    @Test
    @DisplayName("the page count a chat upload asks for, on a virtual thread, is refused as well")
    void pageCountOnAVirtualThread() throws Exception {
        byte[] pdf = HostilePdfs.refused().get("beside the catalog in an object stream");
        try (ExecutorService virtual = Executors.newVirtualThreadPerTaskExecutor()) {
            var refusal = virtual.submit(() -> assertThrows(AttachmentExtractionException.class, () -> chat.extractPdfInfo(pdf))).get();
            assertTrue(refusal.getMessage().contains(REFUSAL), refusal.getMessage());
            // and the limit itself does not depend on the thread
            var direct = virtual.submit(() -> assertThrows(UnreadableDocumentException.class, () -> extracted(pdf))).get();
            assertTrue(direct.getMessage().contains(REFUSAL), direct.getMessage());
        }
    }

    @Test
    @DisplayName("a page is still read when only its font is hostile, or its saved states")
    void read() {
        HostilePdfs.read().forEach((name, pdf) -> assertEquals("hi", extracted(pdf), name));
    }

    private static PdfPageRenderer.Rendered drawn(byte[] pdf) {
        var request = new PdfPageRenderer.Request(1, null, "page", ImageBlock.Origin.PAGE_RENDER,
                PdfPageRenderer.size(600, 800, 72, 1_000, 1_000_000));
        var outcome = new PdfPageRenderer().render(pdf, List.of(request), Duration.ofSeconds(60), ExtractionLimits.defaults(), 1_000_000);
        return assertInstanceOf(RenderExecutor.Done.class, outcome, outcome.toString()).value() instanceof PdfPageRenderer.Result result
                ? result.images().getFirst()
                : null;
    }

    @Test
    @DisplayName("a page is drawn without its shadings of patches, and in the box of a clip that is too detailed")
    void drawnInPart() throws IOException {
        for (Map.Entry<String, byte[]> file : HostilePdfs.drawnInPart().entrySet()) {
            var page = drawn(file.getValue());
            assertNull(page.failure(), file.getKey());
            assertEquals("hi", extracted(file.getValue()).replace("@&$", "").strip(), file.getKey());
            if (file.getKey().contains("patches")) {
                int filled = ImageIO.read(new ByteArrayInputStream(page.bytes())).getRGB(200, 700);
                assertEquals(0xFFFFFFFF, filled, "nothing is drawn where the pattern would be");
            }
        }
    }

    @Test
    @DisplayName("a page with a colour that cannot be built is not drawn, rather than drawn in other colours")
    void notDrawn() {
        for (Map.Entry<String, byte[]> file : HostilePdfs.notDrawn().entrySet()) {
            assertEquals(PdfPageRenderer.IMAGE_LEFT_OUT, drawn(file.getValue()).failure(), file.getKey());
            assertEquals("hi", extracted(file.getValue()), file.getKey());
        }
    }

    @Test
    @DisplayName("fields that share one string of megabytes are cut, and the page count does not look at them")
    void sharedStrings() throws Exception {
        for (Map.Entry<String, byte[]> file : HostilePdfs.sharedStrings().entrySet()) {
            assertEquals(1, chat.countPages(file.getValue(), null), file.getKey());
            assertEquals("hi", extracted(file.getValue()), file.getKey());
        }
        var information = chat.extractPdfInfo(HostilePdfs.sharedStrings().get(HostilePdfs.INFORMATION));
        assertEquals(PdfStrings.MAX_BYTES + 1, information.title().length());
        assertNull(information.creationDate());
    }

    @Test
    @DisplayName("text is limited by what is written, not by the glyphs that stand for it")
    void growingText() throws Exception {
        for (Map.Entry<String, byte[]> file : HostilePdfs.growing().entrySet()) {
            int length = extracted(file.getValue()).length();
            assertTrue(length <= ExtractionLimits.defaults().maxCharacters(), file.getKey() + ": " + length);
            assertTrue(chat.extractPdfText(file.getValue()).length() < 51_000, file.getKey());
        }
        assertEquals(1, BoundedTextStripper.written(null));
        assertEquals(1, BoundedTextStripper.written("a"));
        assertEquals(3, BoundedTextStripper.written("ffi"));
        assertEquals(18, BoundedTextStripper.written("\uFDFA"));
        assertEquals(1, BoundedTextStripper.written("\uFE8D"), "a letter in the form it has inside a word is one letter");
    }

    @Test
    @DisplayName("fonts that declare what fonts have are left alone")
    void honestFonts() {
        assertEquals("hi", extracted(HostilePdfs.type1("/Subrs 1 array\n")));
        assertEquals("hi", extracted(HostilePdfs.trueType(1)));
        assertEquals("hi", extracted(HostilePdfs.subroutines(3)));
    }

    @Test
    @DisplayName("a compact font of sixty thousand private dictionaries, all the same one, is not parsed")
    void compactFonts() throws IOException {
        PdfStructure structure = PdfStructure.open();
        try {
            PdfFontGuard.checked(new RandomAccessReadBuffer(compactFont(1, 1)), true, structure);
            PdfFontGuard.checked(new RandomAccessReadBuffer(compactFont(200, 300)), true, structure);
            assertThrows(IOException.class, () -> PdfFontGuard.checked(new RandomAccessReadBuffer(compactFont(60_000, 1)), true, structure));
            assertThrows(IOException.class, () -> PdfFontGuard.checked(new RandomAccessReadBuffer(compactFont(200, 65_000)), true, structure));
        } finally {
            structure.close();
        }
    }

    /** With this many private dictionaries, which share these subroutines. */
    private static byte[] compactFont(int dictionaries, int subroutines) {
        byte[] names = index(1, "ABC".getBytes(StandardCharsets.ISO_8859_1));
        byte[] strings = index(2, "Identity".getBytes(StandardCharsets.ISO_8859_1));
        byte[] glyphs = index(1, new byte[]{14});
        byte[] shared = index(subroutines, new byte[]{11});
        int glyphsAt = 4 + names.length + index(1, compactTop(0, 0, 0, 0)).length + strings.length + 2;
        int charsetAt = glyphsAt + glyphs.length;
        // the charset and the choice of a dictionary are a format and, for one glyph,
        // nothing or 0
        int privateAt = charsetAt + 3;
        byte[] dictionary = ByteBuffer.allocate(11).put((byte) 29).putInt(6).put((byte) 29).putInt(privateAt).put((byte) 18).array();
        var font = new ByteArrayOutputStream();
        font.writeBytes(new byte[]{1, 0, 4, 4});
        font.writeBytes(names);
        font.writeBytes(index(1, compactTop(charsetAt, glyphsAt, privateAt + 6 + shared.length, charsetAt + 1)));
        font.writeBytes(strings);
        font.writeBytes(new byte[2]);
        font.writeBytes(glyphs);
        font.writeBytes(new byte[3]);
        // the subroutines follow the six bytes of the private dictionary
        font.writeBytes(ByteBuffer.allocate(6).put((byte) 29).putInt(6).put((byte) 19).array());
        font.writeBytes(shared);
        font.writeBytes(index(dictionaries, dictionary));
        return font.toByteArray();
    }

    private static byte[] compactTop(int charset, int glyphs, int dictionaries, int choice) {
        ByteBuffer top = ByteBuffer.allocate(43);
        for (int value : new int[]{391, 392, 0}) {
            top.put((byte) 29).putInt(value);
        }
        return top.put((byte) 12).put((byte) 30).put((byte) 29).putInt(charset).put((byte) 15).put((byte) 29).putInt(glyphs).put((byte) 17)
                .put((byte) 29).putInt(dictionaries).put((byte) 12).put((byte) 36).put((byte) 29).putInt(choice).put((byte) 12).put((byte) 37)
                .array();
    }

    private static byte[] index(int count, byte[] entry) {
        ByteBuffer index = ByteBuffer.allocate(3 + 4 * (count + 1) + count * entry.length).putShort((short) count).put((byte) 4);
        for (int i = 0; i <= count; i++) {
            index.putInt(1 + i * entry.length);
        }
        for (int i = 0; i < count; i++) {
            index.put(entry);
        }
        return index.array();
    }

    @Test
    @DisplayName("a drawing of a million lines, a form of twenty thousand fields and a book of a thousand pages are read")
    void ordinaryDocuments() {
        String line = "12.25 700.5 m 300.75 20.125 l S ";
        assertEquals("plan", extracted(HostilePdfs.ordinary(1, page -> line.repeat(1_000_000) + "BT /F 9 Tf (plan) Tj ET", 0, 0)));
        assertEquals("form", extracted(HostilePdfs.ordinary(1, page -> "BT /F 9 Tf (form) Tj ET", 0, 20_000)));
        String words = "BT /F 9 Tf 1 0 0 1 20 700 Tm " + "[(wo) -12.5 (rd) 3.25 (s )] TJ ".repeat(300) + "ET";
        String book = extracted(HostilePdfs.ordinary(1_000, page -> words, 10, 0));
        assertTrue(book.length() >= 200_000, book.length() + " characters");
    }

    @Test
    @DisplayName("an inline image of megabytes is one operator, and read past")
    void inlineImage() {
        byte[] pixels = new byte[3_000_000];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = (byte) (i * 31 + (i >> 8));
        }
        String image = new String(pixels, StandardCharsets.ISO_8859_1).replace("EI", "EJ");
        assertEquals("hi", extracted(HostilePdfs.content("q BI /W 3000 /H 1000 /BPC 8 /CS /G ID " + image + "\nEI Q BT /F 12 Tf (hi) Tj ET")));
    }

    @Test
    @DisplayName("the time limit holds while one operator is being read")
    void deadlineInsideAnOperator() throws IOException {
        byte[] operand = ("[" + "(a)".repeat(500_000) + "]").getBytes(StandardCharsets.ISO_8859_1);
        var structure = PdfStructure.open();
        try (var budget = PdfDecodeBudget.open(1L << 30, Instant.now().minusSeconds(1));
                var reader = new PdfStructureReader(new RandomAccessReadBuffer(operand), structure, false)) {
            var late = assertThrows(UnreadableDocumentException.class, () -> {
                while (reader.read() >= 0) {
                    // as PDFBox reads the operand
                }
            });
            assertEquals(BoundedTextStripper.TOO_LONG, late.getMessage());
            assertTrue(reader.getPosition() < operand.length, "stopped inside it");
            assertFalse(budget.exceeded());
        } finally {
            structure.close();
        }
    }

    @Test
    @DisplayName("a page with a million things wrong writes a few log lines")
    void logLines() {
        AtomicInteger offered = new AtomicInteger();
        AtomicInteger written = new AtomicInteger();
        Handler handler = new Handler() {
            private final LogCaptureFilter filter = new LogCaptureFilter();

            @Override
            public void publish(LogRecord logged) {
                offered.incrementAndGet();
                if (filter.isLoggable(logged)) {
                    written.incrementAndGet();
                }
            }

            @Override
            public void flush() {
                // nothing is kept
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
        Logger pdfBox = Logger.getLogger("org.apache.pdfbox");
        pdfBox.addHandler(handler);
        pdfBox.setUseParentHandlers(false);
        try {
            assertEquals("hi", extracted(HostilePdfs.noisy()));
        } finally {
            pdfBox.removeHandler(handler);
            pdfBox.setUseParentHandlers(true);
        }
        assertTrue(offered.get() > 100_000, offered + " lines offered");
        assertEquals(PdfLogLimit.MAX_LINES, written.get());
        assertTrue(PdfLogLimit.allows("org.apache.pdfbox.Anything"), "counted only while a document is read");
    }

    @Test
    @DisplayName("names and operators of past files do not stay in the process")
    void tablesAreEmptied() throws Exception {
        String names = String.join(" ", IntStream.range(0, 400_000).mapToObj(i -> "/n" + i + " z" + i).toList());
        assertEquals("hi", extracted(HostilePdfs.content(names + " BT /F 12 Tf (hi) Tj ET")));
        for (var table : Map.of(COSName.class, "nameMap", Operator.class, "operators").entrySet()) {
            var field = table.getKey().getDeclaredField(table.getValue());
            field.setAccessible(true);
            assertTrue(((Map<?, ?>) field.get(null)).size() < 60_000, table.getValue());
        }
    }

    @Test
    @DisplayName("the method of PDFBox the range count asks for is still there")
    void rangeMethod() {
        assertTrue(Arrays.stream(CMapParser.class.getDeclaredMethods()).anyMatch(method -> PdfStructureReader.RANGES.equals(method.getName())));
    }

    @Test
    @DisplayName("the allocation counter refuses a thread it cannot count on")
    void budgetNeedsAPlatformThread() throws Exception {
        try (ExecutorService virtual = Executors.newVirtualThreadPerTaskExecutor()) {
            virtual.submit(() -> assertThrows(IllegalStateException.class, () -> ExtractionBudget.after(Duration.ofSeconds(1), "file"))).get();
        }
    }
}
