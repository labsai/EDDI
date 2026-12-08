/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.serialization;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Since Quarkus 4 the REST layer reads and writes with Jackson 3, which
 * silently ignores Jackson 2's databind annotations
 * ({@code com.fasterxml.jackson.databind.annotation.*}: {@code @JsonSerialize},
 * {@code @JsonDeserialize}, {@code @JsonNaming}, …). Only
 * {@code com.fasterxml.jackson.annotation.*} is read by both. A class that
 * relies on one therefore behaves differently on REST than in EDDI's own
 * (Jackson 2) code, and nothing fails: a custom deserializer just stops
 * running.
 * <p>
 * Every file that uses one must be listed here with the reason it is safe,
 * which is the moment to check its REST path. The usual fixes are a Jackson 3
 * twin of the annotation ({@code tools.jackson.databind.annotation}), or a
 * {@code @JsonCreator} / {@code @JsonValue}, which both Jackson versions read.
 */
class Jackson2DatabindAnnotationGuardTest {

    private static final Map<String, String> ALLOWED = Map.of(
            "src/main/java/ai/labs/eddi/datastore/serialization/Id.java",
            "its serializers act only on BSON; on plain JSON they write and read the string as-is, as Jackson 3 does",
            "src/main/java/ai/labs/eddi/configs/channels/model/EmailControl.java",
            "SignMode also has a delegating @JsonCreator that Jackson 3 reads; JsonMapperParityTest#emailSignModeBindsOnRest pins it",
            "src/main/java/ai/labs/eddi/configs/rest/StrictConfigurationSchemaFilter.java",
            "reads the annotation to introspect Jackson 2 configuration models; it annotates nothing");

    @Test
    @DisplayName("no new Jackson 2 databind annotation without a recorded reason it is safe on the Jackson 3 REST path")
    void onlyKnownUsers() throws IOException {
        List<String> users = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src", "main", "java"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                if (Files.readString(file, StandardCharsets.UTF_8).contains("com.fasterxml.jackson.databind.annotation.")) {
                    users.add(file.toString().replace('\\', '/'));
                }
            }
        }
        users.sort(null);
        assertEquals(ALLOWED.keySet().stream().sorted().toList(), users,
                "A Jackson 2 databind annotation is silently ignored by the Jackson 3 REST mapper. Give the class a Jackson 3 "
                        + "equivalent (or a @JsonCreator/@JsonValue), then list it in ALLOWED with the reason.");
    }
}
