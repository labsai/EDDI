/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.testing.ChildJvm;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * PDFs of a few kilobytes that used to fill any heap, read with the option the
 * container image has: an allocation that fails ends the JVM.
 *
 * <p>
 * <b>Run this and {@link PdfHostileStructureTest} whenever the PDFBox version
 * changes.</b> The bounds hang on how PDFBox works inside: which of its classes
 * asks for a stream ({@code BoundedPdfLoader} looks at the call stack), and the
 * private fields {@code COSParser.bruteForceParser}, {@code COSName.nameMap},
 * {@code Operator.operators} and {@code FilterFactory.filters}. If PDFBox moves
 * one of them, nothing fails to compile, and some of it only stops counting;
 * these files are what shows it.
 */
@DisplayName("PdfHeapTest — hostile PDFs on a small heap")
class PdfHeapTest {

    @ParameterizedTest(name = "{0} at once with {1} MB")
    @CsvSource({"1, 448", "8, 1024"})
    @DisplayName("whoever reads them, and however many at once, the server goes on")
    void survives(int atOnce, int heapMegabytes, @TempDir Path dir, @TempDir Path work) throws Exception {
        int number = write(dir, List.of(HostilePdfs.refused(), HostilePdfs.read(), HostilePdfs.drawnInPart(), HostilePdfs.notDrawn(),
                HostilePdfs.sharedStrings(), HostilePdfs.growing()));
        ChildJvm.Result result = ChildJvm.run(PdfHeapProbe.class,
                List.of("-Xmx" + heapMegabytes + "m", "-XX:+ExitOnOutOfMemoryError"),
                List.of(dir.toString(), String.valueOf(atOnce), work.toString()), Duration.ofMinutes(10));

        assertFalse(result.timedOut(), result.output());
        assertEquals(0, result.exitCode(), result.output());
        assertEquals("OK reads=" + PdfHeapProbe.WAYS * number, result.lastLine(), result.output());
    }

    @Test
    @DisplayName("two uploads at once to a server of 1 GB that holds 600 MB already are counted, whatever their strings")
    void uploadsToAServerInUse(@TempDir Path dir, @TempDir Path work) throws Exception {
        int number = write(dir, List.of(HostilePdfs.sharedStrings()));
        ChildJvm.Result result = ChildJvm.run(PdfHeapProbe.class, List.of("-Xmx1024m", "-XX:+ExitOnOutOfMemoryError"),
                List.of(dir.toString(), "2", work.toString(), "600"), Duration.ofMinutes(4));

        assertFalse(result.timedOut(), result.output());
        assertEquals("OK reads=" + 2 * number, result.lastLine(), result.output());
        assertEquals(2 * number, result.output().lines().filter(line -> line.endsWith(": pages 1")).count(), result.output());
    }

    private static int write(Path dir, List<Map<String, byte[]>> files) throws IOException {
        int number = 0;
        for (Map<String, byte[]> kind : files) {
            for (Map.Entry<String, byte[]> file : kind.entrySet()) {
                Files.write(dir.resolve("%02d %s.pdf".formatted(number++, file.getKey())), file.getValue());
            }
        }
        return number;
    }
}
