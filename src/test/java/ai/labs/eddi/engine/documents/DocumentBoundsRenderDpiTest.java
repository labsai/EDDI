/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("DocumentBounds: the render DPI bound")
class DocumentBoundsRenderDpiTest {

    private static BigDecimal boundWith(String value) {
        String previous = System.getProperty(DocumentBounds.MAX_RENDER_DPI_PROPERTY);
        System.setProperty(DocumentBounds.MAX_RENDER_DPI_PROPERTY, value);
        try {
            return DocumentBounds.current().boundFor("images.renderDpi").orElseThrow();
        } finally {
            if (previous == null) {
                System.clearProperty(DocumentBounds.MAX_RENDER_DPI_PROPERTY);
            } else {
                System.setProperty(DocumentBounds.MAX_RENDER_DPI_PROPERTY, previous);
            }
        }
    }

    @Test
    @DisplayName("a zero max-dpi is the documented default of 200, an explicit positive one is kept")
    void nonPositiveFallsBack() {
        assertEquals(0, new BigDecimal(200).compareTo(boundWith("0")));
        assertEquals(0, new BigDecimal(200).compareTo(boundWith("-5")));
        assertEquals(0, new BigDecimal(150).compareTo(boundWith("150")));
    }
}