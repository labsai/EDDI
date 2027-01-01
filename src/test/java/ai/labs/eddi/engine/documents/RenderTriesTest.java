/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("RenderTries")
class RenderTriesTest {

    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final String ROOT = "6560a1b2c3d4e5f6a7b8c9d0";

    private Instant now = Instant.parse("2026-12-24T10:00:00Z");
    private final RenderTries tries = new RenderTries(() -> now, 10);

    private static Duration seconds(long seconds) {
        return Duration.ofSeconds(seconds);
    }

    private void cut(int page, long had, boolean alone) {
        tries.cut(ROOT, page, seconds(had), seconds(had), alone, false);
    }

    private String paused(int page, long given) {
        return tries.paused(ROOT, page, seconds(given), LIMIT);
    }

    @Test
    @DisplayName("a page is left alone after two tries, one of them alone, by reads with hardly more time than that one had")
    void whenToTryAgain() {
        cut(5, 8, true);
        assertNull(paused(5, 8));
        cut(5, 6, false);
        assertNotNull(paused(5, 10), "a quarter more is not enough");
        assertNull(paused(5, 11));
        assertNull(paused(5, 30), "the whole limit decides");
        assertNull(paused(6, 8), "another page");
    }

    @Test
    @DisplayName("tries that shared their reads never pause a page, until they cost three whole limits")
    void sharedReads() {
        cut(5, 25, false);
        cut(5, 25, false);
        cut(5, 25, false);
        assertNull(paused(5, 26));
        cut(5, 25, false);
        assertNotNull(paused(5, 26));
        assertNotNull(paused(5, 30));
    }

    @Test
    @DisplayName("a page's pause ends half an hour after its last try, whatever other pages did since")
    void pauseEnds() {
        cut(5, 8, true);
        cut(5, 8, true);
        now = now.plus(Duration.ofMinutes(20));
        cut(7, 8, true);
        assertNotNull(paused(5, 8));
        now = now.plus(Duration.ofMinutes(10));
        assertNull(paused(5, 8));
        assertEquals(Duration.ZERO, tries.longest(ROOT, 5));
        assertEquals(seconds(8), tries.longest(ROOT, 7));
    }

    @Test
    @DisplayName("a document that could not be opened in time counts for all its pages")
    void opening() {
        cut(RenderTries.OPENING, 8, true);
        cut(RenderTries.OPENING, 8, true);
        assertNotNull(paused(3, 8));
    }

    @Test
    @DisplayName("four pages in a row, each with a read that kept nothing, pause the document; a kept drawing starts again")
    void documentPause() {
        for (int page : new int[]{1, 2, 2, 3}) {
            tries.cut(ROOT, page, seconds(20), seconds(20), true, true);
        }
        assertFalse(tries.documentPaused(ROOT, 12, seconds(20)), "three pages");
        tries.drawn(ROOT, 9);
        for (int page = 4; page <= 6; page++) {
            tries.cut(ROOT, page, seconds(20), seconds(20), true, true);
        }
        assertFalse(tries.documentPaused(ROOT, 12, seconds(20)), "three since the last drawing");
        tries.cut(ROOT, 7, seconds(20), seconds(20), true, true);
        assertTrue(tries.documentPaused(ROOT, 12, seconds(25)));
        assertFalse(tries.documentPaused(ROOT, 12, seconds(26)));
        tries.forget(ROOT);
        for (int page = 1; page <= 5; page++) {
            tries.cut(ROOT, page, seconds(20), seconds(20), false, page % 2 == 0);
        }
        assertFalse(tries.documentPaused(ROOT, 12, seconds(20)), "reads that kept a drawing do not count");
        assertTrue(tries.documentPaused(ROOT, 2, seconds(20)), "a document of two pages: each was cut");
        tries.forget(ROOT);
        assertFalse(tries.documentPaused(ROOT, 12, seconds(20)));
    }

    @Test
    @DisplayName("the document's pause ends half an hour after its reads, whatever was tried or failed since; more time ends it sooner")
    void documentPauseEnds() {
        for (int page = 1; page <= 4; page++) {
            tries.cut(ROOT, page, seconds(20), seconds(20), true, true);
        }
        now = now.plus(Duration.ofMinutes(20));
        for (int page = 1; page <= 4; page++) {
            tries.cut(ROOT, page, seconds(20), seconds(20), true, true);
        }
        tries.failed(ROOT, 6, seconds(1));
        assertTrue(tries.documentPaused(ROOT, 12, seconds(20)));
        now = now.plus(Duration.ofMinutes(10));
        assertFalse(tries.documentPaused(ROOT, 12, seconds(20)));
    }

    @Test
    @DisplayName("a page alone in its read cost the whole of it, whatever opening the document left for the page")
    void costOfARead() {
        for (int i = 0; i < 2; i++) {
            tries.cut(ROOT, 5, seconds(4), seconds(24), true, false);
        }
        assertEquals(seconds(4), tries.longest(ROOT, 5));
        assertNotNull(paused(5, 29), "no more than a quarter above 24");
        assertNull(paused(5, 30));
        tries.cut(ROOT, 5, seconds(4), LIMIT, true, false);
        tries.cut(ROOT, 5, seconds(4), LIMIT, true, false);
        assertNotNull(paused(5, 30), "three whole limits");
    }

    @Test
    @DisplayName("a page that failed at once comes after those never tried, and a drawing kept forgets a failed opening")
    void failedAndDrawn() {
        tries.failed(ROOT, 1, Duration.ZERO);
        assertTrue(tries.longest(ROOT, 1).isPositive());
        assertNull(paused(1, 5));
        assertTrue(tries.failedLast(ROOT, 1));
        assertFalse(tries.failedLast(ROOT, 2), "never tried");
        cut(9, 1, false);
        assertFalse(tries.failedLast(ROOT, 9), "cut");
        cut(RenderTries.OPENING, 8, true);
        cut(RenderTries.OPENING, 8, true);
        tries.drawn(ROOT, 2);
        assertNull(paused(3, 8));
        assertTrue(tries.longest(ROOT, 1).isPositive(), "the page itself is not drawn");
        cut(1, 1, false);
        assertFalse(tries.failedLast(ROOT, 1), "what counts is its last try");
    }

    @Test
    @DisplayName("of a document with very many slow pages the oldest are forgotten")
    void bounded() {
        for (int page = 1; page <= 201; page++) {
            cut(page, 1, false);
            now = now.plusMillis(1);
        }
        assertEquals(Duration.ZERO, tries.longest(ROOT, 1));
        assertEquals(seconds(1), tries.longest(ROOT, 2));
        assertEquals(seconds(1), tries.longest(ROOT, 201));
    }
}
