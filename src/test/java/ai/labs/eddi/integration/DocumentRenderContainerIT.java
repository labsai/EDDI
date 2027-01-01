/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PDF page rendering in <b>the built production image</b>: its JDK, its fonts
 * (the Dockerfile adds fontconfig and Liberation Mono to a base that has
 * neither a font system nor freetype). A rendering that works on a developer's
 * machine says nothing about the image, so this runs the renderer inside the
 * running EDDI container, with the application's own class path
 * ({@link DocumentRenderProbe}), on a vector-chart fixture, and asserts the
 * rendering shows the bars and the text.
 *
 * <p>
 * It also asserts that the server's own startup probe did not report rendering
 * unavailable. No LLM is involved: the renderer is the part the image changes.
 */
@DisplayName("PDF page rendering in the container image")
class DocumentRenderContainerIT extends ContainerBaseIT {

    private static final String PROBE_DIR = "/tmp/render-probe";

    @Test
    @DisplayName("the image renders a vector chart with its text, and the startup probe finds rendering available")
    void rendersInTheImage() throws Exception {
        Path classes = Path.of("target", "test-classes");
        for (Path file : probeClasses(classes)) {
            String relative = classes.relativize(file).toString().replace('\\', '/');
            EDDI.copyFileToContainer(MountableFile.forHostPath(file), PROBE_DIR + "/" + relative);
        }
        var result = EDDI.execInContainer("java", "-cp", "/deployments/lib/boot/*:/deployments/lib/main/*:/deployments/app/*:" + PROBE_DIR,
                DocumentRenderProbe.class.getName());
        String out = result.getStdout();
        assertEquals(0, result.getExitCode(), out + "\n" + result.getStderr());
        assertTrue(out.contains("AVAILABLE true"), out);
        assertTrue(out.contains("RENDER OK"), out);

        // The server's own probe runs on its own thread at startup and logs one line.
        long until = System.nanoTime() + 60_000_000_000L;
        while (!EDDI.getLogs().contains("PDF page rendering is") && System.nanoTime() < until) {
            Thread.sleep(500);
        }
        String logs = EDDI.getLogs();
        assertTrue(logs.contains("PDF page rendering is available"), "the server's startup probe did not find rendering available");
        assertFalse(logs.contains("PDF page rendering is not available"), "the server reported rendering unavailable");
    }

    /** The probe and the fixture classes it needs, from the test build. */
    private static List<Path> probeClasses(Path classes) throws IOException {
        List<Path> wanted = List.of(classes.resolve("ai/labs/eddi/integration"), classes.resolve("ai/labs/eddi/modules/ingestion/extract"));
        try (Stream<Path> integration = Files.list(wanted.get(0)); Stream<Path> extract = Files.list(wanted.get(1))) {
            return Stream.concat(integration.filter(p -> p.getFileName().toString().startsWith("DocumentRenderProbe")),
                    extract.filter(p -> p.getFileName().toString().startsWith("RenderFixtures"))).toList();
        }
    }
}
