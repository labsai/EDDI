/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer;
import ai.labs.eddi.modules.ingestion.extract.RenderExecutor;
import ai.labs.eddi.modules.ingestion.extract.RenderFixtures;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import org.apache.pdfbox.pdmodel.font.FontMappers;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.List;

/**
 * Run inside the built container image by {@link DocumentRenderContainerIT},
 * with the application's own class path: renders the vector-chart fixture with
 * the image's JDK and fonts and prints what it found. Exits 0 only when
 * rendering is available and the rendering shows both the chart's bars and the
 * text of the page.
 */
public final class DocumentRenderProbe {

    private DocumentRenderProbe() {
    }

    public static void main(String[] args) throws Exception {
        var availability = PdfPageRenderer.availability();
        System.out.println("AVAILABLE " + availability.available() + " " + availability.reason());
        for (String font : List.of("Helvetica", "Times-Roman", "Courier")) {
            var mapping = FontMappers.instance().getFontBoxFont(font, null);
            System.out.println("FONT " + font + " -> " + mapping.getFont().getName() + (mapping.isFallback() ? " (fallback)" : ""));
        }
        if (!availability.available()) {
            System.exit(2);
        }
        var size = PdfPageRenderer.size(612, 792, 110, 1568, 40_000_000);
        var outcome = new PdfPageRenderer().render(RenderFixtures.vectorChart(),
                List.of(new PdfPageRenderer.Request(1, null, "p-1", ImageBlock.Origin.PAGE_RENDER, size)), Duration.ofSeconds(60),
                ExtractionLimits.defaults(), 40_000_000);
        if (!(outcome instanceof RenderExecutor.Done<PdfPageRenderer.Result> done) || done.value() == null
                || done.value().images().getFirst().bytes() == null) {
            System.out.println("RENDER FAILED " + outcome);
            System.exit(3);
            return;
        }
        var rendered = done.value().images().getFirst();
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(rendered.bytes()));
        double scale = 110 / 72.0;
        // a bar: x 200..240, PDF y 460..570; the first line of text: x 72.., PDF y 720
        // (baseline)
        int bar = image.getRGB((int) (220 * scale), (int) ((792 - 520) * scale));
        long textInk = ink(image, (int) (72 * scale), (int) ((792 - 732) * scale), (int) (330 * scale), (int) ((792 - 716) * scale));
        System.out.println("RENDERED " + rendered.mimeType() + " " + rendered.width() + "x" + rendered.height() + " bar="
                + Integer.toHexString(bar & 0xFFFFFF) + " textInk=" + textInk);
        boolean blueBar = (bar & 0xFF) > 150 && ((bar >> 16) & 0xFF) < 100;
        if (!blueBar || textInk < 50) {
            System.out.println("RENDER WRONG");
            System.exit(4);
        }
        System.out.println("RENDER OK");
        System.exit(0);
    }

    /** Dark pixels in a rectangle. */
    private static long ink(BufferedImage image, int left, int top, int right, int bottom) {
        long dark = 0;
        for (int y = Math.max(0, top); y < Math.min(image.getHeight(), bottom); y++) {
            for (int x = Math.max(0, left); x < Math.min(image.getWidth(), right); x++) {
                int rgb = image.getRGB(x, y);
                if (((rgb >> 16) & 0xFF) + ((rgb >> 8) & 0xFF) + (rgb & 0xFF) < 3 * 100) {
                    dark++;
                }
            }
        }
        return dark;
    }
}
