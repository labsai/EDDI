/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.Facts;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TeamLibraryTurnTest {

    private static final String ENG = "team:engineering";

    private static Facts oneToOne(List<String> teams, String agentSpace, List<String> members, boolean teamScope) {
        return new Facts(true, teamScope, teams, agentSpace, "alice", Provenance.VERIFIED, members, null);
    }

    @Test
    void candidates_configuredThenAgentSpace_eachOnce_personalSpaceIgnored() {
        List<TeamSpace> candidates = TeamLibraryTurn.candidates(List.of("engineering", "/engineering/", "team:sales"), "team:ops");
        assertEquals(List.of("engineering", "sales", "ops"), candidates.stream().map(TeamSpace::path).toList());
        assertEquals(List.of(), TeamLibraryTurn.candidates(null, "user:alice"));
    }

    @Test
    void member_inOneToOne_readsAndAdds() {
        TeamLibraryTurn turn = TeamLibraryTurn.of(oneToOne(List.of(ENG), null, List.of(ENG), true));
        assertEquals(1, turn.readable().size());
        assertEquals(1, turn.addable().size());
        assertTrue(turn.find("engineering").isPresent());
        assertTrue(turn.find("team:sales").isEmpty());
    }

    @Test
    void withoutTheTeamScope_readsButDoesNotAdd() {
        TeamLibraryTurn turn = TeamLibraryTurn.of(oneToOne(List.of(ENG), null, List.of(ENG), false));
        assertEquals(1, turn.readable().size());
        assertTrue(turn.addable().isEmpty());
    }

    @Test
    void agentFiledInTheSpace_readsButDoesNotAdd() {
        TeamLibraryTurn turn = TeamLibraryTurn.of(oneToOne(List.of(), ENG, List.of(ENG), true));
        assertEquals(1, turn.readable().size());
        assertTrue(turn.addable().isEmpty());
    }

    @Test
    void nonMember_orOff_orSelfAsserted_getsNothing() {
        assertTrue(TeamLibraryTurn.of(oneToOne(List.of(ENG), null, List.of("team:sales"), true)).isEmpty());
        assertTrue(TeamLibraryTurn.of(new Facts(false, true, List.of(ENG), null, "alice", Provenance.VERIFIED, List.of(ENG), null)).isEmpty());
        assertTrue(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.SELF_ASSERTED, List.of(ENG), null))
                .isEmpty());
        assertTrue(TeamLibraryTurn.of(null).isEmpty());
    }

    @Test
    void groupTurn_readsWhenFiledAndStarterMember_neverAdds() {
        Facts facts = new Facts(true, true, List.of(ENG), null, "alice", Provenance.VERIFIED, List.of(ENG),
                new GroupFacts("alice", ENG, List.of("alice"), false));
        TeamLibraryTurn turn = TeamLibraryTurn.of(facts);
        assertEquals(1, turn.readable().size(), "the starter as a HUMAN member is verified");
        assertTrue(turn.addable().isEmpty());
        Facts otherStarter = new Facts(true, true, List.of(ENG), null, "alice", Provenance.VERIFIED, List.of(ENG),
                new GroupFacts("bob", ENG, List.of(), false));
        assertTrue(TeamLibraryTurn.of(otherStarter).isEmpty(), "membership is the starter's, and only the conversation user's is known");
    }

    @Test
    void cadenceRun_ofAStandingTeamFiledInTheSpace_readsWithoutMembership() {
        Facts filed = new Facts(true, true, List.of(ENG), null, "system:team-cadence", Provenance.VERIFIED, List.of(),
                new GroupFacts("system:team-cadence", ENG, List.of(), true));
        assertFalse(TeamLibraryTurn.of(filed).isEmpty());
        Facts elsewhere = new Facts(true, true, List.of(ENG), null, "system:team-cadence", Provenance.VERIFIED, List.of(),
                new GroupFacts("system:team-cadence", "team:sales", List.of(), true));
        assertTrue(TeamLibraryTurn.of(elsewhere).isEmpty());
    }

    @Test
    void cadenceRun_withItsCreatorAsHumanMember_readsOnlyWhenTheCreatorIsAVerifiedMember() {
        GroupFacts group = new GroupFacts("alice", ENG, List.of("alice"), true);
        assertTrue(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.SELF_ASSERTED, List.of(ENG), group)).isEmpty());
        assertTrue(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.VERIFIED, List.of(), group)).isEmpty());
        assertFalse(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.VERIFIED, List.of(ENG), group)).isEmpty());
        assertFalse(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.SELF_ASSERTED, List.of(),
                new GroupFacts("alice", ENG, List.of(), true))).isEmpty(), "no HUMAN member");
    }
}
