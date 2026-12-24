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
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.doAnswer;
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
        when(directory.searchTeams("", 2)).thenReturn(List.of("team:sales"));
        when(directory.searchTeams("", 1)).thenReturn(List.of("team:sales"));
    }

    @Test
    @DisplayName("a sign-in that brings the team back into an empty directory while it is asked: not gone")
    void restoredWhileAsked() {
        var signedIn = new AtomicBoolean();
        when(directory.teamExists(ENG)).thenAnswer(i -> signedIn.get());
        for (int limit = 1; limit <= 2; limit++) {
            when(directory.searchTeams("", limit)).thenAnswer(i -> {
                // Signs in during the first read; the directory was empty before.
                boolean before = signedIn.getAndSet(true);
                return before ? List.of(ENG) : List.of();
            });
        }
        assertNotEquals(State.GONE, lookup.lookup(ENG));
        // doAnswer: stubbing with when() would run the answers above and sign in early.
        doAnswer(i -> signedIn.getAndSet(true)).when(directory).teamExists(ENG);
        for (int limit = 1; limit <= 2; limit++) {
            doAnswer(i -> signedIn.get() ? List.of(ENG) : List.of()).when(directory).searchTeams("", limit);
        }
        signedIn.set(false);
        assertNotEquals(State.GONE, lookup.lookup(ENG), "a sign-in between the two reads");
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
        for (int limit = 1; limit <= 2; limit++) {
            when(directory.searchTeams("", limit)).thenReturn(List.of());
        }
        assertEquals(State.UNKNOWN, lookup.lookup(ENG), "a directory without any team says nothing about this one");
        for (int limit = 1; limit <= 2; limit++) {
            when(directory.searchTeams("", limit)).thenThrow(new IllegalStateException("down"));
        }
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
