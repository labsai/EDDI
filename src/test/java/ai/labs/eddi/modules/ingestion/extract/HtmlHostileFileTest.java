/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.HtmlToMarkdownConverter;
import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pages whose tree takes far more memory than the page is long, and pages that
 * are long and ordinary.
 */
@DisplayName("HTML written to be large in memory")
@Timeout(120)
class HtmlHostileFileTest {

    private static final HtmlDocumentExtractor EXTRACTOR = new HtmlDocumentExtractor(new HtmlToMarkdownConverter());

    private static long allocatedBy(Runnable read) {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        read.run();
        return threads.getCurrentThreadAllocatedBytes() - before;
    }

    private static byte[] bytes(String html) {
        return html.getBytes(StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<p>x", "<b a=1><p>x", "<table><tr><td>"})
    @DisplayName("24 MB of tiny elements are refused before their tree is built")
    void tinyElements(String element) {
        byte[] page = bytes(element.repeat(24_000_000 / element.length()));

        String[] refusal = new String[1];
        long allocated = allocatedBy(() -> refusal[0] = assertThrows(UnreadableDocumentException.class,
                () -> EXTRACTOR.extract(page, ExtractionLimits.defaults())).getMessage());

        assertTrue(refusal[0].contains("too much memory"), refusal[0]);
        // The text itself, decoded, and one tree and a step.
        assertTrue(allocated < BoundedHtml.MAX_TREE_BYTES + 130L * 1024 * 1024, allocated + " bytes allocated");
    }

    @Test
    @DisplayName("a page keeps to its time limit")
    void stopsInTime() {
        byte[] page = bytes("<p>some words of text</p>".repeat(100_000));
        var error = assertThrows(UnreadableDocumentException.class,
                () -> EXTRACTOR.extract(page, ExtractionLimits.defaults().withMaxDuration(Duration.ofNanos(1))));
        assertTrue(error.getMessage().contains("took too long"), error.getMessage());
    }

    @Test
    @DisplayName("a long ordinary page is read, and so is one with its pictures inside")
    void ordinaryPages() {
        String prose = "<div class=\"text\"><p>The quick brown fox <a href=\"/x\">jumps over</a> the lazy dog, and goes on for a while.</p></div>\n";
        assertTrue(EXTRACTOR.extract(bytes("<body>" + prose.repeat(50_000)), ExtractionLimits.defaults()).startsWith("The quick brown fox"));

        String picture = "<p>before</p><img src=\"data:image/png;base64," + "A".repeat(2_000_000) + "\"><p>after</p>";
        assertTrue(EXTRACTOR.extract(bytes("<body>" + picture.repeat(8)), ExtractionLimits.defaults()).contains("after"));
    }

    @Test
    @DisplayName("parsed from bytes, a page's own charset still counts")
    void charsetFromThePage() {
        byte[] page = "<html><head><meta charset=\"windows-1252\"></head><body>caf\u00e9</body></html>".getBytes(StandardCharsets.ISO_8859_1);
        assertEquals("caf\u00e9",
                BoundedHtml.parse(page, null, "https://example.com/", ExtractionBudget.after(Duration.ofMinutes(1), "page")).body().text());
    }
}
