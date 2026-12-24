/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("RenderTime: waiting for a thread and drawing share what the turn gives")
class RenderTimeTest {

    private static final Duration LIMIT = Duration.ofSeconds(30);

    private static Duration s(double seconds) {
        return Duration.ofMillis((long) (seconds * 1000));
    }

    @Test
    @DisplayName("outside a turn each has the operator's whole limit")
    void noTurn() {
        var time = new RenderTime(LIMIT, null);
        assertEquals(LIMIT, time.maxWait());
        assertEquals(LIMIT, time.drawingAfter(s(29)));
        assertFalse(time.shortened(time.drawingAfter(s(29))));
    }

    @Test
    @DisplayName("a turn of 60 s, half of it for this: a free thread leaves drawing the whole 30 s, and that is not shortened")
    void freeThread() {
        var time = new RenderTime(LIMIT, s(30));
        assertEquals(LIMIT, time.drawingAfter(Duration.ZERO));
        assertFalse(time.shortened(time.drawingAfter(Duration.ZERO)));
        assertEquals(s(24), time.maxWait(), "a busy server is waited for, not given up on after a few seconds");
        assertEquals(s(20), time.drawingAfter(s(10)));
        assertTrue(time.shortened(s(20)), "a page that needs 25 s did not fit, and that says nothing about it");
        assertTrue(time.shortened(s(29.9)));
    }

    @Test
    @DisplayName("limits of about 20 s: whatever the wait took, both together stay within the turn's share and within the limit")
    void withinTheShare() {
        for (double limit : new double[]{19, 20, 21}) {
            for (double total : new double[]{0, 1, 19, 20, 21, 25, 40, 200}) {
                var time = new RenderTime(s(limit), s(total));
                assertTrue(time.maxWait().compareTo(s(limit)) <= 0);
                for (double waited : new double[]{0, 0.5, 4, 15, 16, 20}) {
                    if (s(waited).compareTo(time.maxWait()) > 0) {
                        continue;
                    }
                    Duration drawing = time.drawingAfter(s(waited));
                    assertTrue(drawing.compareTo(s(limit)) <= 0);
                    assertTrue(s(waited).plus(drawing).compareTo(s(total)) <= 0, waited + " s waited, " + drawing + " of " + total);
                    assertEquals(total - waited < limit, time.shortened(drawing), waited + " s waited of " + total + ", limit " + limit);
                }
            }
        }
    }

    @Test
    @DisplayName("a page had nearly the whole limit when a tenth of it at most went to something else")
    void nearlyWhole() {
        var time = new RenderTime(LIMIT, null);
        assertTrue(time.nearlyWhole(s(30)));
        assertTrue(time.nearlyWhole(s(27)));
        assertFalse(time.nearlyWhole(s(26.9)));
        assertFalse(time.nearlyWhole(s(5)));
    }

    @Test
    @DisplayName("a time already over is none")
    void over() {
        var time = new RenderTime(LIMIT, s(-3));
        assertEquals(Duration.ZERO, time.maxWait());
        assertEquals(Duration.ZERO, time.drawingAfter(s(1)));
    }
}
