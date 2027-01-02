/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.testing.ChildJvm;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What one extraction may hold, whatever is in the file: files that fill each
 * limit are read in a child JVM whose whole heap is little more than
 * {@link ExtractionPool#MAX_BYTES_PER_FILE}, and which ends on the first
 * allocation that does not fit, as the container image does.
 */
@DisplayName("ExtractionHeapTest — the largest files on a small heap")
class ExtractionHeapTest {

    /** The bound, and 128 MB for the JVM and the file itself. */
    private static final long HEAP_MB = ExtractionPool.MAX_BYTES_PER_FILE / (1024 * 1024) + 128;

    @Test
    @DisplayName("no file takes more than the stated bound")
    void worstCase(@TempDir Path dir) throws Exception {
        ExtractionHeapProbe.writeTo(dir);
        ChildJvm.Result result = ChildJvm.run(ExtractionHeapProbe.class, List.of("-Xmx" + HEAP_MB + "m", "-XX:+ExitOnOutOfMemoryError"),
                List.of(dir.toString()), Duration.ofMinutes(5));

        assertFalse(result.timedOut(), result.output());
        assertEquals(0, result.exitCode(), result.output());
        assertEquals("OK files=10", result.lastLine(), result.output());
        assertTrue(result.output().contains("many-sheets.xlsx: read"), result.output());
    }
}
