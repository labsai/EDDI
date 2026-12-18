/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.testing.ChildJvm;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The heap bound of a rendering: a page stacked with ten nested transparency
 * groups and a soft mask that masks itself, rendered at the largest size a
 * rendering may have, in a JVM with {@code -Xmx256m}. The production image runs
 * with {@code -XX:+ExitOnOutOfMemoryError}, so a render that runs out of heap
 * would restart the node. Each group and mask costs a raster of the rendering's
 * size; the group-depth cap and the edge cap keep them to a handful.
 */
@DisplayName("PdfPageRenderer — nested groups and a self-masking soft mask on a small heap")
class PdfRenderHeapTest {

    @Test
    @DisplayName("-Xmx256m: a large page of nested groups and a self-masking soft mask renders, or fails, without running out of heap")
    void nestedGroupsFitTheHeap() throws Exception {
        ChildJvm.Result result = ChildJvm.run(PdfRenderHeapProbe.class, List.of("-Xmx256m"), List.of("2000", "2000", "10"),
                Duration.ofMinutes(4));

        assertFalse(result.timedOut(), result.output());
        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.lastLine().startsWith("OK 2048x2048"), result.output());
    }
}
