/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.deploy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the garbage-collector settings of the production image.
 *
 * <p>
 * The image's entrypoint, the base image's {@code run-java.sh}, builds the
 * collector flags from {@code GC_CONTAINER_OPTIONS} (default
 * {@code -XX:+UseParallelGC}) and passes {@code -XX:GCTimeRatio},
 * {@code -XX:MinHeapFreeRatio} and {@code -XX:MaxHeapFreeRatio} to whatever
 * collector is selected, from {@code GC_TIME_RATIO} (default 4),
 * {@code GC_MIN_HEAP_FREE_RATIO} (10) and {@code GC_MAX_HEAP_FREE_RATIO} (20).
 * The image selects G1 and puts back G1's own values, 12 / 40 / 70; see the
 * comment in the Dockerfile and docs/kubernetes.md. Dropping any of the four
 * fails nothing else: the JVM starts with the ParallelGC-tuned values and only
 * a load test notices. So this test pins them.
 *
 * <p>
 * It also keeps collector flags out of the image's {@code JAVA_OPTS_APPEND}: a
 * {@code -XX:+Use...GC} there plus {@code GC_CONTAINER_OPTIONS} selects two
 * collectors, and the JVM refuses to start ("Multiple garbage collectors
 * selected").
 *
 * <p>
 * Plain file reads, no Docker, so it runs in the ordinary {@code mvn test}.
 */
@DisplayName("production image GC settings")
class DockerfileGcSettingsTest {

    private static final Path DOCKERFILE = Path.of("src", "main", "docker", "Dockerfile");
    private static final Pattern ENV_PAIR = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)=(\"([^\"]*)\"|(\\S*))");
    private static final Pattern COLLECTOR_FLAG = Pattern.compile("-XX:[+-]Use\\w*GC\\b");

    /**
     * The runtime stage's ENV values, continuations joined, later values winning.
     */
    private static Map<String, String> runtimeStageEnv() {
        String text;
        try {
            text = Files.readString(DOCKERFILE, StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + DOCKERFILE, e);
        }
        String joined = text.replaceAll("\\\\\n\\s*", " ");
        int lastFrom = -1;
        Matcher from = Pattern.compile("(?m)^FROM\\s").matcher(joined);
        while (from.find()) {
            lastFrom = from.start();
        }
        assertTrue(lastFrom >= 0, DOCKERFILE + " has no FROM line");
        Map<String, String> env = new LinkedHashMap<>();
        for (String line : joined.substring(lastFrom).split("\n")) {
            String stripped = line.strip();
            if (!stripped.startsWith("ENV ")) {
                continue;
            }
            Matcher pair = ENV_PAIR.matcher(stripped.substring(4));
            while (pair.find()) {
                env.put(pair.group(1), pair.group(3) != null ? pair.group(3) : pair.group(4));
            }
        }
        return env;
    }

    @Test
    @DisplayName("the runtime stage selects G1 with G1's own sizing ratios")
    void g1WithItsOwnRatios() {
        Map<String, String> env = runtimeStageEnv();
        assertEquals("-XX:+UseG1GC", env.get("GC_CONTAINER_OPTIONS"), DOCKERFILE + ": GC_CONTAINER_OPTIONS");
        assertEquals("12", env.get("GC_TIME_RATIO"),
                DOCKERFILE + ": GC_TIME_RATIO must stay 12 (G1's default); without it run-java.sh passes -XX:GCTimeRatio=4");
        assertEquals("40", env.get("GC_MIN_HEAP_FREE_RATIO"),
                DOCKERFILE + ": GC_MIN_HEAP_FREE_RATIO must stay 40; without it run-java.sh passes 10");
        assertEquals("70", env.get("GC_MAX_HEAP_FREE_RATIO"),
                DOCKERFILE + ": GC_MAX_HEAP_FREE_RATIO must stay 70; without it run-java.sh passes 20");
    }

    @Test
    @DisplayName("no collector flag rides on JAVA_OPTS_APPEND or JAVA_OPTS, and JAVA_OPTS is not set")
    void noSecondCollector() {
        Map<String, String> env = runtimeStageEnv();
        assertFalse(env.containsKey("JAVA_OPTS"),
                DOCKERFILE + ": JAVA_OPTS replaces everything run-java.sh generates, the GC_* settings included");
        String append = env.getOrDefault("JAVA_OPTS_APPEND", "");
        assertFalse(COLLECTOR_FLAG.matcher(append).find(), DOCKERFILE
                + ": a collector flag in JAVA_OPTS_APPEND selects a second collector next to GC_CONTAINER_OPTIONS and the JVM"
                + " refuses to start. Found: " + append);
        assertFalse(COLLECTOR_FLAG.matcher(env.getOrDefault("JDK_JAVA_OPTIONS", "")).find(),
                DOCKERFILE + ": no collector flag on JDK_JAVA_OPTIONS either, for the same reason");
    }

    @Test
    @DisplayName("the Dockerfile names this test next to the settings")
    void dockerfileNamesThisTest() throws IOException {
        assertTrue(Files.readString(DOCKERFILE, StandardCharsets.UTF_8).contains(getClass().getSimpleName()),
                DOCKERFILE + " must name " + getClass().getSimpleName() + " so whoever edits the GC settings finds it");
    }
}
