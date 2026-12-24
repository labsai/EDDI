/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.documents.library.team.TeamAdmission.Action;
import ai.labs.eddi.engine.documents.library.team.TeamAdmission.Decision;
import ai.labs.eddi.engine.documents.library.team.TeamAdmission.Outcome;
import ai.labs.eddi.engine.documents.library.team.TeamAdmission.Situation;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One named test per row of the D§12.3 admission table. */
class TeamAdmissionTest {

    private static void assertAdmitted(Decision decision) {
        assertTrue(decision.admitted(), "expected admitted, got " + decision);
        assertEquals(Outcome.ADMITTED, decision.outcome());
    }

    private static void assertRefused(Decision decision, Outcome outcome) {
        assertFalse(decision.admitted(), "expected refused, got " + decision);
        assertEquals(outcome, decision.outcome());
    }

    @Nested
    @DisplayName("D§12.3 rows")
    class Rows {

        @Test
        @DisplayName("row 1: a 1:1 conversation of a verified member is admitted")
        void row1_oneToOneVerifiedMember_admitted() {
            assertAdmitted(TeamAdmission.admit(Situation.oneToOne(Provenance.VERIFIED, true)));
        }

        @Test
        @DisplayName("row 1, inverse: a verified user who is not a member is refused")
        void row1_oneToOneVerifiedNonMember_refused() {
            assertRefused(TeamAdmission.admit(Situation.oneToOne(Provenance.VERIFIED, false)), Outcome.NOT_A_MEMBER);
        }

        @Test
        @DisplayName("row 2: a SELF_ASSERTED user is refused, even when the claimed teams match")
        void row2_selfAsserted_refused() {
            assertRefused(TeamAdmission.admit(Situation.oneToOne(Provenance.SELF_ASSERTED, true)), Outcome.NOT_VERIFIED);
        }

        @Test
        @DisplayName("row 2: no provenance at all is refused")
        void row2_noProvenance_refused() {
            assertRefused(TeamAdmission.admit(Situation.oneToOne(null, true)), Outcome.NOT_VERIFIED);
        }

        @Test
        @DisplayName("row 3: a group discussion whose starter is a verified member and whose group is filed in the space")
        void row3_groupStarterMemberAndFiled_admitted() {
            assertAdmitted(TeamAdmission.admit(Situation.groupDiscussion(Provenance.VERIFIED, true, true, false)));
        }

        @Test
        @DisplayName("row 3: a group not filed in the space is refused, starter a member or not")
        void row3_groupNotFiled_refused() {
            assertRefused(TeamAdmission.admit(Situation.groupDiscussion(Provenance.VERIFIED, true, false, false)), Outcome.GROUP_NOT_FILED);
        }

        @Test
        @DisplayName("row 3: a filed group whose starter is not a member is refused")
        void row3_groupStarterNotMember_refused() {
            assertRefused(TeamAdmission.admit(Situation.groupDiscussion(Provenance.VERIFIED, false, true, false)), Outcome.NOT_A_MEMBER);
        }

        @Test
        @DisplayName("row 3: a filed group whose starter is self-asserted is refused")
        void row3_groupStarterSelfAsserted_refused() {
            assertRefused(TeamAdmission.admit(Situation.groupDiscussion(Provenance.SELF_ASSERTED, true, true, false)),
                    Outcome.NOT_VERIFIED);
        }

        @Test
        @DisplayName("row 4: a token-less run of a standing team filed in the space, whose cadence a member created, is admitted")
        void row4_tokenlessStandingTeamFiled_admitted() {
            assertAdmitted(TeamAdmission.admit(Situation.tokenless(true, true, true, false)));
        }

        @Test
        @DisplayName("row 4: the same run of a creator who is not in the team is refused")
        void row4_tokenlessCreatorNotInTeam_refused() {
            assertRefused(TeamAdmission.admit(Situation.tokenless(true, false, true, false)), Outcome.CREATOR_NOT_A_MEMBER);
        }

        @Test
        @DisplayName("row 4: a token-less run that is no standing team's is refused, whatever its group")
        void row4_tokenlessNotStandingTeam_refused() {
            assertRefused(TeamAdmission.admit(Situation.tokenless(false, true, true, false)), Outcome.NOT_A_STANDING_TEAM);
        }

        @Test
        @DisplayName("row 4: a standing team whose group is filed elsewhere is refused")
        void row4_tokenlessStandingTeamNotFiled_refused() {
            assertRefused(TeamAdmission.admit(Situation.tokenless(true, true, false, false)), Outcome.GROUP_NOT_FILED);
        }

        @Test
        @DisplayName("row 5: a discussion with a HUMAN member outside the team is refused, everything else holding")
        void row5_outsideHumanMember_refused() {
            assertRefused(TeamAdmission.admit(Situation.groupDiscussion(Provenance.VERIFIED, true, true, true)),
                    Outcome.OUTSIDE_HUMAN_MEMBER);
        }

        @Test
        @DisplayName("row 5: a standing team run with a HUMAN member outside the team is refused too")
        void row5_outsideHumanMemberTokenless_refused() {
            assertRefused(TeamAdmission.admit(Situation.tokenless(true, true, true, true)), Outcome.OUTSIDE_HUMAN_MEMBER);
        }
    }

    @Test
    void nullSituation_refused() {
        assertFalse(TeamAdmission.admit(null).admitted());
        assertFalse(TeamAdmission.admit(new Situation(null, Provenance.VERIFIED, true, true, true, true, false)).admitted());
    }

    @Nested
    class Agent {

        @Test
        void add_onlyWhenLibraryTeamsNamesTheTeam() {
            assertTrue(TeamAdmission.agentMay(Action.ADD, true, false));
            assertFalse(TeamAdmission.agentMay(Action.ADD, false, true), "being filed in the space does not let an agent add");
            assertFalse(TeamAdmission.agentMay(Action.ADD, false, false));
        }

        @Test
        void read_whenNamedOrFiledInTheSpace() {
            assertTrue(TeamAdmission.agentMay(Action.READ, true, false));
            assertTrue(TeamAdmission.agentMay(Action.READ, false, true));
            assertFalse(TeamAdmission.agentMay(Action.READ, false, false));
            assertFalse(TeamAdmission.agentMay(null, true, true));
        }
    }
}
