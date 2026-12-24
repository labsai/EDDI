/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.documents.library.team.TeamLifecycleSettings.ContributorErasure;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Team library startup guard — contributor erasure has no default")
class TeamLibraryStartupGuardTest {

    private static final String ENABLED = "eddi.documents.team-library.enabled";
    private static final String DECISION = "eddi.documents.team-library.on-contributor-erasure";
    private static final String GRACE = "eddi.documents.team-library.orphan-grace-days";

    private static Config config(Map<String, String> values) {
        return new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(values, "test", 100)).build();
    }

    @Test
    @DisplayName("on and undecided: startup fails, naming the property and both values")
    void undecided() {
        var e = assertThrows(IllegalStateException.class, () -> TeamLibraryStartupGuard.check(config(Map.of(ENABLED, "true"))));
        for (String named : new String[]{DECISION, "'keep'", "'delete'"}) {
            assertTrue(e.getMessage().contains(named), e.getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"retain", "true", "keep,delete"})
    @DisplayName("on and not one of the two values: startup fails, naming what was found")
    void invalid(String value) {
        var e = assertThrows(IllegalStateException.class,
                () -> TeamLibraryStartupGuard.check(config(Map.of(ENABLED, "TRUE", DECISION, value))));
        assertTrue(e.getMessage().contains("'" + value + "'") && e.getMessage().contains(DECISION), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"keep", "delete", " Keep "})
    @DisplayName("on and decided: starts")
    void decided(String value) {
        assertDoesNotThrow(() -> TeamLibraryStartupGuard.check(config(Map.of(ENABLED, "true", DECISION, value))));
    }

    @Test
    @DisplayName("off, set or not: never fails")
    void off() {
        assertDoesNotThrow(() -> TeamLibraryStartupGuard.check(config(Map.of())));
        assertDoesNotThrow(() -> TeamLibraryStartupGuard.check(config(Map.of(ENABLED, "false"))));
        assertDoesNotThrow(() -> TeamLibraryStartupGuard.check(config(Map.of(ENABLED, "false", DECISION, "nonsense"))));
    }

    @Test
    @DisplayName("the settings: the two values, and a grace period that a typo cannot shorten")
    void settings() {
        assertEquals(Optional.of(ContributorErasure.KEEP), TeamLifecycleSettings.onContributorErasure(config(Map.of(DECISION, "keep"))));
        assertEquals(Optional.of(ContributorErasure.DELETE), TeamLifecycleSettings.onContributorErasure(config(Map.of(DECISION, "DELETE"))));
        assertEquals(Optional.empty(), TeamLifecycleSettings.onContributorErasure(config(Map.of())));
        assertEquals(90, TeamLifecycleSettings.orphanGraceDays(config(Map.of())));
        assertEquals(14, TeamLifecycleSettings.orphanGraceDays(config(Map.of(GRACE, "14"))));
        for (String bad : new String[]{"0", "-3", "soon"}) {
            assertEquals(90, TeamLifecycleSettings.orphanGraceDays(config(Map.of(GRACE, bad))), bad);
        }
    }
}
