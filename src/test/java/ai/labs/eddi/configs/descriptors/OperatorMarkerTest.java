/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.descriptors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("OperatorMarker — the reserved Platform Operator marker")
class OperatorMarkerTest {

    private static final Path MANAGER_FILE = Path.of(System.getProperty("basedir", "."))
            .resolve("ui/manager/src/lib/api/operator-marker.ts");

    @Test
    @DisplayName("is the marker the Manager recognises, matched no more broadly there than here")
    void agreesWithTheManager() throws Exception {
        String source = Files.readString(MANAGER_FILE);
        var declared = Pattern.compile("export const OPERATOR_DESCRIPTOR_MARKER = \"([^\"]+)\"").matcher(source);
        assertTrue(declared.find(), "operator-marker.ts no longer declares OPERATOR_DESCRIPTOR_MARKER as a string literal");
        assertEquals(OperatorMarker.MARKER, declared.group(1),
                "the Manager recognises another marker than the one the backend reserves for administrators");
        assertTrue(source.contains("description.includes(OPERATOR_DESCRIPTOR_MARKER)"),
                "hasOperatorMarker no longer matches the marker exactly: make sure OperatorMarker.isIn covers every spelling it accepts, "
                        + "then update this assertion");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[eddi-platform-operator]", "a [EDDI-Platform-Operator] b", "[ eddi-platform-operator\t]",
            "[\u00a0eddi-platform-operator]", "[\neddi-platform-operator]"})
    void recognisesNearSpellings(String description) {
        assertTrue(OperatorMarker.isIn(description));
        assertFalse(OperatorMarker.isIn(OperatorMarker.strip(description)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "eddi-platform-operator", "[platform-operator]", "An operator for the EDDI platform"})
    void leavesOthersAlone(String description) {
        assertFalse(OperatorMarker.isIn(description));
        assertEquals(description, OperatorMarker.strip(description));
    }

    @Test
    void handlesNull() {
        assertFalse(OperatorMarker.isIn(null));
        assertNull(OperatorMarker.strip(null));
    }

    @Test
    @DisplayName("stripping a nested spelling does not put a new marker together")
    void stripsUntilNoneIsLeft() {
        String nested = "[eddi-platform-[eddi-platform-operator]operator] x";

        assertEquals("", OperatorMarker.strip(nested), "nobody nests the marker by accident: nothing of it is worth keeping");
    }

    /** Stripping level by level took 67 s for 384 KB, on a request thread. */
    @Test
    @DisplayName("a deeply nested description costs no more than a long one")
    void stripsDeepNestingInLinearTime() {
        String nested = "[eddi-platform-".repeat(100_000) + "operator]".repeat(100_000);

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals("", OperatorMarker.strip(nested)));
    }
}
