/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PageLayout.Line;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("CaptionFinder — the caption line next to an image")
class CaptionFinderTest {

    /**
     * An image at x 100, 200 wide, its top 300 and its bottom 400 below the page's
     * top.
     */
    private static String find(Line... lines) {
        return CaptionFinder.find(List.of(lines), 100, 300, 200, 100);
    }

    private static Line line(String text, float top) {
        return new Line(text, 100, 300, top, 10);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Figure 3: Revenue", "Fig. 3 Revenue", "Fig.3", "Abb. 2 Umsatz", "Abb.2", "Abbildung 4",
            "Table 1: Costs", "Tabelle 5", "Chart 2", "FIGURE 9", "figure 1"})
    @DisplayName("lines starting like a caption are captions — including \"Fig. 3\" and \"Abb. 2\"")
    void captionStarts(String text) {
        assertTrue(CaptionFinder.CAPTION.matcher(text).find(), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Figures show growth", "Charter of rights", "Tables are below", "See Figure 3",
            "Fig", "Abbey road"})
    @DisplayName("words that merely start with a caption word, or mention one later, are not")
    void notCaptions(String text) {
        assertFalse(CaptionFinder.CAPTION.matcher(text).find(), text);
    }

    @Test
    @DisplayName("takes the caption line just below the image")
    void below() {
        assertEquals("Figure 3: Revenue by region", find(line("Body text", 250), line("Figure 3: Revenue by region", 410)));
    }

    @Test
    @DisplayName("takes a caption line just above the image")
    void above() {
        assertEquals("Table 2: Costs", find(line("Table 2: Costs", 280)));
    }

    @Test
    @DisplayName("prefers the nearer of two, and below on a tie")
    void nearest() {
        assertEquals("Figure 1", find(line("Figure 1", 405), line("Figure 2", 425)));
        assertEquals("Figure B", find(line("Figure A", 280), line("Figure B", 410)), "both 10 points away");
    }

    @Test
    @DisplayName("ignores caption lines too far away or in another column")
    void tooFar() {
        assertNull(find(line("Figure 3", 440)), "40 points below");
        assertNull(find(line("Figure 3", 250)), "40 points above");
        assertNull(find(new Line("Figure 3", 400, 500, 410, 10)), "beside another column");
        assertNull(find(line("Revenue by region", 410)), "not a caption");
    }

    @Test
    @DisplayName("cleans a caption of control and formatting characters and cuts it to 300 characters")
    void cleaned() {
        assertEquals("Figure 1: a b", CaptionFinder.clean("Figure 1:\t a" + (char) 0x202E + "b\n"));
        String cut = CaptionFinder.clean("Figure 1 " + "x".repeat(400));
        assertEquals(300, cut.codePointCount(0, cut.length()));
        assertTrue(cut.endsWith("…"));
        String exact = "Figure 1 " + "x".repeat(291);
        assertEquals(exact, CaptionFinder.clean(exact), "exactly 300 characters are kept whole");
        assertNull(CaptionFinder.clean(" \t "));
    }
}
