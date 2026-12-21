/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.attachments.LibraryStoreSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import org.eclipse.microprofile.config.Config;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("TeamLibraryLimits — team settings only tighten")
class TeamLibraryLimitsTest {

    private static final TeamLibraryLimits OPERATOR = new TeamLibraryLimits(500, 1_000_000, 365, true, 2);
    private static final String SPACE = "team:engineering";

    private static TeamLibrarySettings team(Integer docs, Long bytes, Integer days, boolean share, Integer jobs) {
        return new TeamLibrarySettings(SPACE, docs, bytes, days, share, jobs);
    }

    @Test
    @DisplayName("the built-in operator values are the plan's: 500 documents, 20 GiB, 365 days, no sharing out, 2 jobs")
    void defaults() {
        assertEquals(new TeamLibraryLimits(500, 21_474_836_480L, 365, false, 2), TeamLibraryLimits.defaults());
        assertEquals(LibraryStoreSupport.DEFAULT_MAX_TOTAL_BYTES_PER_TEAM, 20L * 1024 * 1024 * 1024);
    }

    @Test
    @DisplayName("the operator's values are read from configuration; a malformed one is its default")
    void operatorFromConfig() {
        Config config = mock(Config.class);
        when(config.getOptionalValue(any(), any())).thenReturn(Optional.empty());
        when(config.getOptionalValue(TeamLibraryLimits.MAX_PER_TEAM, Long.class)).thenReturn(Optional.of(7L));
        when(config.getOptionalValue(TeamLibraryLimits.ALLOW_EXTERNAL_SHARE, String.class)).thenReturn(Optional.of(" TRUE "));
        when(config.getOptionalValue(TeamLibraryLimits.MAX_TOTAL_BYTES_PER_TEAM, Long.class))
                .thenThrow(new IllegalArgumentException("not a number"));
        TeamLibraryLimits read = TeamLibraryLimits.operator(config);
        assertEquals(new TeamLibraryLimits(7, LibraryStoreSupport.DEFAULT_MAX_TOTAL_BYTES_PER_TEAM, 365, true, 2), read);

        when(config.getOptionalValue(TeamLibraryLimits.ALLOW_EXTERNAL_SHARE, String.class)).thenReturn(Optional.of("yes"));
        assertFalse(TeamLibraryLimits.operator(config).allowExternalShare(), "anything but true is false");
    }

    @Nested
    @DisplayName("effective values")
    class Effective {

        @Test
        @DisplayName("no settings: the operator's")
        void none() {
            assertEquals(OPERATOR, OPERATOR.tightenedBy(null));
            // A team that stored nothing has not opted into sharing out.
            assertEquals(new TeamLibraryLimits(500, 1_000_000, 365, false, 2), OPERATOR.tightenedBy(TeamLibrarySettings.none(SPACE)));
        }

        @Test
        @DisplayName("a lower team value wins")
        void lowerWins() {
            assertEquals(new TeamLibraryLimits(10, 500, 30, true, 1), OPERATOR.tightenedBy(team(10, 500L, 30, true, 1)));
        }

        @Test
        @DisplayName("a higher stored value (the operator lowered the bound later) is clamped, never thrown")
        void higherIsClamped() {
            assertEquals(OPERATOR, OPERATOR.tightenedBy(team(10_000, 9_000_000L, 999, true, 9)));
        }

        @Test
        @DisplayName("external sharing needs the operator and the team")
        void shareNeedsBoth() {
            assertFalse(OPERATOR.tightenedBy(team(null, null, null, false, null)).allowExternalShare());
            assertTrue(OPERATOR.tightenedBy(team(null, null, null, true, null)).allowExternalShare());
            TeamLibraryLimits operatorSaysNo = new TeamLibraryLimits(500, 1_000_000, 365, false, 2);
            assertFalse(operatorSaysNo.tightenedBy(team(null, null, null, true, null)).allowExternalShare());
        }

        @Test
        @DisplayName("an operator 'no limit' is tightened by any team value; a team value of 0 never loosens")
        void unlimitedOperator() {
            TeamLibraryLimits unlimited = new TeamLibraryLimits(0, -1, 0, false, 2);
            assertEquals(new TeamLibraryLimits(10, 500, 30, false, 2), unlimited.tightenedBy(team(10, 500L, 30, false, null)));
            assertEquals(OPERATOR, OPERATOR.tightenedBy(team(0, 0L, 0, true, null)));
        }
    }

    @Nested
    @DisplayName("refused at save")
    class Violations {

        @Test
        @DisplayName("values within the bounds pass")
        void within() {
            assertEquals(List.of(), OPERATOR.violations(team(500, 1_000_000L, 365, true, 2)));
            assertEquals(List.of(), OPERATOR.violations(team(null, null, null, false, null)));
        }

        @Test
        @DisplayName("a value above the operator's names the bound")
        void above() {
            List<String> problems = OPERATOR.violations(team(501, 1_000_001L, 366, false, 3));
            assertEquals(4, problems.size(), problems.toString());
            assertTrue(problems.get(0).contains("eddi.documents.team-library.max-per-team"), problems.get(0));
            assertTrue(problems.get(1).contains("eddi.documents.team-library.max-total-bytes-per-team"), problems.get(1));
            assertTrue(problems.get(2).contains("eddi.documents.library.retention-days"), problems.get(2));
            assertTrue(problems.get(3).contains("eddi.documents.processing.max-concurrent-per-team"), problems.get(3));
        }

        @Test
        @DisplayName("zero or less is refused: a team cannot switch a limit off")
        void zero() {
            assertEquals(4, OPERATOR.violations(team(0, 0L, 0, false, 0)).size());
            assertEquals(4, OPERATOR.violations(team(-1, -1L, -1, false, -1)).size());
        }

        @Test
        @DisplayName("under an unlimited operator value any positive team value passes")
        void unlimitedOperator() {
            TeamLibraryLimits unlimited = new TeamLibraryLimits(0, 0, 0, false, 2);
            assertEquals(List.of(), unlimited.violations(team(1_000_000, Long.MAX_VALUE, 100_000, false, 1)));
        }
    }
}
