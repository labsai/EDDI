/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.text.Normalizer;
import java.text.Normalizer.Form;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UnicodeTextTest {

    private static final String COMPOSED = "Prüfbericht é.pdf";
    private static final String DECOMPOSED = Normalizer.normalize(COMPOSED, Form.NFD);

    @Test
    @DisplayName("the two spellings compare equal, ignoring case as well")
    void comparesBothSpellings() {
        assertNotEquals(COMPOSED, DECOMPOSED);
        assertEquals(COMPOSED, UnicodeText.composed(DECOMPOSED));
        assertEquals(UnicodeText.folded(COMPOSED), UnicodeText.folded(DECOMPOSED));
        assertTrue(UnicodeText.equalsIgnoreCase("PRÜFBERICHT É.pdf", DECOMPOSED));
        assertFalse(UnicodeText.equalsIgnoreCase("Prufbericht e.pdf", DECOMPOSED), "an accent is not ignored");
        assertFalse(UnicodeText.equalsIgnoreCase(null, null));
        assertNull(UnicodeText.folded(null));
    }

    @Test
    @DisplayName("a name is answered as the known names spell it; its own spelling wins, and two others are no answer")
    void asKnown() {
        assertEquals(DECOMPOSED, UnicodeText.asKnown(List.of("a.pdf", DECOMPOSED), COMPOSED));
        assertEquals(COMPOSED, UnicodeText.asKnown(List.of(DECOMPOSED, COMPOSED), COMPOSED));
        assertEquals("b.pdf", UnicodeText.asKnown(List.of("a.pdf"), "b.pdf"));
        assertEquals("b.pdf", UnicodeText.asKnown(null, "b.pdf"));
        String half = "Prüfbericht " + Normalizer.normalize("é", Form.NFD) + ".pdf";
        assertEquals(half, UnicodeText.asKnown(List.of(DECOMPOSED, COMPOSED), half));
    }
}
