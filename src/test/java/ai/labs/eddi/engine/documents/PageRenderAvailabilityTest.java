/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer;
import ai.labs.eddi.utils.LogCaptureSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PageRenderAvailability: one WARN when this server cannot render")
class PageRenderAvailabilityTest {

    @Test
    @DisplayName("unavailable: one WARN naming the reason and the two settings")
    void unavailableWarnsOnce() {
        List<String> logs = LogCaptureSupport.captureLogsOf(PageRenderAvailability.class,
                () -> assertFalse(PageRenderAvailability.report(() -> new PdfPageRenderer.Availability(false, "no fonts")).available()));
        assertEquals(1, logs.stream().filter(line -> line.contains("PDF page rendering is not available")).count(), logs.toString());
        assertTrue(logs.stream().anyMatch(line -> line.contains("no fonts") && line.contains("documents.tables.image")), logs.toString());
    }

    @Test
    @DisplayName("a probe that throws counts as unavailable")
    void throwingProbe() {
        assertFalse(PageRenderAvailability.report(() -> {
            throw new IllegalStateException("broken");
        }).available());
    }

    @Test
    @DisplayName("available: no WARN")
    void availableIsQuiet() {
        List<String> logs = LogCaptureSupport.captureLogsOf(PageRenderAvailability.class,
                () -> assertTrue(PageRenderAvailability.report(() -> new PdfPageRenderer.Availability(true, null)).available()));
        assertFalse(logs.stream().anyMatch(line -> line.contains("not available")), logs.toString());
    }
}
