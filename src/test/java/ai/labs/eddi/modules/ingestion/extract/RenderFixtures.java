/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationSquare;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceDictionary;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Cut;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Rendered;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Request;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Result;
import ai.labs.eddi.modules.ingestion.extract.document.RenderTime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * PDFs for the page-render tests: a vector chart, a ruled table, a scanned
 * page, a page whose program loops. US Letter pages (612 × 792), Helvetica.
 */
public final class RenderFixtures {

    private RenderFixtures() {
    }

    /**
     * A renderer that plays the drawing by the rules of
     * {@link PdfPageRenderer#render}: opening and pages cost what the test says,
     * and no test waits for them.
     */
    public static final class Played {
        /** What opening the document takes of a read's time. */
        public Duration opening = Duration.ZERO;
        /** What drawing a page takes; a page not named takes a second. */
        public final Map<Integer, Duration> costs = new ConcurrentHashMap<>();
        /** Pages that fail once their time is over. */
        public final Set<Integer> broken = ConcurrentHashMap.newKeySet();
        /** The pages each read began to draw, in that order. */
        public final List<List<Integer>> reads = Collections.synchronizedList(new ArrayList<>());
        /** The time each read was given to draw in. */
        public final List<RenderTime> times = Collections.synchronizedList(new ArrayList<>());
        /** Runs once, while the next read draws; null: nothing does. */
        public Runnable meanwhile;

        public PdfStructureExtractor extractor() {
            PdfPageRenderer renderer = mock(PdfPageRenderer.class);
            doAnswer(call -> new RenderExecutor.Done<>(draw(call.getArgument(1), call.getArgument(2)))).when(renderer).render(any(byte[].class),
                    any(), any(RenderTime.class), any(), anyLong());
            return new PdfStructureExtractor(new ImageNormalizer(), renderer);
        }

        private Result draw(List<Request> requests, RenderTime time) {
            times.add(time);
            // Whole seconds: what the test passed, without what has passed since.
            Duration given = Duration.ofSeconds(Math.round(time.drawingAfter(Duration.ZERO).toMillis() / 1000.0));
            given = given.compareTo(time.limit()) >= 0 ? time.limit() : given;
            Runnable other = meanwhile;
            meanwhile = null;
            if (other != null) {
                other.run();
            }
            Duration used = opening;
            boolean drew = false;
            Cut cut = opening.compareTo(given) > 0 ? new Cut(0, given, true) : null;
            List<Rendered> all = new ArrayList<>();
            List<Integer> begun = new ArrayList<>();
            Map<Integer, Duration> failed = new HashMap<>();
            for (Request request : requests) {
                if (cut != null) {
                    all.add(Rendered.failed(request, PdfPageRenderer.OUT_OF_TIME));
                    continue;
                }
                begun.add(request.page());
                Duration cost = costs.getOrDefault(request.page(), Duration.ofSeconds(1));
                if (used.plus(cost).compareTo(given) > 0) {
                    boolean alone = !drew && used.minus(opening).multipliedBy(10).compareTo(given.minus(opening)) <= 0;
                    cut = new Cut(request.page(), given.minus(used), alone);
                    all.add(Rendered.failed(request, alone ? PdfPageRenderer.TOO_SLOW : PdfPageRenderer.OUT_OF_TIME));
                    continue;
                }
                used = used.plus(cost);
                if (broken.contains(request.page())) {
                    all.add(Rendered.failed(request, PdfPageRenderer.IMAGE_LEFT_OUT));
                    failed.put(request.page(), cost);
                } else {
                    drew = true;
                    all.add(new Rendered(request, request.imageId().getBytes(StandardCharsets.UTF_8), "image/png", 10, 10, null));
                }
            }
            reads.add(begun);
            return new Result(all, 0, given, cut, failed);
        }
    }

    /**
     * {@code pdf} with a drawing program of {@code bytes} on one page, as an array
     * of streams.
     */
    public static byte[] withHeavyPage(byte[] pdf, int page, int bytes) {
        try (PDDocument document = Loader.loadPDF(pdf); var out = new ByteArrayOutputStream()) {
            String stroke = "0.1 w 0 0 m 100 700 600 100 612 792 c 612 0 l 0 792 l h B\n";
            var stream = document.getDocument().createCOSStream();
            try (var content = stream.createOutputStream(COSName.FLATE_DECODE)) {
                content.write(stroke.repeat(bytes / stroke.length()).getBytes(StandardCharsets.US_ASCII));
            }
            var contents = new COSArray();
            contents.add(stream);
            document.getPage(page - 1).getCOSObject().setItem(COSName.CONTENTS, contents);
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @FunctionalInterface
    private interface Body {
        void build(PDDocument document) throws IOException;
    }

    private static byte[] build(Body body) {
        try (PDDocument document = new PDDocument()) {
            body.build(document);
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static PDType1Font helvetica() {
        return new PDType1Font(Standard14Fonts.FontName.HELVETICA);
    }

    private static void text(PDPageContentStream content, float x, float y, float size, String text) throws IOException {
        content.beginText();
        content.setFont(helvetica(), size);
        content.newLineAtOffset(x, y);
        content.showText(text);
        content.endText();
    }

    /**
     * One page: a paragraph, then a vector bar-and-line chart (filled bars, a
     * curve, axes) between y 450 and 650 (PDF units, so 142..342 from the top), a
     * caption "Figure 1: Revenue by quarter" under it, then more text.
     */
    public static byte[] vectorChart() {
        return build(document -> {
            var page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                text(content, 72, 720, 12, "Quarterly results are shown below.");
                drawChart(content, 100, 450);
                text(content, 100, 430, 10, "Figure 1: Revenue by quarter");
                text(content, 72, 380, 12, "The text after the chart.");
            }
        });
    }

    private static void drawChart(PDPageContentStream content, float x, float y) throws IOException {
        content.setNonStrokingColor(new Color(40, 90, 200));
        float[] heights = {60, 110, 150, 90};
        for (int i = 0; i < heights.length; i++) {
            content.addRect(x + 30 + i * 70, y + 10, 40, heights[i]);
            content.fill();
        }
        content.setStrokingColor(Color.RED);
        content.setLineWidth(2);
        content.moveTo(x + 20, y + 40);
        content.curveTo(x + 100, y + 190, x + 200, y + 20, x + 300, y + 170);
        content.stroke();
        content.setStrokingColor(Color.BLACK);
        content.setLineWidth(1);
        content.moveTo(x, y + 200);
        content.lineTo(x, y);
        content.lineTo(x + 320, y);
        content.stroke();
    }

    /**
     * One page: a paragraph, a caption "Table 2: Results", then a ruled 4 × 3 table
     * between y 500 and 620 (172..292 from the top), each cell with text.
     */
    public static byte[] ruledTable() {
        return build(document -> {
            var page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                text(content, 72, 720, 12, "The measurements follow.");
                text(content, 100, 630, 10, "Table 2: Results");
                drawTable(content, 100, 500, 4, 3, 100, 40);
                text(content, 72, 450, 12, "The text after the table.");
            }
        });
    }

    private static void drawTable(PDPageContentStream content, float x, float y, int columns, int rows, float cellWidth,
                                  float cellHeight)
            throws IOException {
        content.setLineWidth(0.75f);
        for (int r = 0; r <= rows; r++) {
            content.moveTo(x, y + r * cellHeight);
            content.lineTo(x + columns * cellWidth, y + r * cellHeight);
        }
        for (int c = 0; c <= columns; c++) {
            content.moveTo(x + c * cellWidth, y);
            content.lineTo(x + c * cellWidth, y + rows * cellHeight);
        }
        content.stroke();
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < columns; c++) {
                text(content, x + c * cellWidth + 6, y + r * cellHeight + 14, 9, "R" + (r + 1) + "C" + (c + 1));
            }
        }
    }

    /**
     * Two pages: page 1 text only, with an underline (one horizontal rule, no
     * table); page 2 a "scan": one full-page grey image with dark stripes, no text.
     */
    public static byte[] textThenScan() {
        return build(document -> {
            var first = new PDPage(PDRectangle.LETTER);
            document.addPage(first);
            try (var content = new PDPageContentStream(document, first)) {
                text(content, 72, 720, 12, "A page of text with an underlined heading.");
                content.moveTo(72, 716);
                content.lineTo(320, 716);
                content.stroke();
            }
            var scan = new PDPage(PDRectangle.LETTER);
            document.addPage(scan);
            var image = new BufferedImage(306, 396, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    image.setRGB(x, y, (y / 20) % 2 == 0 ? 0xE0E0E0 : 0x202020);
                }
            }
            PDImageXObject xObject = LosslessFactory.createFromImage(document, image);
            try (var content = new PDPageContentStream(document, scan)) {
                content.drawImage(xObject, 0, 0, 612, 792);
            }
        });
    }

    /**
     * {@code pages} scanned pages: each one full-page 300 × 400 RGB image (Flate),
     * a different pattern per page, no text.
     */
    public static byte[] scans(int pages) {
        return build(document -> {
            for (int p = 1; p <= pages; p++) {
                var page = new PDPage(PDRectangle.LETTER);
                document.addPage(page);
                var image = new BufferedImage(300, 400, BufferedImage.TYPE_INT_RGB);
                for (int y = 0; y < image.getHeight(); y++) {
                    for (int x = 0; x < image.getWidth(); x++) {
                        boolean dark = ((y / (8 + p)) + (x / 40)) % 2 == 0;
                        image.setRGB(x, y, dark ? 0x202020 : (0xE0E0E0 - p * 0x010101));
                    }
                }
                PDImageXObject xObject = LosslessFactory.createFromImage(document, image);
                try (var content = new PDPageContentStream(document, page)) {
                    content.drawImage(xObject, 0, 0, 612, 792);
                }
            }
        });
    }

    /**
     * {@code pages} pages, each with a line of text and a small ruled table, for
     * the caps.
     */
    public static byte[] tablesOnEveryPage(int pages) {
        return build(document -> {
            for (int p = 1; p <= pages; p++) {
                var page = new PDPage(PDRectangle.LETTER);
                document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    text(content, 72, 720, 12, "Page " + p + " of the tables.");
                    drawTable(content, 100, 500, 3, 2, 80, 30);
                }
            }
        });
    }

    /**
     * One page whose program draws {@code fanOut}³ tiny strokes through three
     * nested forms — a few hundred bytes that would run for hours: the page draws
     * form A {@code fanOut} times, A draws B {@code fanOut} times, B draws C
     * {@code fanOut} times, and C strokes a line. Text above it, so the page is not
     * a scan.
     */
    public static byte[] loopingForms(int fanOut) {
        return loopingForms(fanOut, false);
    }

    /**
     * {@link #loopingForms(int)}, with the loop either in the page's content or —
     * {@code inAnnotation} — only in the appearance of a square annotation, which a
     * renderer draws and a text read never runs: so the text and the region scan
     * end at once and only the render loops.
     */
    public static byte[] loopingForms(int fanOut, boolean inAnnotation) {
        return build(document -> {
            // C is cheap to decode and dear to draw: a thick dashed curve with tiny dashes,
            // so a
            // render spends its time drawing, not decoding (which the decode budget would
            // stop)
            PDFormXObject c = form(document, "q [0.5 0.5] 0 d 2 w 0 0 m 200 0 200 200 0 200 c S Q\n", null, null);
            PDFormXObject b = form(document, repeat("/C Do\n", fanOut), "C", c);
            PDFormXObject a = form(document, repeat("/B Do\n", fanOut), "B", b);
            var page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDResources resources = new PDResources();
            resources.put(COSName.getPDFName("A"), a);
            resources.put(COSName.getPDFName("F1"), helvetica());
            page.setResources(resources);
            if (inAnnotation) {
                var appearance = new PDAppearanceStream(document);
                appearance.setBBox(new PDRectangle(0, 0, 200, 200));
                var appearanceResources = new PDResources();
                appearanceResources.put(COSName.getPDFName("A"), a);
                appearance.setResources(appearanceResources);
                try (var out = appearance.getContentStream().createOutputStream(COSName.FLATE_DECODE)) {
                    out.write(repeat("/A Do\n", fanOut).getBytes(StandardCharsets.US_ASCII));
                }
                var square = new PDAnnotationSquare();
                square.setRectangle(new PDRectangle(72, 72, 200, 200));
                var dictionary = new PDAppearanceDictionary();
                dictionary.setNormalAppearance(appearance);
                square.setAppearance(dictionary);
                page.setAnnotations(List.of(square));
            }
            try (var content = new PDPageContentStream(document, page, PDPageContentStream.AppendMode.OVERWRITE, true)) {
                text(content, 72, 720, 12, "A page whose drawing never ends.");
                if (!inAnnotation) {
                    for (int i = 0; i < fanOut; i++) {
                        content.drawForm(a);
                    }
                }
            }
        });
    }

    /**
     * One page per entry, drawn by an annotation the text read never runs: it
     * strokes a dear curve that many times, so a page's drawing time grows with its
     * number; a negative number never ends.
     */
    public static byte[] slowPages(int... strokes) {
        return build(document -> {
            PDFormXObject c = form(document, "q [0.5 0.5] 0 d 2 w 0 0 m 200 0 200 200 0 200 c S Q\n", null, null);
            PDFormXObject b = form(document, repeat("/C Do\n", 1000), "C", c);
            PDFormXObject a = form(document, repeat("/C Do\n", 1000), "C", b);
            for (int i = 0; i < strokes.length; i++) {
                var page = new PDPage(PDRectangle.LETTER);
                document.addPage(page);
                var appearance = new PDAppearanceStream(document);
                appearance.setBBox(new PDRectangle(0, 0, 200, 200));
                var resources = new PDResources();
                resources.put(COSName.getPDFName("C"), strokes[i] < 0 ? a : c);
                appearance.setResources(resources);
                try (var out = appearance.getContentStream().createOutputStream(COSName.FLATE_DECODE)) {
                    out.write(repeat("/C Do\n", strokes[i] < 0 ? 1000 : strokes[i]).getBytes(StandardCharsets.US_ASCII));
                }
                var square = new PDAnnotationSquare();
                square.setRectangle(new PDRectangle(72, 72, 200, 200));
                var dictionary = new PDAppearanceDictionary();
                dictionary.setNormalAppearance(appearance);
                square.setAppearance(dictionary);
                page.setAnnotations(List.of(square));
                try (var content = new PDPageContentStream(document, page)) {
                    text(content, 72, 720, 12, "Page " + (i + 1) + ".");
                }
            }
        });
    }

    /**
     * One page of {@code width × height} user units that stacks raster-hungry work:
     * {@code depth} transparency groups nested in each other, each filling the
     * page, and a soft mask whose group sets that same soft mask again — a mask
     * that masks itself. Every group and mask costs a raster at the rendering's
     * size.
     */
    public static byte[] nestedGroupsAndSelfMask(float width, float height, int depth) {
        return build(document -> {
            var page = new PDPage(new PDRectangle(width, height));
            document.addPage(page);
            String fill = "0 0 " + width + " " + height + " re f\n";
            // the self-masking ExtGState: /SMask whose group sets /GS0 again
            COSDictionary gs = new COSDictionary();
            gs.setItem(COSName.TYPE, COSName.getPDFName("ExtGState"));
            PDFormXObject maskGroup = groupForm(document, width, height, "/GS0 gs 0.5 g " + fill);
            COSDictionary mask = new COSDictionary();
            mask.setItem(COSName.TYPE, COSName.getPDFName("Mask"));
            mask.setItem(COSName.S, COSName.getPDFName("Luminosity"));
            mask.setItem(COSName.G, maskGroup.getCOSObject());
            gs.setItem(COSName.SMASK, mask);
            COSDictionary extGStates = new COSDictionary();
            extGStates.setItem(COSName.getPDFName("GS0"), gs);
            maskGroup.getResources().getCOSObject().setItem(COSName.EXT_G_STATE, extGStates);
            // nested groups, innermost first
            PDFormXObject inner = groupForm(document, width, height, "/GS0 gs 0.2 0.4 0.8 rg " + fill);
            inner.getResources().getCOSObject().setItem(COSName.EXT_G_STATE, extGStates);
            for (int level = 1; level < depth; level++) {
                PDFormXObject outer = groupForm(document, width, height, "0.9 g " + fill + "/G Do\n");
                outer.getResources().put(COSName.getPDFName("G"), inner);
                inner = outer;
            }
            PDResources resources = new PDResources();
            resources.put(COSName.getPDFName("G"), inner);
            resources.getCOSObject().setItem(COSName.EXT_G_STATE, extGStates);
            page.setResources(resources);
            var content = new PDStream(document);
            try (var out = content.createOutputStream(COSName.FLATE_DECODE)) {
                out.write(("/G Do\n/GS0 gs " + fill).getBytes(StandardCharsets.US_ASCII));
            }
            page.setContents(content);
        });
    }

    /**
     * One page whose own content strokes {@code count} thick dashed curves with
     * tiny dashes, no form anywhere: cheap to decode (a few MB at most), dear to
     * draw. Only the drawer's per-operator check can stop it early.
     */
    public static byte[] heavyStrokes(int count) {
        return build(document -> {
            var page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            var content = new PDStream(document);
            try (var out = content.createOutputStream(COSName.FLATE_DECODE)) {
                out.write("q [0.5 0.5] 0 d 2 w\n".getBytes(StandardCharsets.US_ASCII));
                byte[] stroke = "0 0 m 600 0 600 800 0 800 c S\n".getBytes(StandardCharsets.US_ASCII);
                for (int i = 0; i < count; i++) {
                    out.write(stroke);
                }
                out.write("Q\n".getBytes(StandardCharsets.US_ASCII));
            }
            page.setContents(content);
        });
    }

    private static PDFormXObject groupForm(PDDocument document, float width, float height, String program) throws IOException {
        var form = new PDFormXObject(document);
        form.setBBox(new PDRectangle(width, height));
        form.setResources(new PDResources());
        COSDictionary group = new COSDictionary();
        group.setItem(COSName.TYPE, COSName.getPDFName("Group"));
        group.setItem(COSName.S, COSName.getPDFName("Transparency"));
        form.getCOSObject().setItem(COSName.GROUP, group);
        try (var out = form.getContentStream().createOutputStream(COSName.FLATE_DECODE)) {
            out.write(program.getBytes(StandardCharsets.US_ASCII));
        }
        return form;
    }

    private static PDFormXObject form(PDDocument document, String program, String childName, PDFormXObject child) throws IOException {
        var form = new PDFormXObject(document);
        form.setBBox(new PDRectangle(0, 0, 200, 200));
        var resources = new PDResources();
        if (child != null) {
            resources.put(COSName.getPDFName(childName), child);
        }
        form.setResources(resources);
        try (var out = form.getContentStream().createOutputStream(COSName.FLATE_DECODE)) {
            out.write(program.getBytes(StandardCharsets.US_ASCII));
        }
        return form;
    }

    private static String repeat(String s, int times) {
        return s.repeat(times);
    }
}
