/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.attachments.LibraryStoreSupport;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettingsService.InvalidSettings;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

@DisplayName("TeamLibrarySettingsService — storing, effective values, and what enforcing code is told")
class TeamLibrarySettingsServiceTest {

    private static final TeamSpace ENG = TeamSpace.parse("engineering").orElseThrow();
    private static final LibraryStoreSupport.Limits STORE_OPERATOR = new LibraryStoreSupport.Limits(500, 1_000_000, 365, 1000);

    /** A map-backed store; {@link #failing} makes every call throw. */
    private final Map<String, TeamLibrarySettings> rows = new HashMap<>();
    private boolean failing;
    private boolean enabled;
    private TeamLibraryLimits operator;
    private TeamLibrarySettingsService service;

    @BeforeEach
    void setUp() {
        enabled = true;
        operator = new TeamLibraryLimits(500, 1_000_000, 365, true, 2);
        ITeamLibrarySettingsStore store = new ITeamLibrarySettingsStore() {
            @Override
            public Optional<TeamLibrarySettings> read(String ownerKey) {
                if (failing) {
                    throw new IllegalStateException("down");
                }
                return Optional.ofNullable(rows.get(ownerKey));
            }

            @Override
            public void write(String ownerKey, TeamLibrarySettings settings) {
                if (failing) {
                    throw new IllegalStateException("down");
                }
                rows.put(ownerKey, settings);
            }
        };
        service = new TeamLibrarySettingsService(() -> store, () -> enabled, () -> operator);
    }

    @Test
    @DisplayName("a valid write is stored under the owner key, filed under the canonical space id")
    void write() {
        TeamLibrarySettings saved = service.write(ENG, new TeamLibrarySettings("/engineering", 10, null, 30, true, 1));
        assertEquals("team:engineering", saved.spaceId());
        assertEquals(saved, rows.get(ENG.ownerKey()));
        assertEquals(new TeamLibraryLimits(10, 1_000_000, 30, true, 1), service.effective(ENG));
    }

    @Test
    @DisplayName("a value above the operator's is refused and nothing is stored")
    void refused() {
        var e = assertThrows(InvalidSettings.class, () -> service.write(ENG, new TeamLibrarySettings(null, 501, null, null, false, null)));
        assertTrue(e.getMessage().contains("eddi.documents.team-library.max-per-team"), e.getMessage());
        assertTrue(rows.isEmpty());
    }

    @Test
    @DisplayName("external sharing: operator AND team, and only with the team library on")
    void externalShare() {
        assertFalse(service.allowsExternalShare(ENG.ownerKey()), "nothing stored: not shared out");
        service.write(ENG, new TeamLibrarySettings(null, null, null, null, true, null));
        assertTrue(service.allowsExternalShare(ENG.ownerKey()));

        operator = new TeamLibraryLimits(500, 1_000_000, 365, false, 2);
        assertFalse(service.allowsExternalShare(ENG.ownerKey()), "the operator says no");

        operator = new TeamLibraryLimits(500, 1_000_000, 365, true, 2);
        enabled = false;
        assertFalse(service.allowsExternalShare(ENG.ownerKey()), "no team library");

        enabled = true;
        failing = true;
        assertFalse(service.allowsExternalShare(ENG.ownerKey()), "unreadable settings: fail closed");
        assertFalse(service.allowsExternalShare(null));
    }

    @Test
    @DisplayName("the stores' quota: the operator's per-team limits, tightened by the team's; unreadable → the operator's")
    void libraryLimits() {
        assertEquals(STORE_OPERATOR, service.libraryLimits(ENG.ownerKey(), STORE_OPERATOR));
        service.write(ENG, new TeamLibrarySettings(null, 3, 900L, 7, false, null));
        assertEquals(new LibraryStoreSupport.Limits(3, 900, 7, 1000), service.libraryLimits(ENG.ownerKey(), STORE_OPERATOR));

        failing = true;
        assertEquals(STORE_OPERATOR, service.libraryLimits(ENG.ownerKey(), STORE_OPERATOR));
    }

    @Test
    @DisplayName("the job sweeper: never more than the operator's concurrency")
    void maxConcurrentJobs() {
        assertEquals(2, service.maxConcurrentJobs(ENG.ownerKey(), 2));
        service.write(ENG, new TeamLibrarySettings(null, null, null, null, false, 1));
        assertEquals(1, service.maxConcurrentJobs(ENG.ownerKey(), 2));
        assertEquals(0, service.maxConcurrentJobs(ENG.ownerKey(), 0), "an operator who lowered it to 0 wins");
    }

    @ParameterizedTest(name = "workspaces={0}, authorization={1}, switch={2} → {3}")
    @CsvSource({"true, true, true, true", "true, true, false, false", "true, true, , false", "false, true, true, false",
            "true, false, true, false", "false, false, true, false"})
    @DisplayName("the production switch: the property AND enforced workspaces (which need authorization)")
    void productionSwitch(boolean workspaces, boolean authorization, String property, boolean expected) {
        if (property != null) {
            System.setProperty(TeamLibraryLimits.ENABLED, property);
        }
        try {
            @SuppressWarnings("unchecked")
            Instance<ITeamLibrarySettingsStore> none = mock(Instance.class);
            var cdi = new TeamLibrarySettingsService(none, new WorkspaceSettings(workspaces, authorization, "groups", null, Optional.empty()));
            assertEquals(expected, cdi.enabled());
        } finally {
            System.clearProperty(TeamLibraryLimits.ENABLED);
        }
    }
}
