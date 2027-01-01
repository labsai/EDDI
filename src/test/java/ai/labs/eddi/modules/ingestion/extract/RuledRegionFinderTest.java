/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Region;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("RuledRegionFinder: ruled tables and vector figures from the drawing operators")
class RuledRegionFinderTest {

    private static Map<Integer, RuledRegionFinder.PageRegions> find(byte[] pdf) throws Exception {
        try (PDDocument document = Loader.loadPDF(pdf); var budget = PdfDecodeBudget.open(64L * 1024 * 1024)) {
            return RuledRegionFinder.find(document, 1, document.getNumberOfPages(), Instant.now().plusSeconds(30));
        }
    }

    @Test
    @DisplayName("a ruled grid is one table region around the grid, and no figure")
    void ruledTable() throws Exception {
        var regions = find(RenderFixtures.ruledTable()).get(1);
        assertEquals(1, regions.tables().size(), regions.toString());
        assertTrue(regions.figures().isEmpty(), regions.toString());
        Region table = regions.tables().getFirst();
        // grid: x 100..500, y 500..620 in PDF units = 172..292 from the top; 4 units
        // margin
        assertEquals(96, table.x(), 1);
        assertEquals(168, table.y(), 1);
        assertEquals(408, table.width(), 1);
        assertEquals(128, table.height(), 1);
    }

    @Test
    @DisplayName("bars, a curve and axes are one figure region, and no table")
    void vectorChart() throws Exception {
        var regions = find(RenderFixtures.vectorChart()).get(1);
        assertEquals(1, regions.figures().size(), regions.toString());
        assertTrue(regions.tables().isEmpty(), regions.toString());
        Region figure = regions.figures().getFirst();
        // bars x 130..380 and a curve x 120..400, PDF y 460..640 = 152..332 from the
        // top;
        // the axes are two lone rules, which make no table
        assertTrue(figure.x() <= 120 && figure.x() + figure.width() >= 400, figure.toString());
        assertTrue(figure.y() <= 152 && figure.y() + figure.height() >= 332, figure.toString());
        assertTrue(figure.y() + figure.height() < 362, "the caption below stays outside: " + figure);
    }

    @Test
    @DisplayName("an underline is no table, and a full-page image no figure")
    void noRegions() throws Exception {
        assertTrue(find(RenderFixtures.textThenScan()).isEmpty());
    }

    @Test
    @DisplayName("a page whose forms loop stops at the deadline or the operator cap, finding nothing")
    void deadline() throws Exception {
        try (PDDocument document = Loader.loadPDF(RenderFixtures.loopingForms(400)); var budget = PdfDecodeBudget.open(1L << 30)) {
            long started = System.nanoTime();
            try {
                assertTrue(RuledRegionFinder.find(document, 1, 1, Instant.now().plusMillis(500)).isEmpty());
            } catch (UnreadableDocumentException tooLong) {
                // the deadline: as expected
            }
            assertTrue(System.nanoTime() - started < 5_000_000_000L);
        }
    }
}
