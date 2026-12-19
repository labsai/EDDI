/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Region;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Rendered;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Request;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The guards that keep a document author's page program from costing more than
 * a rendering may: inline images, image draws that fail, forms that loop, huge
 * pages, and the region finder's piece cap.
 */
@DisplayName("PDF render guards: untrusted pages are refused or marked incomplete")
class PdfRenderGuardsTest {

    private static final long MAX_PIXELS = 1_000_000;

    private interface Setup {
        void apply(PDDocument document, PDPage page) throws IOException;
    }

    private static byte[] pdf(float width, float height, byte[] content, Setup setup) throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(new PDRectangle(width, height));
            document.addPage(page);
            page.setResources(new PDResources());
            if (setup != null) {
                setup.apply(document, page);
            }
            PDStream stream = new PDStream(document);
            try (OutputStream out = stream.createOutputStream()) {
                out.write(content);
            }
            page.setContents(stream);
            var bytes = new ByteArrayOutputStream();
            document.save(bytes);
            return bytes.toByteArray();
        }
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static Rendered render(byte[] pdf, Region region, float width, float height) {
        var size = PdfPageRenderer.size(width, height, 72, 1568, MAX_PIXELS);
        var outcome = new PdfPageRenderer().render(pdf, List.of(new Request(1, region, "p-1", ImageBlock.Origin.PAGE_RENDER, size)),
                Duration.ofSeconds(60), ExtractionLimits.defaults(), MAX_PIXELS);
        var done = assertInstanceOf(RenderExecutor.Done.class, outcome);
        return ((PdfPageRenderer.Result) done.value()).images().getFirst();
    }

    private static byte[] inlineImage(String parameters, byte[] data) {
        return concat(ascii("q 100 0 0 100 50 50 cm BI " + parameters + " ID "), data, ascii("\nEI Q\n"));
    }

    // #9 inline images

    @Test
    @DisplayName("an inline image declaring more pixels than a rendering may hold is refused at BI, before decoding")
    void hugeInlineImageIsRefused() throws Exception {
        byte[] page = pdf(612, 792, inlineImage("/W 30000 /H 30000 /CS /G /BPC 8", ascii("abcd")), null);
        assertEquals(PdfPageRenderer.IMAGE_LEFT_OUT, render(page, null, 612, 792).failure());
    }

    @Test
    @DisplayName("a valid inline JPEG is drawn: its decoded samples are not read as compressed data")
    void validInlineJpegIsAccepted() throws Exception {
        var image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        var jpeg = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", jpeg);
        byte[] page = pdf(612, 792, inlineImage("/W 8 /H 8 /CS /RGB /BPC 8 /F /DCT", jpeg.toByteArray()), null);
        var rendered = render(page, null, 612, 792);
        assertNull(rendered.failure());
        assertNotNull(rendered.bytes());
    }

    // #11 incomplete renders

    @Test
    @DisplayName("an image whose draw fails leaves the rendering incomplete, so it is not stored")
    void failedImageDrawIsIncomplete() throws Exception {
        byte[] page = pdf(612, 792, ascii("q 100 0 0 100 50 50 cm /Im Do Q\n"), (document, p) -> {
            PDStream stream = new PDStream(document);
            try (OutputStream out = stream.getCOSObject().createRawOutputStream()) {
                out.write(ascii("this is not flate data"));
            }
            stream.getCOSObject().setItem(COSName.FILTER, COSName.FLATE_DECODE);
            var image = new PDImageXObject(stream, (PDResources) null);
            image.getCOSObject().setInt(COSName.WIDTH, 4);
            image.getCOSObject().setInt(COSName.HEIGHT, 4);
            image.getCOSObject().setInt(COSName.BITS_PER_COMPONENT, 8);
            image.getCOSObject().setName(COSName.COLORSPACE, "NoSuchColorSpace");
            image.getCOSObject().setName(COSName.SUBTYPE, "Image");
            p.getResources().put(COSName.getPDFName("Im"), image);
        });
        assertTrue(render(page, null, 612, 792).failure() != null, "a rendering missing an image must not be stored");
    }

    @Test
    @DisplayName("a form that draws itself is refused, and the rendering is left incomplete")
    void formCycleIsIncomplete() throws Exception {
        byte[] page = pdf(612, 792, ascii("/F Do\n"), (document, p) -> {
            PDFormXObject form = new PDFormXObject(document);
            form.setBBox(new PDRectangle(0, 0, 612, 792));
            form.setResources(new PDResources());
            form.getResources().put(COSName.getPDFName("F"), form);
            try (OutputStream out = form.getContentStream().createOutputStream()) {
                out.write(ascii("0 0 10 10 re f /F Do\n"));
            }
            p.getResources().put(COSName.getPDFName("F"), form);
        });
        assertEquals(PdfPageRenderer.IMAGE_LEFT_OUT, render(page, null, 612, 792).failure());
    }

    // #10 whole-page size

    @Test
    @DisplayName("a region of a page whose whole size is over 4x the pixel cap is refused; of an ordinary page it is drawn")
    void regionOfHugePageIsRefused() throws Exception {
        var region = new Region(100, 100, 100, 100);
        byte[] huge = pdf(14_400, 14_400, ascii("0 0 50 50 re f\n"), null);
        var refused = render(huge, region, 100, 100);
        assertNotNull(refused.failure());
        assertTrue(refused.failure().contains("too large"), refused.failure());
        byte[] ordinary = pdf(612, 792, ascii("100 600 50 50 re f\n"), null);
        assertNull(render(ordinary, region, 100, 100).failure());
    }

    // #17 and #18 region finder

    private static RuledRegionFinder.PageRegions regions(byte[] pdf) throws Exception {
        try (PDDocument document = Loader.loadPDF(pdf); var budget = PdfDecodeBudget.open(64L * 1024 * 1024)) {
            return RuledRegionFinder.find(document, 1, 1, Instant.now().plusSeconds(30)).getOrDefault(1, RuledRegionFinder.PageRegions.NONE);
        }
    }

    private static String grid() {
        var sb = new StringBuilder("0.5 w\n");
        for (int i = 0; i <= 4; i++) {
            sb.append("100 ").append(500 + i * 30).append(" m 500 ").append(500 + i * 30).append(" l S\n");
        }
        for (int i = 0; i <= 5; i++) {
            sb.append(100 + i * 80).append(" 500 m ").append(100 + i * 80).append(" 620 l S\n");
        }
        return sb.toString();
    }

    private static String strokedRectangles(int count) {
        var sb = new StringBuilder("0.5 w\n");
        for (int i = 0; i < count; i++) {
            sb.append(20 + (i % 40) * 3).append(' ').append(20 + (i / 40) * 3).append(" 20 20 re\n");
        }
        return sb.append("S\n").toString();
    }

    @Test
    @DisplayName("the region pass skips an inline image: its filters are never decoded")
    void finderSkipsInlineImages() throws Exception {
        byte[] page = pdf(612, 792, concat(ascii(grid()), inlineImage("/W 4 /H 4 /CS /G /BPC 8 /F /A85", ascii("not ascii85 at all"))), null);
        assertEquals(1, regions(page).tables().size());
    }

    @Test
    @DisplayName("the piece cap counts emitted pieces: 500 stroked rectangles (2000 pieces) keep a table, 1500 (6000) give no regions")
    void finderChargesEmittedPieces() throws Exception {
        assertFalse(regions(pdf(612, 792, ascii(grid() + strokedRectangles(500)), null)).tables().isEmpty());
        var over = regions(pdf(612, 792, ascii(grid() + strokedRectangles(1500)), null));
        assertTrue(over.tables().isEmpty() && over.figures().isEmpty(), over.toString());
    }
}