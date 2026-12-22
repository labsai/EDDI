/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DocumentLibraryReaper — retention and the soft-delete purge")
class DocumentLibraryReaperTest {

    private static final Instant NOW = Instant.parse("2026-12-17T10:00:00Z");
    private static final String KEY_A = "space-tenant-6aba70011a25f8be7920e1a1";
    private static final String KEY_B = "space-tenant-6aba70011a25f8be7920e1a2";

    private IAttachmentStore store;
    private SimpleMeterRegistry meters;
    private DocumentLibraryReaper reaper;

    @BeforeEach
    void setUp() {
        store = mock(IAttachmentStore.class);
        meters = new SimpleMeterRegistry();
        reaper = new DocumentLibraryReaper(store, DocumentSettings.none(), meters, Clock.fixed(NOW, ZoneOffset.UTC));
        when(store.expired(any(), anyInt(), anyInt())).thenReturn(List.of());
        when(store.removedBefore(any(), anyInt(), anyInt())).thenReturn(List.of());
    }

    private static LibraryEntry entry(String ref, String ownerKey, Instant lastAccessed, Instant removedAt) {
        return new LibraryEntry(ref, "Title", "title", OwnerScope.USER, ownerKey, null, "user-1", "a.pdf", "application/pdf", 10, 1,
                NOW.minus(Duration.ofDays(400)), lastAccessed, removedAt, null);
    }

    /** The store answers getLibraryEntry with exactly what it listed. */
    private void unchanged(LibraryEntry... entries) {
        for (LibraryEntry e : entries) {
            when(store.getLibraryEntry(e.ownerKey(), e.storageRef())).thenReturn(Optional.of(e));
            when(store.deleteLibraryDocument(e.ownerKey(), e.storageRef())).thenReturn(true);
        }
    }

    @Test
    @DisplayName("an empty pass does nothing and reports nothing")
    void nothingDue() {
        DocumentLibraryReaper.Result result = reaper.reap();
        assertTrue(result.isEmpty());
        verify(store, never()).deleteLibraryDocument(anyString(), anyString());
    }

    @Test
    @DisplayName("every pass sweeps pending blob deletions, batch by batch and bounded")
    void sweepsPendingBytesBounded() {
        when(store.sweepTombstones(DocumentLibraryReaper.BATCH)).thenReturn(DocumentLibraryReaper.BATCH);

        assertTrue(reaper.reap().isEmpty());

        verify(store, times(DocumentLibraryReaper.MAX_BATCHES)).sweepTombstones(DocumentLibraryReaper.BATCH);
        verify(store, never()).deleteByOwner(anyString());
    }

    @Test
    @DisplayName("a sweep that fails is contained and counts as a failed step")
    void sweepFailureIsContained() {
        when(store.sweepTombstones(anyInt())).thenThrow(new IllegalStateException("boom"));

        assertEquals(1, reaper.reap().failed());
    }

    @Test
    @DisplayName("expired documents are deleted under the owner key they were listed with")
    void deletesExpiredOfTheRightOwner() {
        LibraryEntry a = entry("ref-a", KEY_A, NOW.minus(Duration.ofDays(366)), null);
        LibraryEntry b = entry("ref-b", KEY_B, NOW.minus(Duration.ofDays(370)), null);
        when(store.expired(eq(NOW), anyInt(), anyInt())).thenReturn(List.of(b, a)).thenReturn(List.of());
        unchanged(a, b);

        DocumentLibraryReaper.Result result = reaper.reap();

        assertEquals(2, result.expired());
        verify(store).deleteLibraryDocument(KEY_A, "ref-a");
        verify(store).deleteLibraryDocument(KEY_B, "ref-b");
        verify(store, never()).deleteLibraryDocument(KEY_A, "ref-b");
        verify(store, never()).deleteLibraryDocument(KEY_B, "ref-a");
        assertEquals(2.0, meters.counter(DocumentLibraryReaper.METER_REAPED, "reason", "expired").count());
    }

    @Test
    @DisplayName("a document opened between listing and deletion is not deleted")
    void openedSinceListingIsKept() {
        LibraryEntry listed = entry("ref-a", KEY_A, NOW.minus(Duration.ofDays(366)), null);
        LibraryEntry opened = entry("ref-a", KEY_A, NOW.minus(Duration.ofMinutes(1)), null);
        when(store.expired(eq(NOW), anyInt(), anyInt())).thenReturn(List.of(listed));
        when(store.getLibraryEntry(KEY_A, "ref-a")).thenReturn(Optional.of(opened));

        DocumentLibraryReaper.Result result = reaper.reap();

        assertEquals(0, result.expired());
        assertEquals(1, result.skipped());
        verify(store, never()).deleteLibraryDocument(anyString(), anyString());
    }

    @Test
    @DisplayName("an expired document removed meanwhile is left to the purge")
    void removedMeanwhileIsLeftToThePurge() {
        LibraryEntry listed = entry("ref-a", KEY_A, NOW.minus(Duration.ofDays(366)), null);
        LibraryEntry removed = entry("ref-a", KEY_A, listed.lastAccessedAt(), NOW.minus(Duration.ofDays(1)));
        when(store.expired(eq(NOW), anyInt(), anyInt())).thenReturn(List.of(listed));
        when(store.getLibraryEntry(KEY_A, "ref-a")).thenReturn(Optional.of(removed));

        assertEquals(0, reaper.reap().expired());
        verify(store, never()).deleteLibraryDocument(anyString(), anyString());
    }

    @Test
    @DisplayName("soft-removed documents are purged only past the grace period, and only while still removed")
    void purgesOnlyPastGraceAndStillRemoved() {
        LibraryEntry stale = entry("ref-old", KEY_A, NOW.minus(Duration.ofDays(60)), NOW.minus(Duration.ofDays(31)));
        LibraryEntry restored = entry("ref-back", KEY_A, NOW.minus(Duration.ofDays(60)), NOW.minus(Duration.ofDays(40)));
        Instant cutoff = NOW.minus(Duration.ofDays(LibraryRetention.DEFAULT_REMOVAL_GRACE_DAYS));
        when(store.removedBefore(eq(cutoff), anyInt(), anyInt())).thenReturn(List.of(restored, stale));
        unchanged(stale);
        when(store.getLibraryEntry(KEY_A, "ref-back")).thenReturn(Optional.of(entry("ref-back", KEY_A, restored.lastAccessedAt(), null)));

        DocumentLibraryReaper.Result result = reaper.reap();

        assertEquals(1, result.purged());
        assertEquals(1, result.skipped());
        verify(store).removedBefore(cutoff, 0, DocumentLibraryReaper.BATCH);
        verify(store).deleteLibraryDocument(KEY_A, "ref-old");
        verify(store, never()).deleteLibraryDocument(KEY_A, "ref-back");
        assertEquals(1.0, meters.counter(DocumentLibraryReaper.METER_REAPED, "reason", "removed").count());
    }

    @Test
    @DisplayName("a purge candidate removed again after a restore (another removal time) waits for its own grace period")
    void removedAgainIsNotPurged() {
        LibraryEntry listed = entry("ref-a", KEY_A, NOW.minus(Duration.ofDays(60)), NOW.minus(Duration.ofDays(31)));
        when(store.removedBefore(any(), anyInt(), anyInt())).thenReturn(List.of(listed));
        when(store.getLibraryEntry(KEY_A, "ref-a"))
                .thenReturn(Optional.of(entry("ref-a", KEY_A, listed.lastAccessedAt(), NOW.minus(Duration.ofHours(1)))));

        assertEquals(0, reaper.reap().purged());
        verify(store, never()).deleteLibraryDocument(anyString(), anyString());
    }

    @Test
    @DisplayName("batches: a full batch is followed by the next, until a short one")
    void batches() {
        List<LibraryEntry> first = new ArrayList<>();
        for (int i = 0; i < DocumentLibraryReaper.BATCH; i++) {
            first.add(entry("ref-" + i, KEY_A, NOW.minus(Duration.ofDays(400)), null));
        }
        LibraryEntry last = entry("ref-last", KEY_A, NOW.minus(Duration.ofDays(400)), null);
        when(store.expired(eq(NOW), anyInt(), anyInt())).thenReturn(first).thenReturn(List.of(last));
        unchanged(first.toArray(LibraryEntry[]::new));
        unchanged(last);

        assertEquals(DocumentLibraryReaper.BATCH + 1, reaper.reap().expired());
        verify(store, times(2)).expired(NOW, 0, DocumentLibraryReaper.BATCH);
    }

    @Test
    @DisplayName("idempotent: a document already gone is skipped, never an error")
    void alreadyGoneIsSkipped() {
        LibraryEntry a = entry("ref-a", KEY_A, NOW.minus(Duration.ofDays(400)), null);
        when(store.expired(eq(NOW), anyInt(), anyInt())).thenReturn(List.of(a));
        when(store.getLibraryEntry(KEY_A, "ref-a")).thenReturn(Optional.empty());

        DocumentLibraryReaper.Result result = reaper.reap();
        assertEquals(1, result.skipped());
        assertEquals(0, result.failed());
        verify(store, never()).deleteLibraryDocument(anyString(), anyString());
    }

    @Test
    @DisplayName("a full batch of failing documents does not hide later due ones, and the purge still runs")
    void failingDeleteDoesNotSpinOrStarveThePurge() {
        List<LibraryEntry> full = new ArrayList<>();
        for (int i = 0; i < DocumentLibraryReaper.BATCH; i++) {
            full.add(entry("ref-" + i, KEY_A, NOW.minus(Duration.ofDays(400)), null));
        }
        LibraryEntry later = entry("ref-later", KEY_A, NOW.minus(Duration.ofDays(399)), null);
        when(store.expired(NOW, 0, DocumentLibraryReaper.BATCH)).thenReturn(full);
        when(store.expired(NOW, DocumentLibraryReaper.BATCH, DocumentLibraryReaper.BATCH)).thenReturn(List.of(later));
        for (LibraryEntry e : full) {
            when(store.getLibraryEntry(e.ownerKey(), e.storageRef())).thenReturn(Optional.of(e));
            when(store.deleteLibraryDocument(e.ownerKey(), e.storageRef())).thenThrow(new IllegalStateException("backend down"));
        }
        unchanged(later);
        LibraryEntry removed = entry("ref-removed", KEY_B, NOW.minus(Duration.ofDays(60)), NOW.minus(Duration.ofDays(45)));
        when(store.removedBefore(any(), anyInt(), anyInt())).thenReturn(List.of(removed));
        unchanged(removed);

        DocumentLibraryReaper.Result result = reaper.reap();

        assertEquals(DocumentLibraryReaper.BATCH, result.failed());
        assertEquals(1, result.expired(), "the document behind the failures");
        assertEquals(1, result.purged(), "the purge is not starved");
    }

    @Test
    @DisplayName("a store that throws on listing fails its step only")
    void listingFailureFailsItsStepOnly() {
        when(store.expired(any(), anyInt(), anyInt())).thenThrow(new IllegalStateException("db down"));
        LibraryEntry removed = entry("ref-removed", KEY_B, NOW.minus(Duration.ofDays(60)), NOW.minus(Duration.ofDays(45)));
        when(store.removedBefore(any(), anyInt(), anyInt())).thenReturn(List.of(removed));
        unchanged(removed);

        DocumentLibraryReaper.Result result = reaper.reap();
        assertEquals(1, result.failed());
        assertEquals(1, result.purged());
    }

    @Test
    @DisplayName("the pass is bounded: at most MAX_BATCHES batches per step")
    void boundedPass() {
        Instant accessed = NOW.minus(Duration.ofDays(400));
        int[] calls = {0};
        // A store that always has another full batch due.
        when(store.expired(eq(NOW), anyInt(), anyInt())).thenAnswer(inv -> {
            int call = calls[0]++;
            List<LibraryEntry> page = new ArrayList<>();
            for (int i = 0; i < DocumentLibraryReaper.BATCH; i++) {
                page.add(entry("ref-" + call + "-" + i, KEY_A, accessed, null));
            }
            return page;
        });
        when(store.getLibraryEntry(eq(KEY_A), anyString()))
                .thenAnswer(inv -> Optional.of(entry(inv.getArgument(1), KEY_A, accessed, null)));
        when(store.deleteLibraryDocument(eq(KEY_A), anyString())).thenReturn(true);

        DocumentLibraryReaper.Result result = reaper.reap();
        assertEquals(DocumentLibraryReaper.BATCH * DocumentLibraryReaper.MAX_BATCHES, result.expired());
        assertFalse(result.isEmpty());
    }

    @Test
    @DisplayName("no attachment store: nothing to do")
    void noStore() {
        assertTrue(new DocumentLibraryReaper(null, null, null, null).reap().isEmpty());
    }
}
