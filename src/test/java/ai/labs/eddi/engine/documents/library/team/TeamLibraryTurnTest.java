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
    void cadenceRun_ofAStandingTeamFiledInTheSpace_readsWithoutAToken_whenItsCreatorIsInTheTeam() {
        assertFalse(TeamLibraryTurn.of(cadence(ENG, ENG)).isEmpty());
        assertTrue(TeamLibraryTurn.of(cadence("team:sales", ENG)).isEmpty(), "the group is filed elsewhere");
        assertTrue(TeamLibraryTurn.of(cadence(ENG, "team:sales")).isEmpty(), "the creator is in another team");
        assertTrue(TeamLibraryTurn.of(cadence(ENG, null)).isEmpty(), "nothing is known of the creator");
        assertTrue(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "system:team-cadence", Provenance.VERIFIED, List.of(),
                new GroupFacts("system:team-cadence", ENG, List.of(), true))).isEmpty(), "nor by default");
    }

    private static Facts cadence(String groupSpace, String creatorsTeam) {
        return new Facts(true, true, List.of(ENG), null, "system:team-cadence", Provenance.VERIFIED, List.of(),
                new GroupFacts("system:team-cadence", groupSpace, List.of(), true, false, creatorsTeam));
    }

    @Test
    void cadenceRun_withItsCreatorAsHumanMember_readsOnlyWhenTheCreatorIsAVerifiedMember() {
        GroupFacts group = new GroupFacts("alice", ENG, List.of("alice"), true, false, ENG);
        assertTrue(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.SELF_ASSERTED, List.of(ENG), group)).isEmpty());
        assertTrue(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.VERIFIED, List.of(), group)).isEmpty());
        assertFalse(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.VERIFIED, List.of(ENG), group)).isEmpty());
        assertFalse(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.SELF_ASSERTED, List.of(),
                new GroupFacts("alice", ENG, List.of(), true, false, ENG))).isEmpty(), "no HUMAN member");
    }

    @Test
    void calleeOfDiscussionWithOutsiderIsRefused() {
        // The facts of the discussion a delegation came out of: a HUMAN member who is
        // not the starter cannot be verified, so the callee reads no team documents.
        GroupFacts audience = new GroupFacts("alice", ENG, List.of("alice", "xavier"), false);
        assertTrue(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.VERIFIED, List.of(ENG), audience)).isEmpty());
        assertTrue(TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.VERIFIED, List.of(ENG),
                GroupFacts.unreadable())).isEmpty(), "a discussion nobody can read is not vouched for");
    }

    @Test
    void calleeOfDiscussionWithOnlyItsStarter_filedInTheTeam_reads() {
        GroupFacts audience = new GroupFacts("alice", ENG, List.of("alice"), false);
        assertEquals(1, TeamLibraryTurn.of(new Facts(true, true, List.of(ENG), null, "alice", Provenance.VERIFIED, List.of(ENG), audience))
                .readable().size());
    }

    @Test
    void plainOneToOneMemberIsAdmitted() {
        assertEquals(1, TeamLibraryTurn.of(oneToOne(List.of(ENG), null, List.of(ENG), true)).readable().size());
    }
}
