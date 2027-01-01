/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WP-5a.3 memory cards through a real user-memory store — run by the MongoDB
 * and PostgreSQL store tests against their containers, so the card survives the
 * persistence boundary on both databases, not just an in-memory fake.
 */
public final class DocumentCardStoreChecks {

    private static final String USER = "card-user";
    private static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";
    private static final String OTHER_AGENT = "6560a1b2c3d4e5f6a7b8ca02";
    private static final String REPORT = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String MINUTES = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final ObjectMapper JSON = new ObjectMapper();

    private DocumentCardStoreChecks() {
    }

    private static String ownerKey() {
        return LibraryIdentity.of(USER, Provenance.VERIFIED, false).orElseThrow().ownerKey();
    }

    private static LibraryEntry document(String ref, String slug, String agentScope) {
        return new LibraryEntry(ref, slug + ".pdf", slug, OwnerScope.USER, ownerKey(), agentScope, USER, slug + ".pdf", "application/pdf", 100,
                7, Instant.parse("2026-12-01T10:00:00Z"), Instant.parse("2026-12-01T10:00:00Z"), null, null);
    }

    private static void tick() throws InterruptedException {
        Thread.sleep(15); // updatedAt orders the recall; keep writes apart on a millisecond clock
    }

    /**
     * Cards are not recalled as memories: 50 facts and newer cards, a window of 50
     * — all 50 facts come back, in every recall order and for a verifying reader.
     */
    public static void cardsTakeNoPlaceInTheRecallWindow(IUserMemoryStore store) throws Exception {
        Instant old = Instant.parse("2026-01-01T00:00:00Z");
        for (int i = 0; i < 50; i++) {
            store.upsert(new UserMemoryEntry(null, USER, "fact_" + i, "v" + i, "fact", Visibility.self, AGENT, List.of(), null, false, 0, old, old));
        }
        var writer = new DocumentCardWriter(store);
        assertTrue(writer.write(USER, document(REPORT, "report", AGENT)));
        assertTrue(writer.write(USER, document(MINUTES, "minutes", null)));

        for (String order : List.of("most_recent", IUserMemoryStore.RECALL_ORDER_MOST_ACCESSED)) {
            List<UserMemoryEntry> recalled = store.getVisibleEntries(USER, AGENT, List.of(), order, 50);
            assertEquals(50, recalled.size(), order);
            assertTrue(recalled.stream().noneMatch(e -> e.key().startsWith("doc:")), order);
            assertTrue(recalled.stream().noneMatch(e -> "document".equals(e.category())), order);
        }
        List<UserMemoryEntry> verifying = store.getVisibleEntriesForVerifyingReader(USER, AGENT, List.of(), "most_recent", 50);
        assertEquals(50, verifying.size());
        assertTrue(verifying.stream().noneMatch(e -> e.key().startsWith("doc:")));
        assertEquals(2, store.getEntriesByCategory(USER, "document").size(), "the cards are stored");
    }

    /** Every user's cards, each once, and no other memory. */
    public static void cardsArePagedById(IUserMemoryStore store) throws Exception {
        Instant now = Instant.now();
        store.upsert(new UserMemoryEntry(null, USER, "fact", "v", "fact", Visibility.self, AGENT, List.of(), null, false, 0, now, now));
        var writer = new DocumentCardWriter(store);
        for (String user : List.of(USER, "card-user-2", "card-user-3")) {
            assertTrue(writer.write(user, document(REPORT, "report", null)));
        }
        assertTrue(writer.write(USER, document(MINUTES, "minutes", null)));

        List<UserMemoryEntry> seen = new ArrayList<>();
        List<UserMemoryEntry> page = store.pageOfDocumentCards(null, 3);
        assertEquals(3, page.size());
        while (!page.isEmpty()) {
            seen.addAll(page);
            page = store.pageOfDocumentCards(page.getLast().id(), 3);
        }
        assertEquals(4, seen.size());
        assertEquals(4, seen.stream().map(UserMemoryEntry::id).distinct().count());
        assertTrue(seen.stream().allMatch(e -> "document".equals(e.category())));
        assertTrue(store.deleteEntryIfUnchanged(seen.getFirst().id(), seen.getFirst().updatedAt()), "with the time as it was read");
    }

    /**
     * Write, read back, rewrite (recall order), visibility per agent, remove: all
     * through the store.
     */
    public static void cardRoundTrip(IUserMemoryStore store) throws Exception {
        var writer = new DocumentCardWriter(store);
        assertTrue(writer.write(USER, document(REPORT, "report", AGENT)));
        tick();
        assertTrue(writer.write(USER, document(MINUTES, "minutes", null)));

        List<UserMemoryEntry> stored = store.getEntriesByCategory(USER, "document");
        assertEquals(2, stored.size());
        for (UserMemoryEntry card : stored) {
            assertTrue(card.key().matches("doc:[0-9a-f]{16}"), card.key());
            String json = JSON.writeValueAsString(card.value());
            assertFalse(json.contains(REPORT) || json.contains(MINUTES), "no storage reference in a card: " + json);
            assertFalse(json.contains(ownerKey()), "no owner key in a card: " + json);
        }
        UserMemoryEntry self = stored.stream().filter(c -> c.visibility() == Visibility.self).findFirst().orElseThrow();
        assertEquals(AGENT, self.sourceAgentId());

        List<Map<String, Object>> recalled = DocumentCardWriter.recall(store, USER, AGENT, false, 5);
        assertEquals(List.of(Map.of("name", "mine/minutes", "title", "minutes.pdf", "pages", 7L, "savedAt", "2026-12-01T10:00:00Z"),
                Map.of("name", "mine/report", "title", "report.pdf", "pages", 7L, "savedAt", "2026-12-01T10:00:00Z")), recalled);

        tick();
        assertTrue(writer.write(USER, document(REPORT, "report", AGENT))); // opened again
        assertEquals(List.of("mine/report", "mine/minutes"),
                DocumentCardWriter.recall(store, USER, AGENT, false, 5).stream().map(c -> c.get("name")).toList());
        assertEquals(2, store.getEntriesByCategory(USER, "document").size(), "a rewrite is the same card");

        assertEquals(List.of("mine/minutes"),
                DocumentCardWriter.recall(store, USER, OTHER_AGENT, false, 5).stream().map(c -> c.get("name")).toList(),
                "another agent sees the global card only");

        assertEquals(1, writer.remove(USER, ownerKey(), REPORT));
        assertEquals(List.of("mine/minutes"),
                DocumentCardWriter.recall(store, USER, AGENT, false, 5).stream().map(c -> c.get("name")).toList());
        assertEquals(0, writer.remove(USER, ownerKey(), REPORT), "already gone: no error");
    }

    /**
     * A card written from a mail-started conversation keeps its taint through the
     * store: an untainted rewrite (an open) does not clear it, an untainted
     * conversation recalls no tainted card, a tainted one does.
     */
    public static void taintedCardRoundTrip(IUserMemoryStore store) throws Exception {
        var writer = new DocumentCardWriter(store);
        IAttachmentStore library = mock(IAttachmentStore.class);
        when(library.pageOfLibrary(eq(ownerKey()), isNull(), anyInt())).thenReturn(List.of(document(REPORT, "report", null)));
        assertTrue(writer.write(USER, document(REPORT, "report", null), "email"));
        tick();
        assertTrue(writer.write(USER, document(MINUTES, "minutes", null)));
        assertEquals("email", taintOf(store, "mine/report"));
        assertEquals(null, taintOf(store, "mine/minutes"));

        tick();
        assertTrue(writer.write(USER, document(REPORT, "report", null))); // opened in an untainted conversation
        assertEquals("email", taintOf(store, "mine/report"), "an untainted rewrite keeps the taint");
        // A stale rewrite: one that read the card before the tainted write committed
        // carries no origin, and the store itself still keeps the stored taint.
        store.upsert(DocumentCardWriter.card(USER, document(REPORT, "report", null)));
        assertEquals("email", taintOf(store, "mine/report"), "a card write with no origin never clears a stored taint");
        assertEquals(2, store.getEntriesByCategory(USER, "document").size());

        assertEquals(List.of("mine/minutes"),
                DocumentCardWriter.recall(store, null, USER, AGENT, false, false, 5).stream().map(c -> c.get("name")).toList());
        assertEquals(List.of("mine/report", "mine/minutes"),
                DocumentCardWriter.recall(store, library, USER, AGENT, false, true, 5).stream().map(c -> c.get("name")).toList());

        LibraryEntry report = document(REPORT, "report", null);
        when(library.pageOfLibrary(eq(ownerKey()), isNull(), anyInt()))
                .thenReturn(List.of(new LibraryEntry(REPORT, report.title(), report.slug(), report.scope(), report.ownerKey(), null, USER,
                        report.filename(), report.mimeType(), 100, 7, report.savedAt(), report.savedAt(), Instant.now(), null)));
        assertEquals(List.of("mine/minutes"),
                DocumentCardWriter.recall(store, library, USER, AGENT, false, true, 1).stream().map(c -> c.get("name")).toList(),
                "the card of a removed document is hidden and takes no slot");
    }

    private static String taintOf(IUserMemoryStore store, String name) throws Exception {
        return store.getEntriesByCategory(USER, "document").stream().filter(c -> c.value() instanceof Map<?, ?> m && name.equals(m.get("name")))
                .findFirst().orElseThrow().origin();
    }

    /**
     * The bulk deletes a caller asks for — "delete all my memories" and the flat
     * properties delete — leave the cards alone: a card goes with its library
     * document. The memory retention sweep does not (an operator's retention
     * applies to cards too; an open writes the card again).
     */
    public static void bulkDeletesKeepCards(IUserMemoryStore store) throws Exception {
        Instant old = Instant.parse("2026-01-01T00:00:00Z");
        var writer = new DocumentCardWriter(store);
        assertTrue(writer.write(USER, document(REPORT, "report", AGENT)));
        assertTrue(writer.write(USER, document(MINUTES, "minutes", null)));
        store.upsert(new UserMemoryEntry(null, USER, "colour", "blue", "fact", Visibility.global, null, List.of(), null, false, 0, old, old));
        store.upsert(new UserMemoryEntry(null, USER, "diet", "veg", "fact", Visibility.self, AGENT, List.of(), null, false, 0, old, old));

        store.deleteProperties(USER);
        assertEquals(2, store.getEntriesByCategory(USER, "document").size(), "the flat properties delete keeps the cards");
        assertEquals(3, store.countEntries(USER), "it deleted the global fact");
        assertTrue(store.getByKey(USER, "colour").isEmpty(), "the global fact is the one deleted");
        assertTrue(store.getByKey(USER, "diet").isPresent(), "the self-scoped fact remains");

        assertEquals(1, store.deleteAllExceptReserved(USER), "only the fact");
        assertEquals(2, store.getEntriesByCategory(USER, "document").size(), "delete-all-memories keeps the cards");
    }

    /**
     * Erasure needs no participant of its own for cards: they are the user's
     * memories, and the user-memory erasure deletes them.
     */
    public static void userMemoryErasureDeletesCards(IUserMemoryStore store) throws Exception {
        var writer = new DocumentCardWriter(store);
        writer.write(USER, document(REPORT, "report", AGENT));
        writer.write(USER, document(MINUTES, "minutes", null));
        assertEquals(2, store.getEntriesByCategory(USER, "document").size());

        store.deleteAllForUser(USER);

        assertEquals(List.of(), store.getEntriesByCategory(USER, "document"));
        assertEquals(0, store.countEntries(USER));
    }
}
