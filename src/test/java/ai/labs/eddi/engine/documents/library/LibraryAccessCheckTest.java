/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LibraryAccessCheck}: actor × document → level, read against D§12.2.
 * One row per cell; each row group has a recorded mutation (WP-5b.1 changelog
 * fragment).
 */
@DisplayName("LibraryAccessCheck — actor × level")
class LibraryAccessCheckTest {

    private static final String REF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final TeamSpace ENG = TeamSpace.parse("team:engineering").orElseThrow();
    private static final TeamSpace SALES = TeamSpace.parse("team:sales").orElseThrow();

    /** A team document of engineering, contributed by carol. */
    private static final LibraryEntry ENG_DOC = entry(OwnerScope.TEAM, ENG.ownerKey(), "carol");
    /** alice's personal document. */
    private static final LibraryEntry ALICES = entry(OwnerScope.USER, LibraryIdentity.ownerKeyOf("alice"), "alice");
    /** A file still owned by its conversation. */
    private static final LibraryEntry CONVERSATIONS = entry(OwnerScope.CONVERSATION, "64b7f0c2a1d3e4f5a6b7c8d9", "alice");

    private static LibraryEntry entry(OwnerScope scope, String ownerKey, String contributor) {
        Instant now = Instant.parse("2026-12-17T10:00:00Z");
        return new LibraryEntry(REF, "Report", "report", scope, ownerKey, null, contributor, "report.pdf", "application/pdf", 10, 1, now, now, null,
                null);
    }

    private static CallerSpaces caller(String principal, String... groups) {
        return CallerSpaces.of(principal, Set.of(groups));
    }

    static Stream<Arguments> teamDocument() {
        return Stream.of(
                // Verified actors.
                Arguments.of("member who contributed it", caller("carol", "engineering"), Provenance.VERIFIED, false, AccessLevel.OWN),
                Arguments.of("member", caller("dave", "engineering"), Provenance.VERIFIED, false, AccessLevel.EDIT),
                Arguments.of("member through a nested spelling", caller("dave", "/engineering/"), Provenance.VERIFIED, false, AccessLevel.EDIT),
                Arguments.of("member of another team", caller("erin", "sales"), Provenance.VERIFIED, false, null),
                Arguments.of("member of a sub-team only", caller("erin", "engineering/backend"), Provenance.VERIFIED, false, null),
                Arguments.of("in no team", caller("erin"), Provenance.VERIFIED, false, null),
                Arguments.of("contributor who left the team", caller("carol", "sales"), Provenance.VERIFIED, false, null),
                Arguments.of("administrator, not a member", caller("root"), Provenance.VERIFIED, true, AccessLevel.OWN),
                // Not verified: nothing, whatever the teams or the role say.
                Arguments.of("self-asserted member", caller("dave", "engineering"), Provenance.SELF_ASSERTED, false, null),
                Arguments.of("self-asserted contributor", caller("carol", "engineering"), Provenance.SELF_ASSERTED, false, null),
                Arguments.of("self-asserted 'administrator' (authorization off)", caller("anonymous"), Provenance.SELF_ASSERTED, true, null),
                Arguments.of("no provenance", caller("dave", "engineering"), null, false, null),
                Arguments.of("anonymous administrator", CallerSpaces.ANONYMOUS, Provenance.VERIFIED, true, null),
                Arguments.of("no caller", null, Provenance.VERIFIED, true, null));
    }

    @ParameterizedTest(name = "{0} → {4}")
    @MethodSource("teamDocument")
    @DisplayName("a team document")
    void teamDocument(String actor, CallerSpaces caller, Provenance provenance, boolean admin, AccessLevel expected) {
        assertEquals(expected, LibraryAccessCheck.levelFor(caller, provenance, admin, ENG_DOC), actor);
    }

    static Stream<Arguments> teamLibrary() {
        return Stream.of(Arguments.of("member", caller("dave", "engineering"), Provenance.VERIFIED, false, AccessLevel.EDIT),
                Arguments.of("contributor of a document there", caller("carol", "engineering"), Provenance.VERIFIED, false, AccessLevel.EDIT),
                Arguments.of("non-member", caller("erin", "sales"), Provenance.VERIFIED, false, null),
                Arguments.of("administrator", caller("root"), Provenance.VERIFIED, true, AccessLevel.OWN),
                Arguments.of("self-asserted member", caller("dave", "engineering"), Provenance.SELF_ASSERTED, false, null),
                Arguments.of("self-asserted administrator", caller("root"), Provenance.SELF_ASSERTED, true, null));
    }

    @ParameterizedTest(name = "{0} → {4}")
    @MethodSource("teamLibrary")
    @DisplayName("a team library as a whole")
    void teamLibrary(String actor, CallerSpaces caller, Provenance provenance, boolean admin, AccessLevel expected) {
        assertEquals(expected, LibraryAccessCheck.levelForTeam(caller, provenance, admin, ENG.ownerKey()), actor);
    }

    @Test
    @DisplayName("another team's library is not this one's")
    void anotherTeam() {
        assertNull(LibraryAccessCheck.levelForTeam(caller("dave", "engineering"), Provenance.VERIFIED, false, SALES.ownerKey()));
    }

    static Stream<Arguments> personalDocument() {
        return Stream.of(Arguments.of("verified owner", caller("alice"), Provenance.VERIFIED, false, AccessLevel.OWN),
                Arguments.of("verified owner with teams", caller("alice", "engineering"), Provenance.VERIFIED, false, AccessLevel.OWN),
                Arguments.of("another user", caller("bob"), Provenance.VERIFIED, false, null),
                // The administrator override is for team documents only.
                Arguments.of("administrator", caller("root"), Provenance.VERIFIED, true, null),
                Arguments.of("self-asserted owner", caller("alice"), Provenance.SELF_ASSERTED, false, null));
    }

    @ParameterizedTest(name = "{0} → {4}")
    @MethodSource("personalDocument")
    @DisplayName("a personal document")
    void personalDocument(String actor, CallerSpaces caller, Provenance provenance, boolean admin, AccessLevel expected) {
        assertEquals(expected, LibraryAccessCheck.levelFor(caller, provenance, admin, ALICES), actor);
    }

    @Test
    @DisplayName("a conversation's file is no library document, for anyone")
    void conversationFile() {
        assertNull(LibraryAccessCheck.levelFor(caller("alice"), Provenance.VERIFIED, false, CONVERSATIONS));
        assertNull(LibraryAccessCheck.levelFor(caller("root"), Provenance.VERIFIED, true, CONVERSATIONS));
        assertNull(LibraryAccessCheck.levelFor(caller("alice"), Provenance.VERIFIED, true, null));
    }

    @Test
    @DisplayName("require answers below the level as 'not visible', never as forbidden")
    void require() {
        assertDoesNotThrow(() -> LibraryAccessCheck.require(AccessLevel.OWN, AccessLevel.VIEW));
        assertDoesNotThrow(() -> LibraryAccessCheck.require(AccessLevel.EDIT, AccessLevel.VIEW));
        assertThrows(LibraryAccessCheck.NotVisible.class, () -> LibraryAccessCheck.require(AccessLevel.EDIT, AccessLevel.OWN));
        assertThrows(LibraryAccessCheck.NotVisible.class, () -> LibraryAccessCheck.require(null, AccessLevel.VIEW));
        assertTrue(LibraryAccessCheck.allows(AccessLevel.OWN, AccessLevel.EDIT));
        assertFalse(LibraryAccessCheck.allows(null, AccessLevel.USE));
    }
}
