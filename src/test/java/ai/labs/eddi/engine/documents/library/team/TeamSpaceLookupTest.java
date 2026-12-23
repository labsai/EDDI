/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.documents.library.team.TeamSpaceLookup.State;
import ai.labs.eddi.engine.security.spaces.directory.IUserDirectoryStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("TeamSpaceLookup — gone only on positive evidence")
class TeamSpaceLookupTest {

    private static final String ENG = "team:engineering";

    private final IUserDirectoryStore directory = mock(IUserDirectoryStore.class);
    private boolean active = true;
    private TeamSpaceLookup lookup;

    @BeforeEach
    void setUp() {
        lookup = new TeamSpaceLookup(() -> active, () -> directory);
        when(directory.searchTeams("", 1)).thenReturn(List.of("team:sales"));
    }

    @Test
    @DisplayName("somebody is in the team: it exists; other teams are known and nobody is in this one: gone")
    void knownEitherWay() {
        assertEquals(State.GONE, lookup.lookup(ENG));
        when(directory.teamExists(ENG)).thenReturn(true);
        assertEquals(State.EXISTS, lookup.lookup(ENG));
    }

    @Test
    @DisplayName("no directory, a failing one, an empty one or an unnamed team: unknown")
    void unknown() {
        assertEquals(State.UNKNOWN, lookup.lookup(null));
        when(directory.searchTeams("", 1)).thenReturn(List.of());
        assertEquals(State.UNKNOWN, lookup.lookup(ENG), "a directory without any team says nothing about this one");
        when(directory.searchTeams("", 1)).thenThrow(new IllegalStateException("down"));
        assertEquals(State.UNKNOWN, lookup.lookup(ENG));
        when(directory.teamExists(ENG)).thenThrow(new IllegalStateException("down"));
        assertEquals(State.UNKNOWN, lookup.lookup(ENG));
        assertEquals(State.UNKNOWN, new TeamSpaceLookup(() -> true, () -> null).lookup(ENG));
    }

    @Test
    @DisplayName("a directory that is not active is not asked, whatever its rows say")
    void inactive() {
        active = false;
        assertEquals(State.UNKNOWN, lookup.lookup(ENG));
        verifyNoInteractions(directory);
    }
}
