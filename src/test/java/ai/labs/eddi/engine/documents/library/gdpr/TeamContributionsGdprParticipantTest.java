/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.gdpr;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.TestErasureGuards;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.DeletionReason;
import ai.labs.eddi.engine.documents.library.team.InMemoryTeamLibrarySettingsStore;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryLimits;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettingsService;
import ai.labs.eddi.engine.documents.library.team.TeamLifecycleSettings.ContributorErasure;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("TeamContributionsGdprParticipant — what an erasure does with documents added to teams")
class TeamContributionsGdprParticipantTest {

    private static final String USER = "user-6aba70011a25f8be";
    private static final String OTHER = "user-6aba70011a25f8bf";
    private static final TeamSpace ENG = TeamSpace.parse("engineering/backend").orElseThrow();
    private static final TeamSpace SALES = TeamSpace.parse("sales").orElseThrow();

    private final InMemoryTeamLibrarySettingsStore register = new InMemoryTeamLibrarySettingsStore();
    private final DocumentLibraryAudit audit = mock(DocumentLibraryAudit.class);
    /** The documents, as the store has them. */
    private final List<LibraryEntry> documents = new ArrayList<>();
    private final Set<String> undeletable = new HashSet<>();
    private Optional<ContributorErasure> decision = Optional.of(ContributorErasure.KEEP);
    private IAttachmentStore store;
    private TeamContributionsGdprParticipant participant;
    private final IDocumentJobStore jobs = mock(IDocumentJobStore.class);
    private final ErasureGuard guard = TestErasureGuards.withoutWritersButCleanup(() -> this.cleanup);
    private TeamDocumentCleanup cleanup;

    @BeforeEach
    void setUp() {
        register.note(ENG.ownerKey(), ENG.spaceId());
        register.note(SALES.ownerKey(), SALES.spaceId());
        store = mock(IAttachmentStore.class);
        when(store.teamDocumentsContributedBy(anyString(), anyInt(), anyInt())).thenAnswer(i -> documents.stream()
                .filter(d -> d.contributedBy().equals(i.getArgument(0))).skip(i.<Integer>getArgument(1)).limit(i.<Integer>getArgument(2)).toList());
        when(store.pseudonymizeTeamReferences(anyString(), anyString(), anyBoolean())).thenAnswer(i -> {
            if (i.<Boolean>getArgument(2)) {
                documents.replaceAll(d -> d.contributedBy().equals(i.getArgument(0)) ? by(d, i.getArgument(1)) : d);
            }
            return 0L;
        });
        when(store.deleteLibraryDocument(anyString(), anyString())).thenAnswer(i -> {
            if (undeletable.contains(i.<String>getArgument(1))) {
                throw new IllegalStateException("backend down");
            }
            return documents.removeIf(d -> d.ownerKey().equals(i.getArgument(0)) && d.storageRef().equals(i.getArgument(1)));
        });
        when(store.teamDocument(anyString()))
                .thenAnswer(i -> documents.stream().filter(d -> d.storageRef().equals(i.getArgument(0))).findFirst());
        var teams = new TeamLibrarySettingsService(() -> register, () -> false, TeamLibraryLimits::defaults);
        cleanup = new TeamDocumentCleanup(() -> store, () -> jobs, () -> guard);
        participant = new TeamContributionsGdprParticipant(() -> store, teams, audit, id -> "gdpr-erased:k1:" + Integer.toHexString(id.hashCode()),
                () -> decision, cleanup);
    }

    private static LibraryEntry by(LibraryEntry d, String contributor) {
        return new LibraryEntry(d.storageRef(), d.title(), d.slug(), d.scope(), d.ownerKey(), null, contributor, d.filename(), d.mimeType(),
                d.sizeBytes(), d.pageCount(), d.savedAt(), d.lastAccessedAt(), d.removedAt(), null);
    }

    private void document(String slug, TeamSpace team, String contributor, boolean removed) {
        documents.add(new LibraryEntry("ref-" + slug, "Title", slug, OwnerScope.TEAM, team.ownerKey(), null, contributor, slug + ".pdf",
                "application/pdf", 1, 1, Instant.EPOCH, Instant.EPOCH, removed ? Instant.EPOCH : null, null));
    }

    @Test
    @DisplayName("keep: every document stays, pseudonymized, counted and listed for review — again on a second run")
    void keep() throws Exception {
        document("handbook", ENG, USER, false);
        document("old", SALES, USER, true);
        document("theirs", ENG, OTHER, false);

        for (int run = 0; run < 2; run++) {
            assertEquals("teamDocumentsRetained", participant.name());
            assertEquals(2, participant.erase(USER));
            assertEquals(List.of("team:engineering/backend/handbook (document kept; contributor pseudonymized)",
                    "team:sales/old (document kept; contributor pseudonymized)"), participant.reviewItems(USER));
        }

        assertEquals(3, documents.size());
        assertTrue(documents.stream().noneMatch(d -> USER.equals(d.contributedBy())));
        assertTrue(participant.reviewItems(USER).stream().noneMatch(item -> item.contains(USER) || item.contains("gdpr-erased")));
        verify(store, never()).deleteLibraryDocument(any(), any());
        verify(audit, times(1)).contributorPseudonymized(ENG.spaceId(), "ref-handbook");
        assertTrue(participant.reviewItems(OTHER).isEmpty(), "one person's items never show in another's erasure");
        assertNull(participant.export(USER));
    }

    @Test
    @DisplayName("keep and delete go through every page")
    void pages() throws Exception {
        for (int i = 0; i < 250; i++) {
            document("d" + i, ENG, USER, false);
        }
        assertEquals(250, participant.erase(USER));
        assertEquals(250, participant.reviewItems(USER).stream().distinct().count());

        decision = Optional.of(ContributorErasure.DELETE);
        assertEquals(250, participant.erase(USER), "what an erasure under keep left is deleted under delete");
        assertTrue(documents.isEmpty());
    }

    @Test
    @DisplayName("delete: everything they added goes, removed documents included, and nothing else; a second run finds nothing")
    void delete() throws Exception {
        decision = Optional.of(ContributorErasure.DELETE);
        document("handbook", ENG, USER, false);
        document("old", SALES, USER, true);
        document("theirs", ENG, OTHER, false);

        assertEquals("teamDocumentsDeleted", participant.name());
        assertEquals(2, participant.erase(USER));

        assertEquals(List.of("ref-theirs"), documents.stream().map(LibraryEntry::storageRef).toList());
        verify(store).pseudonymizeTeamReferences(anyString(), anyString(), eq(false));
        verify(audit).deleted(SALES.spaceId(), "ref-old", DeletionReason.CONTRIBUTOR_ERASED);
        assertTrue(participant.reviewItems(USER).isEmpty());
        assertEquals(0, participant.erase(USER));
    }

    @Test
    @DisplayName("delete: one that fails does not stop the others, fails the step, and is deleted by the retry")
    void partialFailure() {
        decision = Optional.of(ContributorErasure.DELETE);
        for (int i = 0; i < 150; i++) {
            document("d" + i, ENG, USER, false);
        }
        undeletable.addAll(Set.of("ref-d0", "ref-d70"));

        var e = assertThrows(IllegalStateException.class, () -> participant.erase(USER));

        assertTrue(e.getMessage().contains("148 document(s)") && e.getMessage().contains("2 could not"), e.getMessage());
        assertFalse(e.getMessage().contains(USER));
        assertEquals(2, documents.size(), "still under their contributor, so the retry finds them");
        undeletable.clear();
        assertEquals(2, participant.erase(USER));
    }

    @Test
    @DisplayName("delete: bytes that still await deletion fail the step")
    void pendingBytes() {
        decision = Optional.of(ContributorErasure.DELETE);
        document("handbook", ENG, USER, false);
        when(store.pendingTombstones(ENG.ownerKey())).thenReturn(1L);
        assertThrows(IllegalStateException.class, () -> participant.erase(USER));
        // The retry finds no document any more: the bytes are owed all the same.
        assertThrows(IllegalStateException.class, () -> participant.erase(USER));
        var owed = assertThrows(IllegalStateException.class, () -> guard.verifyNoPendingRemovals(USER));
        assertTrue(owed.getMessage().contains("pending removal"), owed.getMessage());

        when(store.pendingTombstones(ENG.ownerKey())).thenReturn(0L);
        assertDoesNotThrow(() -> participant.erase(USER));
        assertEquals(0, guard.pendingRemovalBacklog(), "nothing is owed any more");
    }

    @Test
    @DisplayName("delete: jobs the job store could not remove keep the erasure incomplete until it can")
    void jobsLeft() {
        decision = Optional.of(ContributorErasure.DELETE);
        document("handbook", ENG, USER, false);
        doThrow(new IllegalStateException("down")).when(jobs).deleteByRoot("ref-handbook");

        assertThrows(IllegalStateException.class, () -> participant.erase(USER));
        assertTrue(documents.isEmpty());
        assertThrows(IllegalStateException.class, () -> participant.erase(USER));

        reset(jobs);
        assertDoesNotThrow(() -> participant.erase(USER));
        verify(jobs).cancelByRoot("ref-handbook");
        verify(jobs).deleteByRoot("ref-handbook");
    }

    @Test
    @DisplayName("undecided: fails while the person has team documents, and only then")
    void undecided() {
        decision = Optional.empty();
        document("theirs", ENG, OTHER, false);
        assertEquals(0, participant.erase(USER));
        verify(store).pseudonymizeTeamReferences(anyString(), anyString(), eq(false));

        document("handbook", ENG, USER, false);
        var e = assertThrows(IllegalStateException.class, () -> participant.erase(USER));
        assertTrue(e.getMessage().contains("eddi.documents.team-library.on-contributor-erasure"), e.getMessage());
        assertEquals(2, documents.size());
    }

    @Test
    @DisplayName("a register that cannot be read stops no erasure, but fails the review list instead of shortening it")
    void registerDown() {
        document("handbook", ENG, USER, false);
        register.failing = true;
        assertEquals(1, participant.erase(USER));
        assertThrows(IllegalStateException.class, () -> participant.reviewItems(USER));
    }

    @Test
    @DisplayName("a library nobody noted is still listed")
    void unnotedTeam() throws Exception {
        document("handbook", TeamSpace.parse("unnoted").orElseThrow(), USER, false);
        participant.erase(USER);
        assertEquals(List.of("team:(unknown team)/handbook (document kept; contributor pseudonymized)"), participant.reviewItems(USER));
    }

    @Test
    @DisplayName("no user or no store: nothing")
    void nothing() throws Exception {
        assertEquals(0, participant.erase(" "));
        assertTrue(participant.reviewItems(null).isEmpty());
        store = null;
        assertEquals(0, participant.erase(USER));
        assertTrue(participant.reviewItems(USER).isEmpty());
    }

    @Test
    @DisplayName("delete: the guard's maintenance removes nothing of a document that is still there, and keeps owing")
    void maintenanceBeforeTheDelete() {
        decision = Optional.of(ContributorErasure.DELETE);
        document("handbook", ENG, USER, false);
        undeletable.add("ref-handbook");
        assertThrows(IllegalStateException.class, () -> participant.erase(USER));
        long owed = guard.pendingRemovalBacklog();

        guard.retryPending(TeamDocumentCleanup.NAME, null, null);

        verify(jobs, never()).cancelByRoot(anyString());
        verify(jobs, never()).deleteByRoot(anyString());
        assertEquals(owed, guard.pendingRemovalBacklog(), "neither the jobs nor the bytes are cleared");

        undeletable.clear();
        assertEquals(1, participant.erase(USER));
        verify(jobs).deleteByRoot("ref-handbook");
        assertEquals(0, guard.pendingRemovalBacklog());
    }

    @Test
    @DisplayName("delete: a document the person no longer is the contributor of owes nothing more")
    void noLongerTheirs() {
        decision = Optional.of(ContributorErasure.DELETE);
        document("handbook", ENG, USER, false);
        undeletable.add("ref-handbook");
        assertThrows(IllegalStateException.class, () -> participant.erase(USER));
        documents.replaceAll(d -> by(d, OTHER));

        guard.retryPending(TeamDocumentCleanup.NAME, null, null);

        assertEquals(0, guard.pendingRemovalBacklog());
        verify(jobs, never()).deleteByRoot(anyString());
    }

    @Test
    @DisplayName("undecided: documents an earlier keep erasure pseudonymized are still the person's")
    void undecidedAfterKeep() {
        decision = Optional.of(ContributorErasure.KEEP);
        document("handbook", ENG, USER, false);
        participant.erase(USER);
        decision = Optional.empty();

        var e = assertThrows(IllegalStateException.class, () -> participant.erase(USER));
        assertTrue(e.getMessage().contains("eddi.documents.team-library.on-contributor-erasure"), e.getMessage());
    }
}
