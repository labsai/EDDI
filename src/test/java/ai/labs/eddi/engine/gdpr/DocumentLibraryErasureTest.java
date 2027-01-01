/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.ViewSummary;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.gdpr.LibraryDocumentsGdprParticipant;
import ai.labs.eddi.engine.documents.library.gdpr.LibraryPendingDeletesGdprParticipant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The personal library's two erasure participants (WP-5a.4) against a mocked
 * store: they work by the owner key derived from the user id alone, report
 * separate counts, and export metadata only. The real stores, the root
 * announcements and the memory cards are covered on MongoDB and PostgreSQL by
 * {@code LibraryStoreContract} and {@code StreamingAttachmentStoreContract}.
 */
@DisplayName("personal library erasure participants")
class DocumentLibraryErasureTest {

    private static final String USER = "user-6aba70011a25f8be7920e1c1";
    private static final String OWNER_KEY = LibraryIdentity.ownerKeyOf(USER);

    private IAttachmentStore store;
    private LibraryDocumentsGdprParticipant documents;
    private LibraryPendingDeletesGdprParticipant pending;

    @BeforeEach
    void setUp() {
        store = mock(IAttachmentStore.class);
        documents = new LibraryDocumentsGdprParticipant(store);
        pending = new LibraryPendingDeletesGdprParticipant(store);
    }

    private static LibraryEntry entry(String ref, String slug, String agentScope, Instant removedAt) {
        return new LibraryEntry(ref, "Title " + slug, slug, OwnerScope.USER, OWNER_KEY, agentScope, USER, slug + ".pdf", "application/pdf",
                1234, 7, Instant.parse("2026-11-01T00:00:00Z"), Instant.parse("2026-12-01T00:00:00Z"), removedAt, null);
    }

    @Test
    @DisplayName("names and order: separate counts, the pending report after the delete")
    void namesAndOrder() {
        assertEquals("libraryDocuments", documents.name());
        assertEquals("libraryDocuments", documents.erasureStepName());
        assertEquals("libraryPendingBlobDeletes", pending.name());
        assertTrue(pending.order() > documents.order());
        assertTrue(pending.order() < IGdprParticipant.LAST);
    }

    @Test
    @DisplayName("erase deletes by the personal owner key, never by a conversation")
    void eraseDeletesByOwnerKey() {
        when(store.deleteByOwner(OWNER_KEY)).thenReturn(3L);

        assertEquals(0, documents.stopInFlightWork(USER), "the library runs no work of its own");
        assertEquals(3L, documents.erase(USER));
        verify(store).deleteByOwner(OWNER_KEY);
        verify(store, never()).deleteByConversation(anyString());
    }

    @Test
    @DisplayName("a blank or unusable user id touches nothing")
    void blankUser() throws Exception {
        assertEquals(0L, documents.erase(" "));
        assertNull(documents.export(null));
        assertEquals(0L, pending.erase(""));
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("no attachment store: nothing to erase or report")
    void noStore() {
        assertEquals(0L, new LibraryDocumentsGdprParticipant((IAttachmentStore) null).erase(USER));
        assertEquals(0L, new LibraryPendingDeletesGdprParticipant((IAttachmentStore) null).erase(USER));
        assertNull(new LibraryDocumentsGdprParticipant((IAttachmentStore) null).export(USER));
    }

    @Test
    @DisplayName("pending blob deletes fail the step, as the conversation cascade does, with a notice and no identifier")
    void pendingFailsTheStep() {
        when(store.pendingTombstones(OWNER_KEY)).thenReturn(2L);

        IllegalStateException failed = assertThrows(IllegalStateException.class, () -> pending.erase(USER));
        assertTrue(failed.getMessage().contains("2 blob(s)"), failed.getMessage());
        assertFalse(failed.getMessage().contains(OWNER_KEY) || failed.getMessage().contains(USER), "no identifier in the failure");
        List<String> notices = pending.notices(USER, IGdprParticipant.Operation.ERASURE);
        assertEquals(1, notices.size());
        assertTrue(notices.get(0).contains("retries"), notices.get(0));
        assertFalse(notices.get(0).contains(OWNER_KEY), "no identifier in a notice");
        assertTrue(pending.notices(USER, IGdprParticipant.Operation.EXPORT).isEmpty());
        assertNull(pending.export(USER));
        verify(store, never()).pendingTombstones(isNull());
        verify(store, never()).deleteByOwner(anyString());
    }

    @Test
    @DisplayName("nothing pending: count 0 and no notice")
    void nothingPending() {
        when(store.pendingTombstones(OWNER_KEY)).thenReturn(0L);
        assertEquals(0L, pending.erase(USER));
        assertTrue(pending.notices(USER, IGdprParticipant.Operation.ERASURE).isEmpty());
    }

    @Test
    @DisplayName("export: soft-removed documents included, views summarised, no references or owner keys")
    void export() {
        LibraryEntry kept = entry("ref-6aba70011a25f8be7920e1d1", "kept", "agent-6aba70011a25f8be", null);
        LibraryEntry removed = entry("ref-6aba70011a25f8be7920e1d2", "removed", null, Instant.parse("2026-12-10T00:00:00Z"));
        when(store.pageOfLibrary(eq(OWNER_KEY), isNull(), anyInt())).thenReturn(List.of(kept, removed));
        when(store.pageOfLibrary(eq(OWNER_KEY), eq(removed.storageRef()), anyInt())).thenReturn(List.of());
        when(store.libraryViews(OWNER_KEY, kept.storageRef())).thenReturn(List.of(new ViewSummary("TEXT_PART", 4, 900)));
        when(store.libraryViews(OWNER_KEY, removed.storageRef())).thenReturn(List.of());

        @SuppressWarnings("unchecked")
        Map<String, Object> section = (Map<String, Object>) documents.export(USER);

        assertEquals(false, section.get(UserDataExport.SECTION_TRUNCATED));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) section.get("documents");
        assertEquals(2, rows.size());
        assertEquals("mine/kept", rows.get(0).get("name"));
        assertEquals("self", rows.get(0).get("scope"));
        assertEquals(List.of(Map.of("kind", "TEXT_PART", "count", 4L, "totalBytes", 900L)), rows.get(0).get("derivedViews"));
        assertEquals("global", rows.get(1).get("scope"));
        assertEquals("2026-12-10T00:00:00Z", rows.get(1).get("removedAt"));
        String rendered = section.toString();
        for (String secret : List.of(kept.storageRef(), removed.storageRef(), OWNER_KEY, "agent-6aba70011a25f8be")) {
            assertFalse(rendered.contains(secret), secret);
        }
    }

    @Test
    @DisplayName("export is capped and says so")
    void exportIsCapped() {
        when(store.pageOfLibrary(eq(OWNER_KEY), any(), anyInt())).thenAnswer(inv -> {
            String after = inv.getArgument(1);
            int offset = after == null ? 0 : Integer.parseInt(after.substring("ref-".length())) + 1;
            List<LibraryEntry> page = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                page.add(entry("ref-" + (offset + i), "doc-" + (offset + i), null, null));
            }
            return page;
        });
        when(store.libraryViews(eq(OWNER_KEY), anyString())).thenReturn(List.of());

        @SuppressWarnings("unchecked")
        Map<String, Object> section = (Map<String, Object>) documents.export(USER);

        assertEquals(true, section.get(UserDataExport.SECTION_TRUNCATED));
        assertEquals(1_000, ((List<?>) section.get("documents")).size());
    }

    @Test
    @DisplayName("an empty library exports nothing")
    void emptyLibraryExportsNothing() {
        when(store.pageOfLibrary(eq(OWNER_KEY), any(), anyInt())).thenReturn(List.of());
        assertNull(documents.export(USER));
    }
}
