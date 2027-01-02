/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.DeletionReason;
import ai.labs.eddi.engine.documents.library.team.InMemoryTeamLibrarySettingsStore;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryLimits;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettings;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettingsService;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.documents.library.team.TeamSpaceLookup;
import ai.labs.eddi.engine.documents.library.team.TeamSpaceLookup.State;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("TeamLibraryReaper — orphaned teams and team retention")
class TeamLibraryReaperTest {

    private static final Instant START = Instant.parse("2026-12-17T10:00:00Z");
    private static final TeamSpace ENG = TeamSpace.parse("engineering").orElseThrow();
    private static final TeamSpace SALES = TeamSpace.parse("sales").orElseThrow();

    private final InMemoryTeamLibrarySettingsStore register = new InMemoryTeamLibrarySettingsStore();
    private final TeamSpaceLookup spaces = mock(TeamSpaceLookup.class);
    private final DocumentLibraryAudit audit = mock(DocumentLibraryAudit.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<LibraryEntry> documents = new ArrayList<>();
    private final Set<String> undeletable = new HashSet<>();
    private IAttachmentStore store;
    private boolean enabled = true;
    private int graceDays = 90;

    @BeforeEach
    void setUp() {
        store = mock(IAttachmentStore.class);
        when(store.expired(any(), anyInt(), anyInt())).thenReturn(List.of());
        when(store.removedBefore(any(), anyInt(), anyInt())).thenReturn(List.of());
        when(store.listByOwner(anyString(), isNull(), anyBoolean(), anyInt(), anyInt()))
                .thenAnswer(i -> page(d -> d.ownerKey().equals(i.getArgument(0)) && (i.<Boolean>getArgument(2) || !d.removed()), i.getArgument(3),
                        i.getArgument(4)));
        when(store.expiredOfTeam(anyString(), anyInt(), any(), anyInt(), anyInt())).thenAnswer(i -> page(d -> d.ownerKey().equals(i.getArgument(0))
                && !d.removed() && i.<Integer>getArgument(1) > 0
                && !d.lastAccessedAt().plus(Duration.ofDays(i.<Integer>getArgument(1))).isAfter(i.getArgument(2)), i.getArgument(3),
                i.getArgument(4)));
        when(store.getLibraryEntry(anyString(), anyString())).thenAnswer(i -> documents.stream().filter(d -> d.storageRef().equals(i.getArgument(1)))
                .findFirst());
        when(store.deleteLibraryDocument(anyString(), anyString())).thenAnswer(i -> {
            if (undeletable.contains(i.<String>getArgument(1))) {
                throw new IllegalStateException("backend down");
            }
            return documents.removeIf(d -> d.storageRef().equals(i.getArgument(1)));
        });
        // As the real stores: only what was in the library by then.
        when(store.deleteLibraryDocumentSavedBy(anyString(), anyString(), any())).thenAnswer(i -> {
            if (undeletable.contains(i.<String>getArgument(1))) {
                throw new IllegalStateException("backend down");
            }
            Instant by = i.getArgument(2);
            return documents.removeIf(d -> d.storageRef().equals(i.getArgument(1)) && !d.savedAt().isAfter(by));
        });
        when(spaces.lookup(anyString())).thenReturn(State.EXISTS);
        register.note(ENG.ownerKey(), ENG.spaceId());
    }

    private List<LibraryEntry> page(Predicate<LibraryEntry> which, int offset, int limit) {
        return documents.stream().filter(which).skip(offset).limit(limit).toList();
    }

    private DocumentLibraryReaper.Result reapOn(int day) {
        var settings = new TeamLibrarySettingsService(() -> register, () -> enabled, () -> new TeamLibraryLimits(500, 0, 365, false, 1));
        return new DocumentLibraryReaper(store, DocumentSettings.none(), meters, Clock.fixed(START.plus(Duration.ofDays(day)), ZoneOffset.UTC))
                .withTeams(new TeamLibraryReaper(settings, spaces, audit, meters, () -> graceDays)).reap();
    }

    private void document(String ref, TeamSpace team, Instant lastAccessed, boolean removed) {
        document(ref, team, START, lastAccessed, removed);
    }

    private void document(String ref, TeamSpace team, Instant saved, Instant lastAccessed, boolean removed) {
        documents.add(new LibraryEntry(ref, "Title", ref, OwnerScope.TEAM, team.ownerKey(), null, "user-1", "a.pdf", "application/pdf", 1, 1, saved,
                lastAccessed, removed ? START : null, null));
    }

    private Instant orphanedSince(TeamSpace team) {
        return register.register.get(team.ownerKey()).orphanedSince();
    }

    private double transitions(String transition) {
        var counter = meters.find(TeamLibraryReaper.METER_ORPHANS).tag("transition", transition).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("a space that is gone: marked, closed to conversations, and purged only after the grace period")
    void orphanedThenPurged() {
        document("active", ENG, START, false);
        document("removed", ENG, START, true);
        register.note(SALES.ownerKey(), SALES.spaceId());
        document("sales", SALES, START, false);
        when(spaces.lookup(ENG.spaceId())).thenReturn(State.GONE);

        reapOn(0);
        assertEquals(START, orphanedSince(ENG));
        assertNull(orphanedSince(SALES));
        verify(store).revokeGrantsOfTeam(ENG.ownerKey());
        verify(store, never()).revokeGrantsOfTeam(SALES.ownerKey());
        verify(audit).orphaned(ENG.spaceId());

        reapOn(89);
        assertEquals(3, documents.size(), "one day short");
        assertEquals(START, orphanedSince(ENG), "a later pass does not move the start");

        assertEquals(2, reapOn(90).orphaned());
        assertEquals(List.of("sales"), documents.stream().map(LibraryEntry::storageRef).toList());
        verify(audit).deleted(ENG.spaceId(), "removed", DeletionReason.ORPHANED);
        assertEquals(1, transitions("orphaned"));
        assertEquals(2, meters.counter(DocumentLibraryReaper.METER_REAPED, "reason", "orphaned").count());
        assertEquals(0, reapOn(91).orphaned());
    }

    @Test
    @DisplayName("a space that comes back keeps its documents, and a later loss starts a new grace period")
    void returns() {
        document("active", ENG, START.plus(Duration.ofDays(100)), false);
        when(spaces.lookup(ENG.spaceId())).thenReturn(State.GONE);
        reapOn(0);
        when(spaces.lookup(ENG.spaceId())).thenReturn(State.EXISTS);
        reapOn(80);
        assertNull(orphanedSince(ENG));
        verify(audit).returned(ENG.spaceId());

        when(spaces.lookup(ENG.spaceId())).thenReturn(State.GONE);
        reapOn(100);
        assertEquals(START.plus(Duration.ofDays(100)), orphanedSince(ENG));
        reapOn(120);
        assertEquals(1, documents.size());
    }

    @Test
    @DisplayName("a document put into the library of a team long gone gets a whole grace period of its own")
    void addedAfterTheGracePeriod() {
        when(spaces.lookup(ENG.spaceId())).thenReturn(State.GONE);
        reapOn(0);
        reapOn(95);
        // As every add and move does: noted first, and the grace period started over
        // once the document is in.
        register.note(ENG.ownerKey(), ENG.spaceId());
        document("moved-in", ENG, START.plus(Duration.ofDays(96)), START.plus(Duration.ofDays(96)), false);
        register.restartOrphaned(ENG.ownerKey(), START.plus(Duration.ofDays(96)));
        reapOn(96);
        reapOn(180);
        assertEquals(1, documents.size());
        assertEquals(1, reapOn(186).orphaned());
    }

    @Test
    @DisplayName("a document put in while the purge runs is kept, and gets a whole grace period of its own")
    void addedWhileThePurgeRuns() {
        document("old", ENG, START, false);
        register.markOrphaned(ENG.ownerKey(), START);
        when(spaces.lookup(ENG.spaceId())).thenReturn(State.GONE);
        // The team came back and added a file after the check, before the listing.
        when(store.revokeGrantsOfTeam(ENG.ownerKey())).thenAnswer(i -> {
            document("new", ENG, START.plus(Duration.ofDays(100)), START.plus(Duration.ofDays(100)), false);
            return 0L;
        });

        assertEquals(1, reapOn(100).orphaned());

        assertEquals(List.of("new"), documents.stream().map(LibraryEntry::storageRef).toList());
        assertEquals(START.plus(Duration.ofDays(100)), orphanedSince(ENG), "what is left starts a period of its own");
    }

    @Test
    @DisplayName("the team's retention rests while the space is gone, from the first pass on")
    void retentionWaitsForTheGracePeriod() {
        register.write(ENG.ownerKey(), new TeamLibrarySettings(ENG.spaceId(), null, null, 30, false, null));
        document("stale", ENG, START.minus(Duration.ofDays(31)), false);
        when(spaces.lookup(ENG.spaceId())).thenReturn(State.GONE);
        reapOn(0);
        reapOn(40);
        when(spaces.lookup(ENG.spaceId())).thenReturn(State.UNKNOWN);
        reapOn(50);
        assertEquals(1, documents.size());
    }

    @Test
    @DisplayName("an orphan step that failed leaves the retention for the next pass")
    void retentionWaitsForTheOrphanStep() {
        register.write(ENG.ownerKey(), new TeamLibrarySettings(ENG.spaceId(), null, null, 30, false, null));
        document("stale", ENG, START.minus(Duration.ofDays(31)), false);
        when(spaces.lookup(ENG.spaceId())).thenThrow(new IllegalStateException("down"));
        assertEquals(1, reapOn(0).failed());
        assertEquals(1, documents.size());
    }

    @Test
    @DisplayName("a lookup that cannot tell starts nothing, ends nothing and deletes nothing")
    void unknown() {
        document("active", ENG, START.plus(Duration.ofDays(200)), false);
        when(spaces.lookup(ENG.spaceId())).thenReturn(State.UNKNOWN);
        reapOn(0);
        assertNull(orphanedSince(ENG));
        verify(store, never()).revokeGrantsOfTeam(any());

        when(spaces.lookup(ENG.spaceId())).thenReturn(State.GONE);
        reapOn(1);
        when(spaces.lookup(ENG.spaceId())).thenReturn(State.UNKNOWN);
        reapOn(200);
        assertEquals(1, documents.size(), "long past the grace period, but nobody can tell");
        assertEquals(START.plus(Duration.ofDays(1)), orphanedSince(ENG));
        assertEquals(2, transitions("unknown"));
    }

    @Test
    @DisplayName("the space is looked up again before every batch: one that cannot tell any more stops the purge")
    void lookedUpBeforeEachBatch() {
        for (int i = 0; i < 150; i++) {
            document("d" + i, ENG, START.plus(Duration.ofDays(100)), false);
        }
        register.markOrphaned(ENG.ownerKey(), START);
        // The pass, the first batch, the second batch.
        when(spaces.lookup(ENG.spaceId())).thenReturn(State.GONE, State.GONE, State.UNKNOWN);
        assertEquals(100, reapOn(100).orphaned());
        assertEquals(50, documents.size());
    }

    @Test
    @DisplayName("a grace period that ended while the pass ran is not completed")
    void clearedMeanwhile() {
        document("active", ENG, START.plus(Duration.ofDays(100)), false);
        register.markOrphaned(ENG.ownerKey(), START);
        when(spaces.lookup(ENG.spaceId())).thenReturn(State.GONE);
        when(store.revokeGrantsOfTeam(ENG.ownerKey())).thenAnswer(i -> {
            register.clearOrphaned(ENG.ownerKey());
            return 0L;
        });
        assertEquals(0, reapOn(100).orphaned());
        assertEquals(1, documents.size());
    }

    @Test
    @DisplayName("the shorter of the operator's and the team's retention deletes active documents; removed ones are the purge's")
    void retention() {
        document("stale", ENG, START.minus(Duration.ofDays(31)), false);
        document("fresh", ENG, START.minus(Duration.ofDays(29)), false);
        document("removed", ENG, START.minus(Duration.ofDays(31)), true);
        assertTrue(reapOn(0).isEmpty(), "the operator's 365 days");

        register.write(ENG.ownerKey(), new TeamLibrarySettings(ENG.spaceId(), null, null, 30, false, null));
        assertEquals(1, reapOn(0).expired());
        assertEquals(List.of("fresh", "removed"), documents.stream().map(LibraryEntry::storageRef).toList());
        verify(audit).expired(ENG.spaceId(), "stale");
        assertEquals(1, meters.counter(DocumentLibraryReaper.METER_REAPED, "reason", "team-expired").count());
    }

    @Test
    @DisplayName("documents that fail do not hold up the others, nor their team the other teams")
    void failuresAreContained() {
        register.note(SALES.ownerKey(), SALES.spaceId());
        for (int i = 0; i < 120; i++) {
            document("d" + i, ENG, START.minus(Duration.ofDays(400)), false);
        }
        document("sales", SALES, START.minus(Duration.ofDays(400)), false);
        undeletable.addAll(Set.of("d0", "d1"));
        when(store.revokeGrantsOfTeam(SALES.ownerKey())).thenThrow(new IllegalStateException("down"));
        when(spaces.lookup(SALES.spaceId())).thenReturn(State.GONE);

        var result = reapOn(0);

        assertEquals(118, result.expired());
        assertEquals(3, result.failed(), "two documents and the other team's orphan step");
        assertEquals(3, documents.size());
        assertEquals(Set.of(ENG.ownerKey(), SALES.ownerKey()), register.checked.keySet());
    }

    @Test
    @DisplayName("a pass is bounded, and the next one goes on with the teams it did not reach")
    void bounded() {
        register.note(SALES.ownerKey(), SALES.spaceId());
        for (int i = 0; i < 1100; i++) {
            document("d" + i, ENG, START.minus(Duration.ofDays(400)), false);
        }
        document("sales", SALES, START.minus(Duration.ofDays(400)), false);
        assertEquals(1000, reapOn(0).expired());
        assertEquals(Set.of(ENG.ownerKey()), register.checked.keySet());
        assertEquals(101, reapOn(1).expired());
        assertTrue(documents.isEmpty());
    }

    @Test
    @DisplayName("libraries with nothing due cost no budget: one pass checks them all")
    void idleLibrariesCostNothing() {
        for (int i = 0; i < 40; i++) {
            TeamSpace team = TeamSpace.parse("team-" + i).orElseThrow();
            register.note(team.ownerKey(), team.spaceId());
            register.markOrphaned(team.ownerKey(), START.minus(Duration.ofDays(100)));
            when(spaces.lookup(team.spaceId())).thenReturn(State.GONE);
        }
        reapOn(0);
        assertEquals(41, register.checked.size());
    }

    @Test
    @DisplayName("an unreadable register is a failed step; with the team library off nothing is looked at")
    void registerDownOrOff() {
        document("stale", ENG, START.minus(Duration.ofDays(400)), false);
        register.failing = true;
        assertEquals(1, reapOn(0).failed());
        register.failing = false;
        enabled = false;
        assertTrue(reapOn(0).isEmpty());
        verify(spaces, never()).lookup(eq(ENG.spaceId()));
        assertEquals(Optional.empty(), Optional.ofNullable(register.checked.get(ENG.ownerKey())));
        assertEquals(1, documents.size());
    }

    @Test
    @DisplayName("the final purge of a removed team document is audited, one that failed is not, and a personal one never")
    void purgeIsAudited() {
        document("gone", ENG, START, true);
        document("stuck", ENG, START, true);
        undeletable.add("stuck");
        documents.add(new LibraryEntry("personal", "Title", "personal", OwnerScope.USER, "space-alice", null, "alice", "a.pdf", "application/pdf", 1,
                1, START, START, START, null));
        when(store.removedBefore(any(), anyInt(), anyInt())).thenAnswer(i -> page(LibraryEntry::removed, i.getArgument(1), i.getArgument(2)));

        assertEquals(2, reapOn(31).purged());

        verify(audit).deleted(ENG.spaceId(), "gone", DeletionReason.REMOVED);
        verify(audit, times(1)).deleted(any(), any(), any());
    }

    @Test
    @DisplayName("a purge whose team cannot be looked up is recorded without the team, and the pass goes on")
    void purgeOfAnUnknownTeam() {
        TeamSpace unnoted = TeamSpace.parse("team:unnoted").orElseThrow();
        document("gone", unnoted, START, true);
        when(store.removedBefore(any(), anyInt(), anyInt())).thenAnswer(i -> page(LibraryEntry::removed, i.getArgument(1), i.getArgument(2)));

        assertEquals(1, reapOn(31).purged());

        verify(audit).deleted(null, "gone", DeletionReason.REMOVED);
    }
}
