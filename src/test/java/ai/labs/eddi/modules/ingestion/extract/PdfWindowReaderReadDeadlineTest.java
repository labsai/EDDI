/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One deadline for a whole read in windows: fixed when the reader is made,
 * checked before every window, and the deadline of any window that would end
 * later. The raw-byte scan and the page-numbering pass count against it.
 */
@DisplayName("PdfWindowReader — the read deadline")
class PdfWindowReaderReadDeadlineTest {

    @TempDir
    Path dir;

    private PdfWindowReader.Options reading;
    private final PdfStructureExtractor extractor = new PdfStructureExtractor();

    @BeforeEach
    void setUp() throws IOException {
        reading = PdfWindowReader.Options.of(Files.createDirectories(dir.resolve("scratch")), null,
                Duration.ofHours(1));
    }

    private static String readTooLong(Duration deadline) {
        return PdfWindowReader.readTooLong(deadline);
    }

    @Test
    @DisplayName("windows each well inside their own deadline are refused once the read's has passed")
    void readDeadlineBoundsTheWholeRead() {
        Path pdf = PdfFixtures.writeTo(dir.resolve("plain.pdf"), PdfFixtures.plain(40));
        Duration readDeadline = Duration.ofMillis(400);
        var reader = new PdfWindowReader(reading.withReadDeadline(readDeadline));

        int read = 0;
        UnreadableDocumentException refused = null;
        for (int page = 1; page <= 40 && refused == null; page++) {
            int first = page;
            try {
                reader.withWindow(pdf, first, first, (document, window) -> {
                    sleep(Duration.ofMillis(60));
                    return null;
                });
                read++;
            } catch (UnreadableDocumentException e) {
                refused = e;
            }
        }
        assertTrue(refused != null, "40 windows of 60 ms cannot fit in a read of 400 ms");
        assertEquals(readTooLong(readDeadline), refused.getMessage());
        assertTrue(read < 40, "read " + read + " windows");
        assertTrue(refused.getMessage().contains("Ask for fewer pages"), refused.getMessage());
    }

    @Test
    @DisplayName("a window's deadline is the read's when the read ends first, and its refusal says the read ran out")
    void windowDeadlineIsTheEarlierOfTheTwo() {
        Path pdf = PdfFixtures.writeTo(dir.resolve("plain.pdf"), PdfFixtures.plain(2));
        Duration readDeadline = Duration.ofMillis(200);

        // A one-hour window in a 30-second read ends with the read.
        var roomyReader = new PdfWindowReader(reading.withReadDeadline(Duration.ofSeconds(30)));
        Instant seen = roomyReader.withWindow(pdf, 1, 1, (document, window) -> window.deadline());
        assertEquals(roomyReader.readDeadline(), seen, "a one-hour window in a 30-second read ends with the read");

        var refused = assertThrows(UnreadableDocumentException.class, () -> new PdfWindowReader(
                reading.withReadDeadline(readDeadline)).withWindow(pdf, 1, 2, (document, window) -> {
                    sleep(Duration.ofMillis(300));
                    window.requireBeforeDeadline();
                    return null;
                }));
        assertEquals(readTooLong(readDeadline), refused.getMessage());
    }

    @Test
    @DisplayName("a window's own deadline still applies when it ends before the read's")
    void ownDeadlineWhenEarlier() {
        Path pdf = PdfFixtures.writeTo(dir.resolve("plain.pdf"), PdfFixtures.plain(2));
        // A 30-second window in a 10-minute read ends on its own.
        var roomyReader = new PdfWindowReader(reading.withWindowDeadline(Duration.ofSeconds(30)));
        Instant seen = roomyReader.withWindow(pdf, 1, 1, (document, window) -> window.deadline());
        assertTrue(seen.isBefore(roomyReader.readDeadline()), "the window's own 30 seconds end first");

        var reader = new PdfWindowReader(reading.withWindowDeadline(Duration.ofMillis(100)));
        var refused = assertThrows(UnreadableDocumentException.class,
                () -> reader.withWindow(pdf, 1, 2, (document, window) -> {
                    sleep(Duration.ofMillis(200));
                    window.requireBeforeDeadline();
                    return null;
                }));
        assertEquals(PdfWindowReader.TOO_LONG, refused.getMessage(), "a window ran out, not the read");
    }

    @Test
    @DisplayName("the raw-byte scan is inside the read deadline: a manifest that cannot meet it is refused with its message")
    void preScanInsideTheReadDeadline() {
        Path pdf = PdfFixtures.writeTo(dir.resolve("plain.pdf"), PdfFixtures.plain(3));
        Duration readDeadline = Duration.ofMinutes(5);
        // Before the scan the read deadline is checked, which also stops an interrupted
        // thread: the clock may not move at all while so small a file is scanned.
        try {
            Thread.currentThread().interrupt();
            var refused = assertThrows(UnreadableDocumentException.class,
                    () -> extractor.manifest(pdf, "ref", null, null, reading.withReadDeadline(readDeadline), 50));
            assertEquals(readTooLong(readDeadline), refused.getMessage());
            Thread.currentThread().interrupt();
            var scan = assertThrows(UnreadableDocumentException.class,
                    () -> PdfStructureExtractor.preScan(pdf, null, reading.withReadDeadline(readDeadline)));
            assertEquals(readTooLong(readDeadline), scan.getMessage());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("without the raw-byte scan, the page-numbering pass is inside the read deadline")
    void prepareInsideTheReadDeadline() {
        Path pdf = PdfFixtures.writeTo(dir.resolve("plain.pdf"), PdfFixtures.plain(3));
        var unit = new DocumentUnit("u1", null, 1, null, 1, 3, 0, 0, 0, 0);
        Duration readDeadline = Duration.ofNanos(1);

        var refused = assertThrows(UnreadableDocumentException.class, () -> extractor.blocks(pdf, unit, null, null,
                reading.withReadDeadline(readDeadline), 1, false));
        assertEquals(readTooLong(readDeadline), refused.getMessage());
    }

    @Test
    @DisplayName("a roomy read deadline changes nothing: the same manifest and blocks as the array read")
    void roomyReadDeadline() {
        byte[] bytes = PdfFixtures.outlined(3, 4);
        Path pdf = PdfFixtures.writeTo(dir.resolve("outlined.pdf"), bytes);
        var unit = new DocumentUnit("u1", null, 1, null, 2, 9, 0, 0, 0, 0);

        assertEquals(extractor.manifest(bytes, "ref", null, null),
                extractor.manifest(pdf, "ref", null, null, reading, 1));
        assertEquals(extractor.blocks(bytes, unit, null, null), extractor.blocks(pdf, unit, null, null, reading, 1));
    }

    @Test
    @DisplayName("the refusal names the read deadline in minutes and what to do; options refuse a deadline that is not positive")
    void messageAndOptions() {
        String message = readTooLong(Duration.ofMinutes(10));
        assertTrue(message.contains("(10 minutes)"), message);
        assertTrue(message.contains("Ask for fewer pages at a time"), message);
        assertTrue(readTooLong(Duration.ofSeconds(5)).contains("(1 minute)"));
        assertFalse(message.contains("%"), message);
        assertEquals(PdfWindowReader.DEFAULT_READ_DEADLINE, reading.readDeadline());
        assertThrows(IllegalArgumentException.class, () -> reading.withReadDeadline(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> reading.withReadDeadline(null));
        // A deadline past the end of time is the end of time, not an overflow.
        var forever = new PdfWindowReader(reading.withReadDeadline(Duration.ofSeconds(Long.MAX_VALUE)));
        assertEquals(Instant.MAX, forever.readDeadline());
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
