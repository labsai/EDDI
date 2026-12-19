/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.security.spaces.SpaceTenants;
import ai.labs.eddi.engine.security.spaces.Subjects;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("TeamSpace — one owner key per team, however it is spelled")
class TeamSpaceTest {

    @ParameterizedTest
    @ValueSource(strings = {"team:engineering/backend", "engineering/backend", "/engineering/backend", "/engineering/backend/",
            "  team:engineering/backend  "})
    @DisplayName("every spelling of a team is the same space and owner key")
    void spellings(String spelling) {
        TeamSpace team = TeamSpace.parse(spelling).orElseThrow();
        assertEquals("team:engineering/backend", team.spaceId());
        assertEquals("engineering/backend", team.path());
        assertEquals(SpaceTenants.tenantFor(Subjects.teamSpace("/engineering/backend")), team.ownerKey());
    }

    @Test
    @DisplayName("a token's team subject parses to the same team")
    void teamSubject() {
        String subject = Subjects.team("/engineering");
        assertEquals(TeamSpace.parse("engineering"), TeamSpace.parse(subject));
    }

    @Test
    @DisplayName("a sub-team is another team")
    void subTeam() {
        assertNotEquals(TeamSpace.parse("engineering").orElseThrow().ownerKey(), TeamSpace.parse("engineering/backend").orElseThrow().ownerKey());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  ", "user:alice", "team:", "/", "team:/"})
    @DisplayName("no team: blank, a personal space, no group name")
    void notATeam(String value) {
        assertEquals(Optional.empty(), TeamSpace.parse(value));
    }

    @Test
    @DisplayName("membership is found by recomputing the caller's own keys, never by parsing a key")
    void memberTeamFor() {
        TeamSpace eng = TeamSpace.parse("engineering").orElseThrow();
        assertEquals(Optional.of(eng), TeamSpace.memberTeamFor(List.of("team:sales", "team:engineering"), eng.ownerKey()));
        assertTrue(TeamSpace.memberTeamFor(List.of("team:sales"), eng.ownerKey()).isEmpty());
        assertTrue(TeamSpace.memberTeamFor(List.of(), eng.ownerKey()).isEmpty());
        assertTrue(TeamSpace.memberTeamFor(null, eng.ownerKey()).isEmpty());
        assertTrue(TeamSpace.memberTeamFor(List.of("team:engineering"), null).isEmpty());
    }
}
