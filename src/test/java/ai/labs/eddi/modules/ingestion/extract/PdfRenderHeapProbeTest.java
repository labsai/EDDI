/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("PdfRenderHeapProbe: only a finished render passes the heap check")
class PdfRenderHeapProbeTest {

    @Test
    @DisplayName("timed out and refused renders are unfinished work, an OutOfMemoryError is its own code")
    void exitCodes() {
        assertEquals(6, PdfRenderHeapProbe.exitCode(new RenderExecutor.TimedOut<>()));
        assertEquals(6, PdfRenderHeapProbe.exitCode(new RenderExecutor.Busy<>()));
        assertEquals(5, PdfRenderHeapProbe.exitCode(new RenderExecutor.Failed<>(new OutOfMemoryError())));
        assertEquals(0, PdfRenderHeapProbe.exitCode(new RenderExecutor.Failed<>(new IllegalStateException())));
        assertEquals(0, PdfRenderHeapProbe.exitCode(new RenderExecutor.Done<>(null)));
    }
}