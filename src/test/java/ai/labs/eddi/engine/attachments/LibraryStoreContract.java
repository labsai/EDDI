/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentAccessDeniedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.index.DocumentIndexChunks;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.InMemoryDocumentJobStore;
import ai.labs.eddi.engine.documents.summary.SummaryRequest;
import ai.labs.eddi.engine.documents.library.DocumentCardLifecycleListener;
import ai.labs.eddi.engine.documents.library.DocumentCardWriter;
import ai.labs.eddi.engine.documents.library.DocumentLibraryReaper;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.TeamLibraryReaper;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.documents.library.gdpr.TeamContributionsGdprParticipant;
import ai.labs.eddi.engine.documents.library.gdpr.TeamDocumentCleanup;
import ai.labs.eddi.engine.documents.library.team.InMemoryTeamLibrarySettingsStore;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryLimits;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettingsService;
import ai.labs.eddi.engine.documents.library.team.TeamLifecycleSettings.ContributorErasure;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.documents.library.team.TeamSpaceLookup;
import ai.labs.eddi.engine.documents.library.gdpr.LibraryDocumentsGdprParticipant;
import ai.labs.eddi.engine.documents.library.gdpr.LibraryPendingDeletesGdprParticipant;
import ai.labs.eddi.engine.gdpr.UserDataExport;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.TestErasureGuards;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The personal library as both attachment stores (GridFS, PostgreSQL) must keep
 * it — run by an IT per database against a real one: promotion moves a file and
 * its lineage to the library, the conversation-keyed methods leave a library
 * document alone, the library's buckets, soft removal, grant eviction, erasure
 * by owner key and the reaper's queries.
 */
public interface LibraryStoreContract {

    /** The store under test, with every quota off and a 1 MB size limit. */
    IAttachmentStore store();

    /** Sets the upload quota limits ({@code <= 0} disables one). */
    void setQuotas(long perConversation, long bytesPerConversation, long perUser, long bytesPerUser);

    /** Sets the library limits. */
    void setLibraryLimits(LibraryStoreSupport.Limits limits);

    /**
     * Sets the operator's team-library limits
     * ({@code eddi.documents.team-library.max-per-team},
     * {@code .max-total-bytes-per-team}; {@code <= 0} disables one).
     */
    void setTeamLibraryLimits(long maxPerTeam, long maxTotalBytesPerTeam);

    /** Sets the team settings the store consults; {@code null} for none. */
    void setTeamLibraryPolicy(TeamLibraryPolicy policy);

    /** Every {@link AttachmentRootDeleted} announced since the test started. */
    List<AttachmentRootDeleted> rootDeletions();

    /** Every {@link AttachmentOwnerChanged} announced since the test started. */
    List<AttachmentOwnerChanged> ownerChanges();

    /** Rows (files) whose lineage root is {@code rootRef}, read under the store. */
    long lineageRows(String rootRef);

    /** New-shape grant rows on the blob. */
    long grantRowsOn(String storageRef);

    /** New-shape grant rows held by the conversation, on any blob. */
    long grantRowsHeldBy(String conversationId);

    /** The legacy-shape grantee list of the blob, as stored. */
    List<String> legacyGrantees(String storageRef);

    /**
     * Writes a legacy-shape grant only — what a node of the previous release does.
     */
    void seedLegacyGrant(String storageRef, String conversationId);

    /** Sets a library root's last access, as the reaper would find it. */
    void setLastAccessed(String storageRef, Instant when);

    /**
     * The uploader stored on {@code storageRef} itself, a view's included:
     * {@code ownerOf} answers with the root's.
     */
    String storedUploader(String storageRef);

    /** Writes a live quota reservation row directly. */
    void seedReservation(String ownerKey, String conversationId);

    /** Live and expired reservation rows of an owner key. */
    long reservationsOf(String ownerKey);

    /**
     * Takes the store's quota lock of a conversation's bucket, as another writer
     * would, until the returned handle is closed (idempotently).
     */
    AutoCloseable holdConversationQuotaLock(String conversationId) throws Exception;

    /** Realistic ids: 24-hex conversation ids, space-tenant-shaped owner keys. */
    String ORIGIN = "6aba70011a25f8be7920e101";
    String LIB_GRANTEE = "6aba70011a25f8be7920e102";
    String LIB_STRANGER = "6aba70011a25f8be7920e103";
    String LIB_OTHER = "6aba70011a25f8be7920e104";
    String LIB_READER_1 = "6aba70011a25f8be7920e105";
    String LIB_READER_2 = "6aba70011a25f8be7920e106";
    String LIB_READER_3 = "6aba70011a25f8be7920e107";
    String LIB_USER = "user-6aba70011a25f8be";
    String LIB_KEY = "space-tenant-6aba70011a25f8be7920e1a1";
    String LIB_OTHER_KEY = "space-tenant-6aba70011a25f8be7920e1a2";
    String LIB_TEAM_KEY = "t.engineering.6aba70011a25f8be";
    String LIB_OTHER_TEAM_KEY = "t.sales.6aba70011a25f8bf";
    OwnerRef LIB_MINE = new OwnerRef(OwnerScope.USER, LIB_KEY, LIB_USER);

    private static byte[] text(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] png(String body) {
        byte[] signature = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
        byte[] tail = text(body);
        byte[] bytes = new byte[signature.length + tail.length];
        System.arraycopy(signature, 0, bytes, 0, signature.length);
        System.arraycopy(tail, 0, bytes, signature.length, tail.length);
        return bytes;
    }

    private Attachment upload(String conversationId, String body) throws AttachmentStoreException {
        return store().store(text(body), "text/plain", "report.txt", conversationId, "default", LIB_USER);
    }

    private Attachment textView(String rootRef, String unitId, String body, String requester) throws AttachmentStoreException {
        return store().storeDerived(text(body), "text/plain", "part.txt", Derivation.of(rootRef, Derivation.Kind.TEXT_PART, unitId), requester);
    }

    private Attachment imageView(String rootRef, String unitId, byte[] png, String requester) throws AttachmentStoreException {
        return store().storeDerived(png, "image/png", "image.png", Derivation.of(rootRef, Derivation.Kind.IMAGE, unitId), requester);
    }

    private static LibraryMeta meta(String slug) {
        return new LibraryMeta("Annual report", slug, null, null);
    }

    private LibraryEntry promote(String ref, String slug) throws AttachmentStoreException {
        return store().promote(ref, ORIGIN, LIB_MINE, meta(slug));
    }

    // ------------------------------------------------------------- promotion

    @Test
    default void promotionMovesTheRootAndItsLineageToTheLibraryAndAnnouncesItOnce() throws Exception {
        String root = upload(ORIGIN, "the annual report").storageRef();
        String text = textView(root, "u1", "chapter one", ORIGIN).storageRef();
        String image = imageView(root, "i1", png("a chart"), ORIGIN).storageRef();

        LibraryEntry entry = store().promote(root, ORIGIN, LIB_MINE, new LibraryMeta("Annual report 2026", "annual-report", "agent-1", 30));

        assertEquals(root, entry.storageRef());
        assertEquals("Annual report 2026", entry.title());
        assertEquals("annual-report", entry.slug());
        assertEquals(OwnerScope.USER, entry.scope());
        assertEquals(LIB_KEY, entry.ownerKey());
        assertEquals("agent-1", entry.agentScope());
        assertEquals(LIB_USER, entry.contributedBy());
        assertEquals("report.txt", entry.filename());
        assertEquals("text/plain", entry.mimeType());
        assertEquals(text("the annual report").length, entry.sizeBytes());
        assertEquals(30, entry.retentionDays());
        assertNotNull(entry.savedAt());
        assertEquals(entry.savedAt(), entry.lastAccessedAt(), "saving counts as an access");
        assertFalse(entry.removed());

        for (String ref : List.of(root, text, image)) {
            assertEquals(LIB_MINE, store().ownerOf(ref, ORIGIN), "the whole lineage moved: " + ref);
        }
        assertEquals(List.of(new AttachmentOwnerChanged(root, ORIGIN, LIB_KEY, OwnerScope.USER)), ownerChanges());
        assertTrue(rootDeletions().isEmpty(), "nothing was deleted: the file moved, nothing was copied");
        assertEquals(2, lineageRows(root));
    }

    @Test
    default void thePromotingConversationKeepsAGrantButNeitherListsNorDeletesTheDocument() throws Exception {
        String root = upload(ORIGIN, "kept").storageRef();
        String view = textView(root, "u1", "view", ORIGIN).storageRef();

        promote(root, "kept");

        assertArrayEquals(text("kept"), store().load(root, ORIGIN), "it reads it through its grant");
        assertEquals(1, grantRowsOn(root));
        assertEquals(1, grantRowsHeldBy(ORIGIN), "the grant row is the promoting conversation's");
        assertTrue(legacyGrantees(root).contains(ORIGIN), "in both shapes, like any grant");
        assertTrue(store().listByConversation(ORIGIN).isEmpty(), "no longer its own");
        assertEquals(List.of(root), store().listAccessible(ORIGIN).stream().map(Attachment::storageRef).toList());
        var denied = assertThrows(AttachmentAccessDeniedException.class, () -> store().delete(root, ORIGIN));
        assertTrue(denied.getMessage().contains("library"), denied.getMessage());
        assertThrows(AttachmentAccessDeniedException.class, () -> store().delete(view, ORIGIN), "nor a view of it");
        assertArrayEquals(text("kept"), store().load(root, ORIGIN), "still there");
        assertEquals(1, lineageRows(root));
    }

    @Test
    default void deletingTheOriginConversationKeepsTheLibraryDocumentAndRemovesOnlyItsGrant() throws Exception {
        String promoted = upload(ORIGIN, "for the library").storageRef();
        String view = textView(promoted, "u1", "its view", ORIGIN).storageRef();
        String ordinary = upload(ORIGIN, "an ordinary upload").storageRef();
        promote(promoted, "kept");

        assertEquals(1, store().deleteByConversation(ORIGIN), "only the conversation's own file");

        assertEquals(List.of(ordinary), rootDeletions().stream().map(AttachmentRootDeleted::rootRef).toList());
        assertThrows(AttachmentNotFoundException.class, () -> store().load(ordinary, LIB_OTHER), "a conversation's own file still dies with it");
        assertEquals(0, grantRowsOn(promoted), "its grant went with it");
        assertFalse(legacyGrantees(promoted).contains(ORIGIN), "in both shapes");
        assertEquals(1, lineageRows(promoted), "the library document and its view stay");
        assertEquals(List.of(promoted), store().listByOwner(LIB_KEY, null, false, 0, 10).stream().map(LibraryEntry::storageRef).toList());
        assertThrows(AttachmentAccessDeniedException.class, () -> store().load(promoted, ORIGIN),
                "the origin conversation's id is origin information only, not ownership");
        assertThrows(AttachmentNotFoundException.class, () -> store().ownerOf(promoted, ORIGIN), "as for a file that is gone");
        assertEquals(LIB_MINE.ownerUserId(), store().getLibraryEntry(LIB_KEY, promoted).orElseThrow().contributedBy(),
                "while its owner's library still names it, and them");
        store().grantAccess(promoted, LIB_GRANTEE);
        assertArrayEquals(text("its view"), store().load(view, LIB_GRANTEE), "and the document reads as before");
    }

    @Test
    default void onlyTheOwningConversationPromotesAndOnlyAnUploadOnce() throws Exception {
        String root = upload(ORIGIN, "mine").storageRef();
        store().grantAccess(root, LIB_GRANTEE);
        String view = textView(root, "u1", "a view", ORIGIN).storageRef();

        assertThrows(AttachmentAccessDeniedException.class, () -> store().promote(root, LIB_GRANTEE, LIB_MINE, meta("x")), "a grantee");
        assertThrows(AttachmentAccessDeniedException.class, () -> store().promote(root, LIB_STRANGER, LIB_MINE, meta("x")), "a stranger");
        assertThrows(AttachmentStoreException.class, () -> store().promote(view, ORIGIN, LIB_MINE, meta("x")), "a view");
        assertThrows(AttachmentNotFoundException.class, () -> store().promote("6aba70011a25f8be7920eeee", ORIGIN, LIB_MINE, meta("x")));
        assertThrows(IllegalArgumentException.class,
                () -> store().promote(root, ORIGIN, new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, null), meta("x")),
                "a file enters a team library only with the user who adds it (WP-5b.2)");
        assertThrows(IllegalArgumentException.class,
                () -> store().promote(root, ORIGIN, new OwnerRef(OwnerScope.CONVERSATION, LIB_OTHER, LIB_USER), meta("x")));
        assertTrue(ownerChanges().isEmpty());
        assertEquals(OwnerScope.CONVERSATION, store().ownerOf(root, ORIGIN).scope(), "every refusal left it where it was");

        promote(root, "mine");
        assertThrows(AttachmentAccessDeniedException.class, () -> promote(root, "again"), "already in a library");
        assertEquals(1, ownerChanges().size());
    }

    /** What lets a repeated handoff name a file that an earlier one added. */
    @Test
    default void aRefusedSecondTeamAddLeavesTheDocumentToItsContributor() throws Exception {
        String root = upload(ORIGIN, "for the team").storageRef();
        OwnerRef team = new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, LIB_USER);
        store().promote(root, ORIGIN, team, meta("handbook"));

        assertThrows(AttachmentAccessDeniedException.class, () -> store().promote(root, ORIGIN, team, meta("handbook")));

        LibraryEntry entry = store().getLibraryEntry(LIB_TEAM_KEY, root).orElseThrow();
        assertEquals(LIB_USER, entry.contributedBy());
        assertEquals(OwnerScope.TEAM, entry.scope());
        assertTrue(store().softRemove(LIB_TEAM_KEY, root, Instant.EPOCH));
        assertTrue(store().getLibraryEntry(LIB_TEAM_KEY, root).orElseThrow().removed(), "a removed one is told apart");
    }

    // --------------------------------------------------------------- buckets

    @Test
    default void promotionMovesTheBytesFromTheUploadBucketsToTheLibrarysExactly() throws Exception {
        String root = upload(ORIGIN, "1234567890").storageRef(); // 10 bytes
        byte[] image = png("img"); // 11 bytes
        imageView(root, "i1", image, ORIGIN);
        textView(root, "u1", "x".repeat(400), ORIGIN); // never counts
        // The conversation and the user hold 21 bytes; the library takes exactly them.
        setQuotas(2, 21 + 5, 2, 21 + 5);
        setLibraryLimits(new LibraryStoreSupport.Limits(1, 20, 365, 1000));
        var tooSmall = assertThrows(AttachmentQuotaExceededException.class, () -> promote(root, "exact"));
        assertTrue(tooSmall.getMessage().contains("0 + 21 bytes"), "the root and its media view, not its text view: " + tooSmall.getMessage());
        setLibraryLimits(new LibraryStoreSupport.Limits(1, 21, 365, 1000));

        promote(root, "exact");

        // Back to zero in both upload buckets: 2 files and 26 bytes fit again.
        assertNotNull(upload(ORIGIN, "x".repeat(25)), "the conversation's and the user's bytes are free again");
        assertNotNull(upload(ORIGIN, "y"), "and so is their file count: 2 files and 26 bytes fit exactly");
        var full = assertThrows(AttachmentQuotaExceededException.class, () -> upload(ORIGIN, "z"));
        assertEquals(AttachmentQuotaExceededException.SCOPE_CONVERSATION, full.getScope());
        // The library is full to the byte and to the document.
        // Another user's conversation: the first user's upload quota is full again.
        String next = store().store(text("1"), "text/plain", "next.txt", LIB_OTHER, "default", null).storageRef();
        var library = assertThrows(AttachmentQuotaExceededException.class, () -> store().promote(next, LIB_OTHER, LIB_MINE, meta("next")));
        assertEquals(AttachmentQuotaExceededException.SCOPE_LIBRARY, library.getScope());
        assertTrue(library.getMessage().contains("1 of 1 documents"), library.getMessage());
    }

    @Test
    default void aFullLibraryRefusesWithTheNumbersAndMovesNothing() throws Exception {
        setLibraryLimits(new LibraryStoreSupport.Limits(0, 15, 365, 1000));
        promote(upload(ORIGIN, "1234567890").storageRef(), "first"); // 10 of 15 bytes
        String second = upload(ORIGIN, "123456").storageRef(); // 6 more: one too many

        var refused = assertThrows(AttachmentQuotaExceededException.class, () -> promote(second, "second"));

        assertEquals(AttachmentQuotaExceededException.SCOPE_LIBRARY, refused.getScope());
        assertTrue(refused.getMessage().contains("10 + 6 bytes") && refused.getMessage().contains("15"), refused.getMessage());
        assertEquals(OwnerScope.CONVERSATION, store().ownerOf(second, ORIGIN).scope());
        assertEquals(List.of(second), store().listByConversation(ORIGIN).stream().map(Attachment::storageRef).toList());
        assertEquals(1, ownerChanges().size(), "only the first moved");
        assertEquals(1, store().listByOwner(LIB_KEY, null, true, 0, 10).size());
    }

    @Test
    default void aViewOfALibraryDocumentBelongsToTheLibraryAndItsMediaUseTheLibrarysBytes() throws Exception {
        String root = upload(ORIGIN, "1234567890").storageRef(); // 10 bytes
        promote(root, "doc");
        byte[] image = png("img"); // 11 bytes
        setLibraryLimits(new LibraryStoreSupport.Limits(50, 10 + image.length, 365, 1000));
        setQuotas(0, 1, 0, 1); // the upload buckets have no room at all

        Attachment view = imageView(root, "i1", image, ORIGIN);

        assertEquals(LIB_MINE, store().ownerOf(view.storageRef(), ORIGIN), "a view stored after the move has the new owner");
        var full = assertThrows(AttachmentQuotaExceededException.class, () -> imageView(root, "i2", png("i2"), ORIGIN));
        assertEquals(AttachmentQuotaExceededException.SCOPE_LIBRARY, full.getScope(), "charged to the library, not the conversation");
        assertNotNull(textView(root, "u1", "x".repeat(500), ORIGIN), "text views count against no quota");
        assertEquals(0, store().deleteByConversation(ORIGIN));
        assertEquals(2, lineageRows(root), "the views stay with the library document");
    }

    @Test
    default void aViewBeingStoredWhileItsRootIsPromotedFollowsTheNewOwner() throws Exception {
        String root = upload(ORIGIN, "1234567890").storageRef(); // 10 bytes
        byte[] image = png("mid"); // 11 bytes
        setQuotas(0, 1_000_000, 0, 0); // so a media view of a conversation's file takes the conversation's lock
        setLibraryLimits(new LibraryStoreSupport.Limits(50, 10 + image.length, 365, 1000));
        ExecutorService writer = Executors.newSingleThreadExecutor();
        AutoCloseable held = holdConversationQuotaLock(ORIGIN);
        try {
            // The writer reads the root as the conversation's and waits for that lock;
            // meanwhile the root moves to the library, which takes no conversation lock.
            Future<Attachment> pending = writer.submit(() -> imageView(root, "i1", image, ORIGIN));
            Thread.sleep(1500);
            promote(root, "moved");
            held.close();

            Attachment view = pending.get(60, TimeUnit.SECONDS);

            assertEquals(LIB_MINE, store().ownerOf(view.storageRef(), ORIGIN));
            var full = assertThrows(AttachmentQuotaExceededException.class, () -> imageView(root, "i2", png("i2"), ORIGIN));
            assertEquals(AttachmentQuotaExceededException.SCOPE_LIBRARY, full.getScope(), "the view was charged to the library: it is full");
            assertEquals(0, store().deleteByConversation(ORIGIN));
            assertEquals(1, lineageRows(root), "stored under the new owner, it stays with the library document");
        } finally {
            held.close();
            writer.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- grants

    @Test
    default void pastTheCapTheOldestGrantOfALibraryDocumentIsEvictedNeverTheNewest() throws Exception {
        setLibraryLimits(new LibraryStoreSupport.Limits(50, 0, 365, 2));
        String root = upload(ORIGIN, "popular").storageRef();
        promote(root, "popular"); // ORIGIN's grant

        store().grantAccess(root, LIB_READER_1);
        assertArrayEquals(text("popular"), store().load(root, ORIGIN), "two grants, within the cap");
        store().grantAccess(root, LIB_READER_2);

        assertThrows(AttachmentAccessDeniedException.class, () -> store().load(root, ORIGIN), "the oldest grant went");
        assertTrue(store().listAccessible(ORIGIN).isEmpty(), "and the conversation it came from no longer lists it as its own");
        assertFalse(legacyGrantees(root).contains(ORIGIN), "in both shapes, or it would still read");
        assertArrayEquals(text("popular"), store().load(root, LIB_READER_1));
        assertArrayEquals(text("popular"), store().load(root, LIB_READER_2), "never the one just written");
        assertEquals(2, grantRowsOn(root));
        store().grantAccess(root, ORIGIN);
        assertArrayEquals(text("popular"), store().load(root, ORIGIN), "an evicted conversation simply opens it again");
    }

    @Test
    default void aLegacyOnlyGrantIsEvictedFirstAndAConversationsFileIsNeverEvicted() throws Exception {
        setLibraryLimits(new LibraryStoreSupport.Limits(50, 0, 365, 2));
        String root = upload(ORIGIN, "doc").storageRef();
        promote(root, "doc");
        store().grantAccess(root, LIB_READER_1);
        seedLegacyGrant(root, LIB_READER_2); // an old node's grant: of unknown age

        store().grantAccess(root, LIB_READER_3);

        assertThrows(AttachmentAccessDeniedException.class, () -> store().load(root, LIB_READER_2));
        assertThrows(AttachmentAccessDeniedException.class, () -> store().load(root, ORIGIN), "then the oldest row");
        assertArrayEquals(text("doc"), store().load(root, LIB_READER_1));
        assertArrayEquals(text("doc"), store().load(root, LIB_READER_3));

        String ordinary = upload(LIB_OTHER, "ordinary").storageRef();
        for (String reader : List.of(LIB_READER_1, LIB_READER_2, LIB_READER_3)) {
            store().grantAccess(ordinary, reader);
        }
        for (String reader : List.of(LIB_READER_1, LIB_READER_2, LIB_READER_3)) {
            assertArrayEquals(text("ordinary"), store().load(ordinary, reader), "the cap is a library document's only");
        }
    }

    // ------------------------------------------------------- listing, removal

    @Test
    default void theLibraryListsByAgentScopeMostRecentlyAccessedFirstAndInPages() throws Exception {
        String forA = upload(ORIGIN, "a").storageRef();
        String forB = upload(ORIGIN, "b").storageRef();
        String global = upload(ORIGIN, "g").storageRef();
        store().promote(forA, ORIGIN, LIB_MINE, new LibraryMeta("For A", "for-a", "agent-a", null));
        store().promote(forB, ORIGIN, LIB_MINE, new LibraryMeta("For B", "for-b", "agent-b", null));
        store().promote(global, ORIGIN, LIB_MINE, new LibraryMeta("Global", "global", null, null));
        Instant now = Instant.now();
        setLastAccessed(forA, now.minus(Duration.ofHours(3)));
        setLastAccessed(forB, now.minus(Duration.ofHours(2)));
        setLastAccessed(global, now.minus(Duration.ofHours(1)));

        assertEquals(List.of(global, forA), refs(store().listByOwner(LIB_KEY, "agent-a", false, 0, 10)), "its own and the global ones");
        assertEquals(List.of(global, forB, forA), refs(store().listByOwner(LIB_KEY, null, false, 0, 10)));
        assertEquals(List.of(forB), refs(store().listByOwner(LIB_KEY, null, false, 1, 1)), "a page");
        assertTrue(store().listByOwner(LIB_OTHER_KEY, null, true, 0, 10).isEmpty());
        assertTrue(store().listByOwner(ORIGIN, null, true, 0, 10).isEmpty(), "a conversation id is no library");

        store().touchAccess(forA);
        assertEquals(forA, refs(store().listByOwner(LIB_KEY, null, false, 0, 10)).get(0), "opened just now");
    }

    @Test
    default void aWalkThroughALibrarySeesEveryDocumentOnceWhateverIsOpenedMeanwhile() throws Exception {
        List<String> all = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String ref = upload(ORIGIN, "doc " + i).storageRef();
            promote(ref, "doc-" + i);
            setLastAccessed(ref, Instant.now().minus(Duration.ofHours(i + 1)));
            all.add(ref);
        }
        store().softRemove(LIB_KEY, all.get(3), Instant.now());
        String others = upload(LIB_OTHER, "other").storageRef();
        store().promote(others, LIB_OTHER, new OwnerRef(OwnerScope.USER, LIB_OTHER_KEY, LIB_USER), meta("other"));

        List<String> seen = new ArrayList<>();
        String last = null;
        while (true) {
            List<String> page = refs(store().pageOfLibrary(LIB_KEY, last, 2));
            if (page.isEmpty()) {
                break;
            }
            seen.addAll(page);
            last = page.getLast();
            // The document the access order would bring to the front.
            for (String ref : all) {
                if (!seen.contains(ref)) {
                    store().touchAccess(ref);
                    break;
                }
            }
        }
        assertEquals(all.stream().sorted().toList(), seen);
        assertTrue(store().pageOfLibrary(null, null, 2).isEmpty());
    }

    @Test
    default void currentOwnersNamesTheOwnerOfEachExistingRoot() throws Exception {
        String uploaded = upload(ORIGIN, "uploaded").storageRef();
        String saved = upload(ORIGIN, "saved").storageRef();
        promote(saved, "saved");
        String view = textView(uploaded, "u1", "view", ORIGIN).storageRef();
        String deleted = upload(ORIGIN, "deleted").storageRef();
        promote(deleted, "deleted");
        store().deleteLibraryDocument(LIB_KEY, deleted);

        Map<String, OwnerRef> owners = store().currentOwners(List.of(uploaded, saved, view, deleted, "6aba70011a25f8be7920e1ff"));

        assertEquals(Set.of(uploaded, saved), owners.keySet(), "a view is no root, and what is gone is missing");
        assertEquals(new OwnerRef(OwnerScope.CONVERSATION, ORIGIN, LIB_USER), owners.get(uploaded));
        assertEquals(LIB_MINE, owners.get(saved));
        assertTrue(store().currentOwners(List.of()).isEmpty());
    }

    @Test
    default void getLibraryEntryAnswersOnlyForItsOwnersKey() throws Exception {
        String root = upload(ORIGIN, "doc").storageRef();
        String ordinary = upload(ORIGIN, "ordinary").storageRef();
        promote(root, "doc");

        assertEquals("doc", store().getLibraryEntry(LIB_KEY, root).orElseThrow().slug());
        assertTrue(store().getLibraryEntry(LIB_OTHER_KEY, root).isEmpty());
        assertTrue(store().getLibraryEntry(ORIGIN, ordinary).isEmpty(), "a conversation's file is no library entry");
        assertTrue(store().getLibraryEntry(LIB_KEY, ordinary).isEmpty());
    }

    private static byte[] read(InputStream in) throws IOException {
        try (in) {
            return in.readAllBytes();
        }
    }

    @Test
    default void openLibraryRangeReadsOnlyALibraryRootOfItsOwnersKey() throws Exception {
        String root = upload(ORIGIN, "the annual report").storageRef();
        String view = textView(root, "u1", "chapter one", ORIGIN).storageRef();
        String ordinary = upload(ORIGIN, "ordinary").storageRef();
        promote(root, "doc");

        assertArrayEquals(text("the annual report"), read(store().openLibraryRange(LIB_KEY, root, 0, 1_000)));
        assertArrayEquals(text("annual"), read(store().openLibraryRange(LIB_KEY, root, 4, 6)));
        assertArrayEquals(text("report"), read(store().openLibraryRange(LIB_KEY, root, 11, 1_000)), "clipped at the end");
        assertArrayEquals(new byte[0], read(store().openLibraryRange(LIB_KEY, root, 17, 5)), "empty from the end on");
        assertArrayEquals(new byte[0], read(store().openLibraryRange(LIB_KEY, root, 1_000, 5)), "empty far past the end");

        assertThrows(AttachmentNotFoundException.class, () -> store().openLibraryRange(LIB_OTHER_KEY, root, 0, 10), "another owner");
        assertThrows(AttachmentNotFoundException.class, () -> store().openLibraryRange(LIB_KEY, view, 0, 10), "never a view");
        assertThrows(AttachmentNotFoundException.class, () -> store().openLibraryRange(ORIGIN, ordinary, 0, 10),
                "a conversation id as owner key reads nothing, not even its own file");
        assertThrows(AttachmentNotFoundException.class, () -> store().openLibraryRange(ORIGIN, root, 0, 10),
                "nor the file it promoted");
        assertThrows(AttachmentNotFoundException.class, () -> store().openLibraryRange(LIB_KEY, ordinary, 0, 10));
        assertThrows(AttachmentNotFoundException.class, () -> store().openLibraryRange(LIB_KEY, "6aba70011a25f8be7920eeee", 0, 10));
        assertThrows(IllegalArgumentException.class, () -> store().openLibraryRange(LIB_KEY, root, -1, 10));

        assertTrue(store().softRemove(LIB_KEY, root, Instant.parse("2026-11-01T10:00:00Z")));
        assertArrayEquals(text("the annual report"), read(store().openLibraryRange(LIB_KEY, root, 0, 1_000)),
                "a removed document is still its owner's to read; the caller decides");
    }

    @Test
    default void slugsAreUniquePerOwnerOnly() throws Exception {
        LibraryEntry first = promote(upload(ORIGIN, "one").storageRef(), "report");
        LibraryEntry second = promote(upload(ORIGIN, "two").storageRef(), "report");
        LibraryEntry third = promote(upload(ORIGIN, "three").storageRef(), "report");
        LibraryEntry elsewhere = store().promote(upload(LIB_OTHER, "four").storageRef(), LIB_OTHER,
                new OwnerRef(OwnerScope.USER, LIB_OTHER_KEY, null),
                meta("report"));

        assertEquals(List.of("report", "report-2", "report-3"), List.of(first.slug(), second.slug(), third.slug()));
        assertEquals("report", elsewhere.slug(), "another library has its own names");
        assertNull(elsewhere.contributedBy(), "no user known");
    }

    @Test
    default void softRemovalHidesTheDocumentFromItsListingsUntilItIsRestored() throws Exception {
        String root = upload(ORIGIN, "doc").storageRef();
        promote(root, "doc");
        Instant when = Instant.parse("2026-11-01T10:00:00Z");

        assertFalse(store().softRemove(LIB_OTHER_KEY, root, when), "only its owner removes it");
        assertTrue(store().softRemove(LIB_KEY, root, when));
        assertFalse(store().softRemove(LIB_KEY, root, when), "once");

        assertTrue(store().listByOwner(LIB_KEY, null, false, 0, 10).isEmpty());
        LibraryEntry removed = store().listByOwner(LIB_KEY, null, true, 0, 10).get(0);
        assertEquals(when, removed.removedAt());
        assertTrue(store().listAccessible(ORIGIN).isEmpty(), "nor do its grantees list it");
        assertEquals(when, store().getLibraryEntry(LIB_KEY, root).orElseThrow().removedAt());

        assertFalse(store().restore(LIB_OTHER_KEY, root));
        assertTrue(store().restore(LIB_KEY, root));
        assertFalse(store().restore(LIB_KEY, root), "once");
        assertEquals(List.of(root), refs(store().listByOwner(LIB_KEY, null, false, 0, 10)));
        assertEquals(List.of(root), store().listAccessible(ORIGIN).stream().map(Attachment::storageRef).toList());
    }

    @Test
    default void aSoftRemovedDocumentIsReadByNoGranteeUntilItIsRestored() throws Exception {
        String root = upload(ORIGIN, "doc").storageRef();
        promote(root, "doc");
        String view = textView(root, "u1", "the text", ORIGIN).storageRef();
        store().grantAccess(root, LIB_GRANTEE);
        assertArrayEquals("doc".getBytes(StandardCharsets.UTF_8), store().load(root, LIB_GRANTEE));

        assertTrue(store().softRemove(LIB_KEY, root, Instant.parse("2026-11-01T10:00:00Z")));

        for (String reader : List.of(ORIGIN, LIB_GRANTEE)) {
            assertThrows(AttachmentNotFoundException.class, () -> store().load(root, reader), "hidden from " + reader);
            assertThrows(AttachmentNotFoundException.class, () -> store().getMetadata(root, reader));
            assertThrows(AttachmentNotFoundException.class, () -> store().load(view, reader), "and so are its views");
        }

        assertTrue(store().restore(LIB_KEY, root));
        assertArrayEquals("doc".getBytes(StandardCharsets.UTF_8), store().load(root, LIB_GRANTEE), "the grants kept give access back");
        assertArrayEquals("doc".getBytes(StandardCharsets.UTF_8), store().load(root, ORIGIN));
        assertNotNull(store().load(view, ORIGIN));
    }

    // -------------------------------------------------------------- deletion

    @Test
    default void deleteByOwnerLeavesNothingOfTheLibraryAndAnnouncesEachDocument() throws Exception {
        String first = upload(ORIGIN, "first").storageRef();
        String second = upload(ORIGIN, "second").storageRef();
        textView(first, "u1", "view one", ORIGIN);
        imageView(second, "i1", png("view two"), ORIGIN);
        promote(first, "first");
        promote(second, "second");
        store().grantAccess(first, LIB_READER_1);
        String someoneElses = upload(LIB_OTHER, "someone else's").storageRef();
        seedReservation(LIB_KEY, null);
        seedReservation(LIB_OTHER, LIB_OTHER); // a conversation's reservation

        assertEquals(0, store().deleteByOwner(LIB_OTHER), "a conversation id deletes nothing");
        assertEquals(1, reservationsOf(LIB_OTHER), "not even its reservations");
        assertEquals(2, store().deleteByOwner(LIB_KEY));

        for (String root : List.of(first, second)) {
            assertEquals(0, lineageRows(root));
            assertEquals(0, grantRowsOn(root));
            assertThrows(AttachmentNotFoundException.class, () -> store().load(root, LIB_READER_1));
        }
        assertEquals(0, reservationsOf(LIB_KEY));
        assertTrue(store().listByOwner(LIB_KEY, null, true, 0, 10).isEmpty());
        assertEquals(List.of(first, second), rootDeletions().stream().map(AttachmentRootDeleted::rootRef).sorted(
                (a, b) -> Integer.compare(List.of(first, second).indexOf(a), List.of(first, second).indexOf(b))).toList());
        for (AttachmentRootDeleted deleted : rootDeletions()) {
            assertEquals(OwnerScope.USER, deleted.scope());
            assertEquals(LIB_KEY, deleted.ownerKey());
        }
        assertArrayEquals(text("someone else's"), store().load(someoneElses, LIB_OTHER), "another owner's file stays");
        assertEquals(0, store().deleteByOwner(LIB_KEY), "idempotent");
    }

    @Test
    default void deleteLibraryDocumentDeletesOneDocumentOfItsOwner() throws Exception {
        String kept = upload(ORIGIN, "kept").storageRef();
        String gone = upload(ORIGIN, "gone").storageRef();
        textView(gone, "u1", "its view", ORIGIN);
        promote(kept, "kept");
        promote(gone, "gone");
        String ordinary = upload(ORIGIN, "ordinary").storageRef();

        assertFalse(store().deleteLibraryDocument(LIB_OTHER_KEY, gone), "only for its owner");
        assertFalse(store().deleteLibraryDocument(ORIGIN, ordinary), "never a conversation's file");
        assertTrue(store().deleteLibraryDocument(LIB_KEY, gone));

        assertEquals(0, lineageRows(gone));
        assertEquals(List.of(gone), rootDeletions().stream().map(AttachmentRootDeleted::rootRef).toList());
        assertEquals(List.of(kept), refs(store().listByOwner(LIB_KEY, null, true, 0, 10)));
        assertArrayEquals(text("ordinary"), store().load(ordinary, ORIGIN));
        assertFalse(store().deleteLibraryDocument(LIB_KEY, gone), "once");
    }

    // ---------------------------------------------------------------- reaper

    @Test
    default void retentionRunsOutAfterTheLastAccessByTheDocumentsOwnRetentionOrTheDefault() throws Exception {
        setLibraryLimits(new LibraryStoreSupport.Limits(50, 0, 30, 1000));
        String oneDay = upload(ORIGIN, "one day").storageRef();
        String byDefault = upload(ORIGIN, "default").storageRef();
        String forever = upload(ORIGIN, "forever").storageRef();
        store().promote(oneDay, ORIGIN, LIB_MINE, new LibraryMeta("One day", "one-day", null, 1));
        store().promote(byDefault, ORIGIN, LIB_MINE, new LibraryMeta("Default", "default", null, null));
        store().promote(forever, ORIGIN, LIB_MINE, new LibraryMeta("Forever", "forever", null, 0));
        Instant now = Instant.now();

        assertTrue(store().expired(now, 0, 10).isEmpty(), "just saved");
        for (String ref : List.of(oneDay, byDefault, forever)) {
            setLastAccessed(ref, now.minus(Duration.ofDays(2)));
        }
        assertEquals(List.of(oneDay), refs(store().expired(now, 0, 10)));
        setLastAccessed(byDefault, now.minus(Duration.ofDays(31)));
        setLastAccessed(forever, now.minus(Duration.ofDays(3650)));
        assertEquals(List.of(byDefault, oneDay), refs(store().expired(now, 0, 10)), "oldest access first; zero never runs out");
        assertEquals(List.of(byDefault), refs(store().expired(now, 0, 1)));
        assertEquals(List.of(oneDay), refs(store().expired(now, 1, 10)), "the offset leaves out the oldest");

        setLibraryLimits(new LibraryStoreSupport.Limits(50, 0, 0, 1000));
        assertEquals(List.of(oneDay), refs(store().expired(now, 0, 10)), "a default of zero keeps the documents without their own");
    }

    @Test
    default void removedBeforeListsTheDocumentsRemovedLongestAgo() throws Exception {
        String early = upload(ORIGIN, "early").storageRef();
        String late = upload(ORIGIN, "late").storageRef();
        String kept = upload(ORIGIN, "kept").storageRef();
        promote(early, "early");
        promote(late, "late");
        promote(kept, "kept");
        Instant now = Instant.now();
        store().softRemove(LIB_KEY, early, now.minus(Duration.ofDays(40)));
        store().softRemove(LIB_KEY, late, now.minus(Duration.ofDays(35)));

        assertEquals(List.of(early, late), refs(store().removedBefore(now.minus(Duration.ofDays(30)), 0, 10)));
        assertEquals(List.of(early), refs(store().removedBefore(now.minus(Duration.ofDays(38)), 0, 10)));
        assertEquals(List.of(early), refs(store().removedBefore(now, 0, 1)));
        assertEquals(List.of(late), refs(store().removedBefore(now, 1, 1)), "the offset leaves out the longest removed");
    }

    // ------------------------------------------------------------------ move

    @Test
    default void moveOwnerReKeysTheLineageKeepsTheGrantsAndAnnouncesIt() throws Exception {
        String root = upload(ORIGIN, "moving").storageRef();
        String view = textView(root, "u1", "its view", ORIGIN).storageRef();
        promote(root, "report");
        store().promote(upload(LIB_OTHER, "there").storageRef(), LIB_OTHER, new OwnerRef(OwnerScope.USER, LIB_OTHER_KEY, null), meta("report"));
        OwnerRef theirs = new OwnerRef(OwnerScope.USER, LIB_OTHER_KEY, null);

        assertThrows(AttachmentNotFoundException.class, () -> store().moveOwner(root, LIB_OTHER_KEY, LIB_MINE), "not from a key that lacks it");
        assertThrows(IllegalArgumentException.class, () -> store().moveOwner(root, LIB_KEY, LIB_MINE), "not to itself");
        LibraryEntry moved = store().moveOwner(root, LIB_KEY, theirs);

        assertEquals(LIB_OTHER_KEY, moved.ownerKey());
        assertEquals("report-2", moved.slug(), "the slug is suffixed where it is taken");
        OwnerRef viewOwner = store().ownerOf(view, ORIGIN);
        assertEquals(OwnerScope.USER, viewOwner.scope());
        assertEquals(LIB_OTHER_KEY, viewOwner.ownerKey(), "the lineage moved with it");
        assertArrayEquals(text("its view"), store().load(view, ORIGIN), "the grants stay");
        assertEquals(view, textView(root, "u1", "its view", ORIGIN).storageRef(),
                "the view is keyed by its new owner: the same bytes deduplicate against it");
        assertEquals(1, lineageRows(root));
        assertTrue(store().listByOwner(LIB_KEY, null, true, 0, 10).isEmpty());
        assertEquals(new AttachmentOwnerChanged(root, LIB_KEY, LIB_OTHER_KEY, OwnerScope.USER), ownerChanges().get(ownerChanges().size() - 1));
    }

    @Test
    default void moveIntoATeamKeepsTheContributorAndCountsAgainstTheTeam() throws Exception {
        String root = upload(ORIGIN, "for the team").storageRef();
        String view = textView(root, "u1", "its view", ORIGIN).storageRef();
        promote(root, "handbook");
        OwnerRef team = new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, null);

        LibraryEntry moved = store().moveOwner(root, LIB_KEY, team);

        assertEquals(OwnerScope.TEAM, moved.scope());
        assertEquals(LIB_TEAM_KEY, moved.ownerKey());
        assertEquals(LIB_USER, moved.contributedBy(), "the contributor is the one who saved it, not whoever moved it");
        assertEquals(List.of(root), refs(store().listByOwner(LIB_TEAM_KEY, null, false, 0, 10)));
        assertEquals(OwnerScope.TEAM, store().ownerOf(view, ORIGIN).scope(), "the lineage moved with it");
        assertEquals(new AttachmentOwnerChanged(root, LIB_KEY, LIB_TEAM_KEY, OwnerScope.TEAM), ownerChanges().get(ownerChanges().size() - 1));
        assertArrayEquals(text("for the team"), store().openLibraryRange(LIB_TEAM_KEY, root, 0, 100).readAllBytes(),
                "read by the team's owner key");

        // And on to a second team: the team's own quota applies, not the user's.
        setLibraryLimits(new LibraryStoreSupport.Limits(0, 0, 365, 1000));
        setTeamLibraryLimits(1, 0);
        String second = upload(ORIGIN, "another").storageRef();
        promote(second, "another");
        var full = assertThrows(AttachmentQuotaExceededException.class, () -> store().moveOwner(second, LIB_KEY, team));
        assertEquals(AttachmentQuotaExceededException.SCOPE_LIBRARY, full.getScope());
        assertEquals(LIB_KEY, store().getLibraryEntry(LIB_KEY, second).orElseThrow().ownerKey(), "a refused move leaves it where it was");

        LibraryEntry onward = store().moveOwner(root, LIB_TEAM_KEY, new OwnerRef(OwnerScope.TEAM, LIB_OTHER_TEAM_KEY, null));
        assertEquals(LIB_OTHER_TEAM_KEY, onward.ownerKey());
        assertEquals(LIB_USER, onward.contributedBy());
        assertTrue(store().getLibraryEntry(LIB_TEAM_KEY, root).isEmpty(), "gone from the first team");
        assertEquals(second, store().moveOwner(second, LIB_KEY, team).storageRef(), "the first team has room again");
    }

    @Test
    default void aGrantConditionalOnTheOwnerIsRefusedOnceTheDocumentLeftThatLibrary() throws Exception {
        String root = upload(ORIGIN, "team secret").storageRef();
        String view = textView(root, "u1", "its view", ORIGIN).storageRef();
        promote(root, "handbook");
        store().moveOwner(root, LIB_KEY, new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, null));

        store().grantAccessIfOwnedBy(root, LIB_GRANTEE, LIB_TEAM_KEY);
        assertArrayEquals(text("team secret"), store().load(root, LIB_GRANTEE));
        assertArrayEquals(text("its view"), store().load(view, LIB_GRANTEE), "the lineage is granted with the root");

        store().moveOwner(root, LIB_TEAM_KEY, new OwnerRef(OwnerScope.TEAM, LIB_OTHER_TEAM_KEY, null));

        assertThrows(AttachmentNotFoundException.class, () -> store().grantAccessIfOwnedBy(root, LIB_STRANGER, LIB_TEAM_KEY));
        assertThrows(AttachmentNotFoundException.class, () -> store().grantAccessIfOwnedBy(view, LIB_STRANGER, LIB_TEAM_KEY));
        assertThrows(AttachmentStoreException.class, () -> store().load(root, LIB_STRANGER), "no grant was written");
        store().grantAccessIfOwnedBy(view, LIB_STRANGER, LIB_OTHER_TEAM_KEY);
        assertArrayEquals(text("team secret"), store().load(root, LIB_STRANGER), "by a view, the grant is on the root");
    }

    @Test
    default void aTeamDocumentIsFoundByItsRefOnlyWhileATeamHasIt() throws Exception {
        String root = upload(ORIGIN, "for the team").storageRef();
        assertTrue(store().teamDocument(root).isEmpty(), "a conversation's upload");
        promote(root, "handbook");
        assertTrue(store().teamDocument(root).isEmpty(), "a personal library's document");

        store().moveOwner(root, LIB_KEY, new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, null));

        LibraryEntry found = store().teamDocument(root).orElseThrow();
        assertEquals(root, found.storageRef());
        assertEquals(LIB_TEAM_KEY, found.ownerKey());
        assertEquals(LIB_USER, found.contributedBy());

        assertTrue(store().deleteLibraryDocument(LIB_TEAM_KEY, root));
        assertTrue(store().teamDocument(root).isEmpty(), "deleted");
    }

    @Test
    default void aTeamAddPromotesIntoTheTeamWithItsContributorAndApproval() throws Exception {
        String root = upload(ORIGIN, "for the team").storageRef();
        String view = textView(root, "u1", "its view", ORIGIN).storageRef();
        OwnerRef team = new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, LIB_USER);

        LibraryEntry added = store().promote(root, ORIGIN, team, new LibraryMeta("Handbook", "handbook", null, null, "admin-1", LIB_USER));

        assertEquals(OwnerScope.TEAM, added.scope());
        assertEquals(LIB_TEAM_KEY, added.ownerKey());
        assertEquals(LIB_USER, added.contributedBy());
        assertEquals("admin-1", added.approvedBy(), "who confirmed the add is kept on the entry");
        assertEquals(LIB_USER, added.onBehalfOf());
        LibraryEntry read = store().getLibraryEntry(LIB_TEAM_KEY, root).orElseThrow();
        assertEquals("admin-1", read.approvedBy(), "and read back");
        assertEquals(LIB_USER, read.onBehalfOf());
        assertEquals(List.of(root), refs(store().listByOwner(LIB_TEAM_KEY, null, false, 0, 10)));
        assertEquals("admin-1", store().listByOwner(LIB_TEAM_KEY, null, false, 0, 10).get(0).approvedBy());
        assertEquals(OwnerScope.TEAM, store().ownerOf(view, ORIGIN).scope(), "the lineage moved with it");
        assertArrayEquals(text("for the team"), store().load(root, ORIGIN), "the adding conversation keeps a grant");
        assertEquals(new AttachmentOwnerChanged(root, ORIGIN, LIB_TEAM_KEY, OwnerScope.TEAM), ownerChanges().get(ownerChanges().size() - 1));

        // A personal save carries no attribution; the team's quota counts, not the
        // user's.
        String mine = upload(ORIGIN, "mine").storageRef();
        assertNull(promote(mine, "mine").approvedBy());
        setTeamLibraryLimits(1, 0);
        String another = upload(ORIGIN, "another").storageRef();
        var full = assertThrows(AttachmentQuotaExceededException.class,
                () -> store().promote(another, ORIGIN, team, new LibraryMeta("Another", "another", null, null)));
        assertEquals(AttachmentQuotaExceededException.SCOPE_LIBRARY, full.getScope());
        assertEquals(OwnerScope.CONVERSATION, store().ownerOf(another, ORIGIN).scope(), "a refused add leaves it where it was");
    }

    @Test
    default void aTeamsOwnSettingTightensItsQuotaInTheStore() throws Exception {
        setTeamLibraryPolicy(new TeamLibraryPolicy() {
            @Override
            public LibraryStoreSupport.Limits libraryLimits(String teamOwnerKey, LibraryStoreSupport.Limits operator) {
                return LIB_TEAM_KEY.equals(teamOwnerKey)
                        ? new LibraryStoreSupport.Limits(1, operator.maxTotalBytesPerOwner(), operator.defaultRetentionDays(),
                                operator.maxGrantsPerDocument())
                        : operator;
            }

            @Override
            public int maxConcurrentJobs(String teamOwnerKey, int operatorMax) {
                return operatorMax;
            }
        });
        String first = upload(ORIGIN, "first").storageRef();
        promote(first, "first");
        String second = upload(ORIGIN, "second").storageRef();
        promote(second, "second");
        OwnerRef team = new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, null);
        store().moveOwner(first, LIB_KEY, team);

        var full = assertThrows(AttachmentQuotaExceededException.class, () -> store().moveOwner(second, LIB_KEY, team),
                "the team's own limit of one document, under the operator's 500");
        assertEquals(AttachmentQuotaExceededException.SCOPE_LIBRARY, full.getScope());
        assertEquals(LIB_OTHER_TEAM_KEY, store().moveOwner(second, LIB_KEY, new OwnerRef(OwnerScope.TEAM, LIB_OTHER_TEAM_KEY, null)).ownerKey(),
                "another team keeps the operator's limit");
    }

    private static List<String> refs(List<LibraryEntry> entries) {
        return entries.stream().map(LibraryEntry::storageRef).toList();
    }

    // ------------------------------------------------- WP-5a.4: reaper, erasure

    /** A user whose library key is derived as erasure derives it. */
    String ERASED_USER = "user-6aba70011a25f8be7920e1b1";

    private static OwnerRef libraryOf(String userId) {
        return new OwnerRef(OwnerScope.USER, LibraryIdentity.ownerKeyOf(userId), userId);
    }

    /**
     * A user-memory store backed by a map: what the memory-card writer and its
     * deletion listener need.
     */
    private static IUserMemoryStore cardMemory(Map<String, UserMemoryEntry> rows) throws Exception {
        IUserMemoryStore memory = mock(IUserMemoryStore.class);
        AtomicLong ids = new AtomicLong();
        when(memory.upsert(any())).thenAnswer(inv -> {
            UserMemoryEntry e = inv.getArgument(0);
            String rowKey = e.userId() + "|" + e.key();
            UserMemoryEntry existing = rows.get(rowKey);
            String id = existing != null ? existing.id() : "mem-" + ids.incrementAndGet();
            rows.put(rowKey, new UserMemoryEntry(id, e.userId(), e.key(), e.value(), e.category(), e.visibility(), e.sourceAgentId(),
                    e.groupIds(), e.sourceConversationId(), false, 0, Instant.now(), Instant.now(), e.lastWriterAgentId()));
            return id;
        });
        when(memory.getEntriesByCategory(anyString(), anyString())).thenAnswer(inv -> rows.values().stream()
                .filter(e -> e.userId().equals(inv.getArgument(0)) && inv.getArgument(1).equals(e.category())).toList());
        doAnswer(inv -> rows.values().removeIf(e -> e.id().equals(inv.getArgument(0)))).when(memory).deleteEntry(anyString());
        return memory;
    }

    @Test
    default void erasingAUsersLibraryLeavesNoRowGrantReservationOrCardAndSparesEveryoneElse() throws Exception {
        OwnerRef library = libraryOf(ERASED_USER);
        String ownerKey = library.ownerKey();
        // Uploaded by the user who saves them, as the library tools do: the store
        // announces a deletion with the uploader, whose cards the listener removes.
        String first = store().store(text("first"), "text/plain", "report.txt", ORIGIN, "default", ERASED_USER).storageRef();
        String second = store().store(text("second"), "text/plain", "report.txt", ORIGIN, "default", ERASED_USER).storageRef();
        textView(first, "u1", "view one", ORIGIN);
        imageView(second, "i1", png("view two"), ORIGIN);
        LibraryEntry firstEntry = store().promote(first, ORIGIN, library, meta("first"));
        LibraryEntry secondEntry = store().promote(second, ORIGIN, library, meta("second"));
        store().softRemove(ownerKey, second, Instant.now());
        store().grantAccess(first, LIB_READER_1);
        seedReservation(ownerKey, null);
        String othersRef = upload(LIB_OTHER, "another user's document").storageRef();
        LibraryEntry othersEntry = store().promote(othersRef, LIB_OTHER, LIB_MINE, meta("others"));

        Map<String, UserMemoryEntry> cards = new LinkedHashMap<>();
        DocumentCardWriter writer = new DocumentCardWriter(cardMemory(cards));
        assertTrue(writer.write(ERASED_USER, firstEntry));
        assertTrue(writer.write(ERASED_USER, secondEntry));
        assertTrue(writer.write(LIB_USER, othersEntry));
        assertEquals(3, cards.size());

        var participant = new LibraryDocumentsGdprParticipant(store());
        assertEquals(LibraryDocumentsGdprParticipant.NAME, participant.name());
        assertEquals(0, participant.stopInFlightWork(ERASED_USER));
        assertEquals(2, participant.erase(ERASED_USER), "the soft-removed document too");

        for (String root : List.of(first, second)) {
            assertEquals(0, lineageRows(root), "no row of the document or its views: " + root);
            assertEquals(0, grantRowsOn(root));
        }
        assertEquals(0, grantRowsHeldBy(LIB_READER_1));
        assertEquals(0, reservationsOf(ownerKey));
        assertTrue(store().listByOwner(ownerKey, null, true, 0, 10).isEmpty());
        assertEquals(0, new LibraryPendingDeletesGdprParticipant(store()).erase(ERASED_USER), "inline bytes leave nothing pending");

        // The announcements carry what removes the cards; deliver them as CDI would.
        var listener = new DocumentCardLifecycleListener(writer);
        for (AttachmentRootDeleted deleted : rootDeletions()) {
            listener.onRootDeleted(deleted);
        }
        assertEquals(List.of(LIB_USER), cards.values().stream().map(UserMemoryEntry::userId).toList(), "only the other user's card is left");

        assertEquals(List.of(othersRef), refs(store().listByOwner(LIB_KEY, null, true, 0, 10)), "another user's library stays");
        assertArrayEquals(text("another user's document"), store().load(othersRef, LIB_OTHER));
        assertEquals(0, participant.erase(ERASED_USER), "idempotent");
        assertNull(participant.export(ERASED_USER), "nothing left to export");
    }

    @Test
    default void theExportListsDocumentsAndTheirViewsAsMetadataOnly() throws Exception {
        OwnerRef library = libraryOf(ERASED_USER);
        String root = upload(ORIGIN, "exported").storageRef();
        textView(root, "u1", "part one", ORIGIN);
        textView(root, "u2", "part two", ORIGIN);
        imageView(root, "i1", png("a chart"), ORIGIN);
        String removed = upload(ORIGIN, "removed").storageRef();
        store().promote(root, ORIGIN, library, new LibraryMeta("Annual report", "annual", "agent-1", 30));
        store().promote(removed, ORIGIN, library, meta("removed"));
        store().softRemove(library.ownerKey(), removed, Instant.now());

        @SuppressWarnings("unchecked")
        Map<String, Object> section = (Map<String, Object>) new LibraryDocumentsGdprParticipant(store()).export(ERASED_USER);

        assertNotNull(section);
        assertEquals(false, section.get(UserDataExport.SECTION_TRUNCATED));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> documents = (List<Map<String, Object>>) section.get("documents");
        assertEquals(2, documents.size(), "soft-removed documents are exported too");
        Map<String, Object> annual = documents.stream().filter(d -> "mine/annual".equals(d.get("name"))).findFirst().orElseThrow();
        assertEquals("Annual report", annual.get("title"));
        assertEquals("self", annual.get("scope"));
        assertEquals(30, annual.get("retentionDays"));
        assertEquals(List.of(Map.of("kind", "IMAGE", "count", 1L, "totalBytes", (long) png("a chart").length),
                Map.of("kind", "TEXT_PART", "count", 2L, "totalBytes", (long) (text("part one").length + text("part two").length))),
                annual.get("derivedViews"));
        String rendered = section.toString();
        for (String secret : List.of(root, removed, library.ownerKey(), "agent-1")) {
            assertFalse(rendered.contains(secret), "no reference, owner key or agent id in the export: " + secret);
        }
        assertNull(new LibraryDocumentsGdprParticipant(store()).export("user-without-a-library-6aba70011a25"));
    }

    @Test
    default void libraryViewsAnswerOnlyForTheDocumentsOwner() throws Exception {
        String root = upload(ORIGIN, "viewed").storageRef();
        textView(root, "u1", "part", ORIGIN);
        String ordinary = upload(ORIGIN, "ordinary").storageRef();
        textView(ordinary, "u1", "part", ORIGIN);
        promote(root, "viewed");

        assertEquals(List.of(new IAttachmentStore.ViewSummary("TEXT_PART", 1, text("part").length)), store().libraryViews(LIB_KEY, root));
        assertTrue(store().libraryViews(LIB_OTHER_KEY, root).isEmpty(), "another owner key");
        assertTrue(store().libraryViews(ORIGIN, ordinary).isEmpty(), "never a conversation's file");
        assertTrue(store().libraryViews(LIB_KEY, null).isEmpty());
    }

    @Test
    default void expiredNeverListsASoftRemovedDocument() throws Exception {
        String root = upload(ORIGIN, "removed but expired").storageRef();
        store().promote(root, ORIGIN, LIB_MINE, new LibraryMeta("Old", "old", null, 1));
        Instant now = Instant.now();
        setLastAccessed(root, now.minus(Duration.ofDays(10)));
        assertEquals(List.of(root), refs(store().expired(now, 0, 10)));

        store().softRemove(LIB_KEY, root, now);
        assertTrue(store().expired(now, 0, 10).isEmpty(), "the grace period decides for a removed document");
        store().restore(LIB_KEY, root);
        assertEquals(List.of(root), refs(store().expired(now, 0, 10)));
    }

    private String teamDocument(String body, String slug, String teamKey, String contributor, LibraryMeta meta) throws Exception {
        String root = upload(ORIGIN, body).storageRef();
        store().promote(root, ORIGIN, new OwnerRef(OwnerScope.TEAM, teamKey, contributor), meta != null ? meta : meta(slug));
        return root;
    }

    @Test
    default void aTeamsDocumentsExpireByTheShorterOfTheirOwnAndTheTeamsRetention() throws Exception {
        String own = teamDocument("own", "own", LIB_TEAM_KEY, LIB_USER, new LibraryMeta("Own", "own", null, 5));
        String forever = teamDocument("zero", "zero", LIB_TEAM_KEY, LIB_USER, new LibraryMeta("Zero", "zero", null, 0));
        String plain = teamDocument("plain", "plain", LIB_TEAM_KEY, LIB_USER, null);
        String removed = teamDocument("removed", "removed", LIB_TEAM_KEY, LIB_USER, null);
        String elsewhere = teamDocument("elsewhere", "elsewhere", LIB_OTHER_TEAM_KEY, LIB_USER, null);
        String mine = upload(ORIGIN, "mine").storageRef();
        promote(mine, "mine");
        Instant now = Instant.now();
        store().softRemove(LIB_TEAM_KEY, removed, now);
        int age = 40;
        for (String ref : List.of(own, plain, forever, removed, elsewhere, mine)) {
            setLastAccessed(ref, now.minus(Duration.ofDays(age--)));
        }

        assertEquals(List.of(own, plain, forever), refs(store().expiredOfTeam(LIB_TEAM_KEY, 30, now, 0, 10)), "oldest access first");
        assertEquals(List.of(plain), refs(store().expiredOfTeam(LIB_TEAM_KEY, 30, now, 1, 1)));
        assertEquals(List.of(own), refs(store().expiredOfTeam(LIB_TEAM_KEY, 39, now, 0, 1)));
        assertEquals(List.of(own), refs(store().expiredOfTeam(LIB_TEAM_KEY, 365, now, 0, 10)), "its own is shorter");
        assertEquals(List.of(own), refs(store().expiredOfTeam(LIB_TEAM_KEY, 0, now, 0, 10)), "no team bound: only its own");
        setLastAccessed(own, now.minus(Duration.ofDays(4)));
        assertTrue(store().expiredOfTeam(LIB_TEAM_KEY, 365, now, 0, 10).isEmpty());
        assertTrue(store().expiredOfTeam(LIB_KEY, 1, now, 0, 10).isEmpty(), "a personal library is not a team's");
        assertTrue(store().expiredOfTeam(null, 1, now, 0, 10).isEmpty());
    }

    @Test
    default void theContributionsOfAPersonAreListedAcrossTeamsRemovedOnesIncludedAndInPages() throws Exception {
        String here = teamDocument("here", "here", LIB_TEAM_KEY, LIB_USER, null);
        String there = teamDocument("there", "there", LIB_OTHER_TEAM_KEY, LIB_USER, null);
        String removed = teamDocument("gone", "gone", LIB_TEAM_KEY, LIB_USER, null);
        store().softRemove(LIB_TEAM_KEY, removed, Instant.now());
        teamDocument("others", "others", LIB_TEAM_KEY, "user-other", null);
        String mine = upload(ORIGIN, "mine").storageRef();
        promote(mine, "mine");

        assertEquals(Set.of(here, there, removed), new HashSet<>(refs(store().teamDocumentsContributedBy(LIB_USER, 0, 10))));
        var paged = new HashSet<String>();
        for (int offset = 0; offset < 3; offset++) {
            List<String> page = refs(store().teamDocumentsContributedBy(LIB_USER, offset, 1));
            assertEquals(1, page.size(), "the limit is honoured");
            assertTrue(paged.add(page.getFirst()), "no page repeats one");
        }
        assertEquals(Set.of(here, there, removed), paged, "a stable order: no page repeats or drops one");
        assertTrue(store().teamDocumentsContributedBy(LIB_USER, 3, 10).isEmpty());
        assertTrue(store().teamDocumentsContributedBy(null, 0, 10).isEmpty());
    }

    @Test
    default void pseudonymizingAPersonLeavesNoTraceOfTheirIdOnTeamDocumentsAndKeepsThoseReadable() throws Exception {
        String pseudonym = "gdpr-erased:k1:6aba";
        String root = teamDocument("handbook", "handbook", LIB_TEAM_KEY, LIB_USER,
                new LibraryMeta("Handbook", "handbook", null, null, LIB_USER, LIB_USER));
        String view = textView(root, "u1", "its view", ORIGIN).storageRef();
        store().softRemove(LIB_TEAM_KEY, teamDocument("removed", "removed", LIB_TEAM_KEY, LIB_USER, null), Instant.now());
        assertEquals(LIB_USER, storedUploader(view), "a view is stored with its uploader");
        String approved = teamDocument("theirs", "theirs", LIB_TEAM_KEY, "user-other",
                new LibraryMeta("Theirs", "theirs", null, null, LIB_USER, "user-other"));
        String mine = upload(ORIGIN, "mine").storageRef();
        promote(mine, "mine");

        assertEquals(0, store().pseudonymizeTeamReferences(LIB_USER, pseudonym, false), "the contributor is left");
        assertEquals(2, store().teamDocumentsContributedBy(LIB_USER, 0, 10).size());
        assertEquals(pseudonym, store().getLibraryEntry(LIB_TEAM_KEY, root).orElseThrow().approvedBy());

        assertEquals(2, store().pseudonymizeTeamReferences(LIB_USER, pseudonym, true));

        for (LibraryEntry entry : store().listByOwner(LIB_TEAM_KEY, null, true, 0, 10)) {
            assertFalse(entry.toString().contains(LIB_USER), entry.toString());
        }
        for (String ref : List.of(root, view, approved)) {
            assertNull(storedUploader(ref), "the uploader is cleared, on the views too");
        }
        LibraryEntry others = store().getLibraryEntry(LIB_TEAM_KEY, approved).orElseThrow();
        assertEquals("user-other", others.contributedBy(), "somebody else's contribution stays theirs");
        assertEquals("user-other", others.onBehalfOf());
        assertEquals(pseudonym, others.approvedBy());
        assertEquals(LIB_USER, store().getLibraryEntry(LIB_KEY, mine).orElseThrow().contributedBy(), "the personal library is not this step's");
        assertArrayEquals(text("handbook"), store().load(root, ORIGIN));
        assertArrayEquals(text("its view"), store().load(view, ORIGIN), "the views stay");
        assertEquals(2, store().teamDocumentsContributedBy(pseudonym, 0, 10).size(), "found again by the pseudonym");
        assertEquals(0, store().pseudonymizeTeamReferences(LIB_USER, pseudonym, true), "a second run finds nothing");
        assertThrows(IllegalArgumentException.class, () -> store().pseudonymizeTeamReferences(null, pseudonym, true));
        assertThrows(IllegalArgumentException.class, () -> store().pseudonymizeTeamReferences(LIB_USER, " ", true));
    }

    /**
     * A background job that was already running when the person was erased goes on
     * writing views.
     */
    @Test
    default void aViewWrittenAfterAnErasureRecordsNobody_andNoneIsWrittenForADeletedDocument() throws Exception {
        String kept = teamDocument("kept", "kept", LIB_TEAM_KEY, LIB_USER, null);
        String deleted = teamDocument("deleted", "deleted", LIB_TEAM_KEY, LIB_USER, null);
        store().pseudonymizeTeamReferences(LIB_USER, "gdpr-erased:k1:6aba", true);
        store().deleteLibraryDocument(LIB_TEAM_KEY, deleted);

        assertNull(storedUploader(textView(kept, "u1", "late", ORIGIN).storageRef()));
        assertThrows(AttachmentStoreException.class, () -> textView(deleted, "u1", "late", ORIGIN));
    }

    /**
     * The erasure runs between the writer's first read of the root and the write of
     * the view. The team's settings are read in that window on PostgreSQL (before
     * the transaction) and under the root's lock on GridFS, where the erasure then
     * has to wait for the lock.
     */
    @Test
    default void aViewStoredWhileItsUploaderIsErasedDoesNotKeepThem() throws Exception {
        String root = teamDocument("raced", "raced", LIB_TEAM_KEY, LIB_USER, null);
        ExecutorService erasing = Executors.newSingleThreadExecutor();
        var erasure = new AtomicReference<Future<?>>();
        TeamLibraryPolicy policy = mock(TeamLibraryPolicy.class);
        when(policy.libraryLimits(anyString(), any())).thenAnswer(i -> {
            if (erasure.get() == null) {
                erasure.set(erasing.submit(() -> store().pseudonymizeTeamReferences(LIB_USER, "gdpr-erased:k1:6aba", true)));
                try {
                    erasure.get().get(2, TimeUnit.SECONDS);
                } catch (TimeoutException waitingForTheLock) {
                    // It goes on once this write releases the lock.
                }
            }
            return i.getArgument(1);
        });
        setTeamLibraryPolicy(policy);
        try {
            String view = imageView(root, "i1", png("late"), ORIGIN).storageRef();
            erasure.get().get(30, TimeUnit.SECONDS);
            assertNull(storedUploader(view));
            assertNull(storedUploader(root));
        } finally {
            setTeamLibraryPolicy(null);
            erasing.shutdownNow();
        }
    }

    @Test
    default void thePurgeOfATeamThatIsGoneDeletesOnlyWhatWasInTheLibraryByThen() throws Exception {
        String before = teamDocument("before", "before", LIB_TEAM_KEY, LIB_USER, null);
        String view = textView(before, "u1", "its view", ORIGIN).storageRef();
        String moved = teamDocument("moved", "moved", LIB_OTHER_TEAM_KEY, LIB_USER, null);
        Thread.sleep(1100);
        Instant since = Instant.now();
        Thread.sleep(1100);
        String after = teamDocument("after", "after", LIB_TEAM_KEY, LIB_USER, null);
        store().moveOwner(moved, LIB_OTHER_TEAM_KEY, new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, null));

        assertFalse(store().deleteLibraryDocumentSavedBy(LIB_TEAM_KEY, after, since), "added since");
        assertFalse(store().deleteLibraryDocumentSavedBy(LIB_TEAM_KEY, moved, since), "moved in since");
        assertFalse(store().deleteLibraryDocumentSavedBy(LIB_OTHER_TEAM_KEY, before, since), "another team's key");
        assertTrue(store().deleteLibraryDocumentSavedBy(LIB_TEAM_KEY, before, since));

        assertEquals(Set.of(after, moved), new HashSet<>(refs(store().listByOwner(LIB_TEAM_KEY, null, true, 0, 10))));
        assertThrows(AttachmentStoreException.class, () -> store().load(view, ORIGIN));
    }

    @Test
    default void leavingATeamWithdrawsTheConversationsGrantsOnThatTeamsDocumentsOnly() throws Exception {
        String left = teamDocument("left", "left", LIB_TEAM_KEY, "user-other", null);
        String legacyOnly = teamDocument("legacy", "legacy", LIB_TEAM_KEY, "user-other", null);
        String kept = teamDocument("kept", "kept", LIB_OTHER_TEAM_KEY, "user-other", null);
        String personal = upload(ORIGIN, "personal").storageRef();
        promote(personal, "personal");
        String shared = upload(LIB_OTHER, "a conversation's file").storageRef();
        for (String ref : List.of(left, kept, personal, shared)) {
            store().grantAccess(ref, LIB_GRANTEE);
        }
        seedLegacyGrant(legacyOnly, LIB_GRANTEE);
        store().grantAccess(left, LIB_READER_1);

        assertEquals(2, store().revokeTeamGrants(LIB_GRANTEE, List.of(LIB_OTHER_TEAM_KEY)));

        for (String ref : List.of(left, legacyOnly)) {
            assertThrows(AttachmentStoreException.class, () -> store().load(ref, LIB_GRANTEE));
            assertFalse(legacyGrantees(ref).contains(LIB_GRANTEE), "the legacy shape too: an older node reads it");
        }
        for (String ref : List.of(kept, personal, shared)) {
            assertNotNull(store().load(ref, LIB_GRANTEE));
        }
        assertNotNull(store().load(left, LIB_READER_1), "another conversation keeps its own");
        assertEquals(0, store().revokeTeamGrants(LIB_GRANTEE, List.of(LIB_OTHER_TEAM_KEY)));
        assertEquals(1, store().revokeTeamGrants(LIB_GRANTEE, List.of()), "in no team any more");
        assertNotNull(store().load(personal, LIB_GRANTEE));
    }

    @Test
    default void aTeamThatIsGoneLosesEveryGrantOnItsDocumentsAndKeepsTheDocuments() throws Exception {
        String doc = teamDocument("doc", "doc", LIB_TEAM_KEY, LIB_USER, null);
        String elsewhere = teamDocument("elsewhere", "elsewhere", LIB_OTHER_TEAM_KEY, LIB_USER, null);
        String personal = upload(ORIGIN, "personal").storageRef();
        promote(personal, "personal");
        store().grantAccess(doc, LIB_GRANTEE);
        seedLegacyGrant(doc, LIB_READER_1);

        assertEquals(1, store().revokeGrantsOfTeam(LIB_TEAM_KEY));

        for (String conversation : List.of(ORIGIN, LIB_GRANTEE, LIB_READER_1)) {
            assertThrows(AttachmentStoreException.class, () -> store().load(doc, conversation));
        }
        assertEquals(0, grantRowsOn(doc));
        assertTrue(legacyGrantees(doc).isEmpty());
        assertEquals(List.of(doc), refs(store().listByOwner(LIB_TEAM_KEY, null, true, 0, 10)));
        assertNotNull(store().load(elsewhere, ORIGIN));
        assertEquals(0, store().revokeGrantsOfTeam(LIB_TEAM_KEY), "nothing left");
        assertEquals(0, store().revokeGrantsOfTeam(LIB_KEY), "a personal library is not a team's");
        assertNotNull(store().load(personal, ORIGIN));
        store().grantAccessIfOwnedBy(doc, LIB_GRANTEE, LIB_TEAM_KEY);
        assertNotNull(store().load(doc, LIB_GRANTEE), "opened again once the team is back");
    }

    @Test
    default void scheduledRetentionLeavesTeamDocumentsAlone() throws Exception {
        setLibraryLimits(new LibraryStoreSupport.Limits(50, 0, 30, 1000));
        Instant now = Instant.now();
        OwnerRef team = new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, null);
        String mine = upload(ORIGIN, "mine").storageRef();
        String teamOwn = upload(ORIGIN, "team, own retention").storageRef();
        String teamDefault = upload(ORIGIN, "team, default retention").storageRef();
        String teamRemoved = upload(ORIGIN, "team, removed").storageRef();
        promote(mine, "mine");
        store().promote(teamOwn, ORIGIN, LIB_MINE, new LibraryMeta("Own", "own", null, 1));
        promote(teamDefault, "default");
        promote(teamRemoved, "removed");
        for (String ref : List.of(teamOwn, teamDefault, teamRemoved)) {
            store().moveOwner(ref, LIB_KEY, team);
        }
        // The team documents are the longest unopened: listed first if they were
        // listed.
        for (String ref : List.of(teamOwn, teamDefault, teamRemoved)) {
            setLastAccessed(ref, now.minus(Duration.ofDays(60)));
        }
        setLastAccessed(mine, now.minus(Duration.ofDays(31)));
        store().softRemove(LIB_TEAM_KEY, teamRemoved, now.minus(Duration.ofDays(31)));

        assertEquals(List.of(mine), refs(store().expired(now, 0, 1)), "a skipped team row takes no place in the batch");
        assertEquals(List.of(mine), refs(store().expired(now, 0, 10)));

        var reaper = new DocumentLibraryReaper(store(), DocumentSettings.none(), null, Clock.fixed(now, ZoneOffset.UTC));
        DocumentLibraryReaper.Result result = reaper.reap();

        assertEquals(1, result.expired());
        assertEquals(1, result.purged(), "a removed team document is still purged after its grace period");
        assertEquals(0, result.failed());
        var kept = new HashSet<>(refs(store().listByOwner(LIB_TEAM_KEY, null, true, 0, 10)));
        assertEquals(Set.of(teamOwn, teamDefault), kept);
        assertTrue(store().listByOwner(LIB_KEY, null, true, 0, 10).isEmpty());
    }

    // -------------------------------------------------------- document index

    @Test
    default void theIndexChunksGoWithEveryWayALibraryDocumentIsDeleted() throws Exception {
        setLibraryLimits(new LibraryStoreSupport.Limits(50, 0, 30, 1000));
        Instant now = Instant.now();
        String expired = upload(ORIGIN, "expired").storageRef();
        String purged = upload(ORIGIN, "purged").storageRef();
        String inGrace = upload(ORIGIN, "in grace").storageRef();
        String erased = upload(ORIGIN, "erased").storageRef();
        String erasedRemoved = upload(ORIGIN, "erased, removed").storageRef();
        promote(expired, "expired");
        promote(purged, "purged");
        promote(inGrace, "in-grace");
        OwnerRef library = libraryOf(ERASED_USER);
        store().promote(erased, ORIGIN, library, meta("erased"));
        store().promote(erasedRemoved, ORIGIN, library, meta("erased-removed"));
        DocumentIndexChunks index = new DocumentIndexChunks();
        for (String root : List.of(expired, purged, inGrace)) {
            index.add(root, LIB_KEY);
        }
        // One under the owner it had before it was saved, as a missed event leaves it.
        index.add(erased, ORIGIN);
        index.add(erasedRemoved, library.ownerKey());
        setLastAccessed(expired, now.minus(Duration.ofDays(31)));
        store().softRemove(LIB_KEY, purged, now.minus(Duration.ofDays(31)));
        store().softRemove(LIB_KEY, inGrace, now.minus(Duration.ofDays(29)));
        store().softRemove(library.ownerKey(), erasedRemoved, now);

        new DocumentLibraryReaper(store(), DocumentSettings.none(), null, Clock.fixed(now, ZoneOffset.UTC)).reap();
        index.deliverDeletions(rootDeletions());
        assertEquals(Set.of(inGrace, erased, erasedRemoved), index.documents(), "retention and the purge took theirs");

        new LibraryDocumentsGdprParticipant(store()).erase(ERASED_USER);
        index.deliverDeletions(rootDeletions());
        assertEquals(Set.of(inGrace), index.documents(), "the erasure took the user's; a document in its grace period keeps its chunks");
    }

    @Test
    default void theIndexChunksOfAPreviousOwnerGoWhenADocumentMovesIntoATeam() throws Exception {
        String saved = upload(ORIGIN, "saved, then moved").storageRef();
        String added = upload(ORIGIN, "added to the team").storageRef();
        DocumentIndexChunks index = new DocumentIndexChunks();
        index.add(added, ORIGIN);
        promote(saved, "saved");
        index.add(saved, LIB_KEY);
        assertEquals(1, index.search(saved, LIB_KEY));
        assertEquals(1, index.search(added, ORIGIN));

        store().moveOwner(saved, LIB_KEY, new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, null));
        store().promote(added, ORIGIN, new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, LIB_USER),
                new LibraryMeta("Added", "added", null, null, "admin-1", LIB_USER));
        index.deliverOwnerChanges(ownerChanges());

        assertEquals(0, index.search(saved, LIB_KEY), "the previous owner's search finds nothing");
        assertEquals(0, index.search(added, ORIGIN));
        assertTrue(index.documents().isEmpty(), "and nothing is left under any owner");
        for (String root : List.of(saved, added)) {
            assertEquals(LIB_TEAM_KEY, store().ownerOf(root, ORIGIN).ownerKey(), "what a search is keyed by from now on");
        }
    }

    @Test
    default void aRemovedDocumentHasNoOwnerASearchCouldUseUntilItIsRestored() throws Exception {
        String root = upload(ORIGIN, "removed").storageRef();
        promote(root, "removed");
        store().softRemove(LIB_KEY, root, Instant.now());

        // Semantic search asks for the owner first and stops without it.
        assertThrows(AttachmentNotFoundException.class, () -> store().ownerOf(root, ORIGIN));
        assertTrue(rootDeletions().isEmpty(), "a removal deletes no chunks");

        store().restore(LIB_KEY, root);
        assertEquals(LIB_KEY, store().ownerOf(root, ORIGIN).ownerKey());
    }

    /**
     * A document's summaries are derived files of it and its summary jobs are keyed
     * by its root, so each way a team library deletes a document on its own has to
     * take both: a contributor's erasure under {@code delete}, team retention and
     * an orphaned team.
     */
    @Test
    default void theSummariesAndSummaryJobsOfATeamDocumentGoWithEveryWayItsLibraryDeletesIt() throws Exception {
        TeamSpace contributed = TeamSpace.parse("engineering").orElseThrow();
        TeamSpace retained = TeamSpace.parse("sales").orElseThrow();
        TeamSpace orphaned = TeamSpace.parse("support").orElseThrow();
        Instant now = Instant.now();
        InMemoryDocumentJobStore jobs = new InMemoryDocumentJobStore();
        Map<TeamSpace, String> roots = new LinkedHashMap<>();
        for (TeamSpace team : List.of(contributed, retained, orphaned)) {
            String contributor = team == contributed ? ERASED_USER : LIB_USER;
            String root = store().store(text(team.path()), "text/plain", "report.txt", ORIGIN, "default", contributor).storageRef();
            new SummaryRequest(SummaryRequest.VERSION, "llm", "agent-1", "AUTO", 1, 100, 1, 10, 100, 2, 2, 1, 1.0, "focus", List.of())
                    .store(store(), root, ORIGIN);
            store().storeDerived(text("a summary of " + team.path()), "text/plain", "summary.txt",
                    Derivation.of(root, Derivation.Kind.SUMMARY, "u1"), ORIGIN);
            store().promote(root, ORIGIN, new OwnerRef(OwnerScope.TEAM, team.ownerKey(), contributor), meta("report"));
            jobs.create(DocumentJob.queued(OwnerScope.TEAM, team.ownerKey(), root, List.of(DocumentJob.Stage.SUMMARY), "cfg",
                    DocumentJob.ActingAs.NOBODY, null, now));
            assertEquals(2, lineageRows(root), "the summary request and the summary");
            roots.put(team, root);
        }
        var register = new InMemoryTeamLibrarySettingsStore();
        roots.keySet().forEach(team -> register.note(team.ownerKey(), team.spaceId()));
        var settings = new TeamLibrarySettingsService(() -> register, () -> true, () -> new TeamLibraryLimits(500, 0, 365, false, 1));
        DocumentLibraryAudit audit = mock(DocumentLibraryAudit.class);

        var cleanup = new AtomicReference<TeamDocumentCleanup>();
        ErasureGuard guard = TestErasureGuards.withoutWritersButCleanup(cleanup::get);
        cleanup.set(new TeamDocumentCleanup(this::store, () -> jobs, () -> guard));
        new TeamContributionsGdprParticipant(this::store, settings, audit, id -> "gdpr-erased:k1:abc",
                () -> Optional.of(ContributorErasure.DELETE), cleanup.get()).erase(ERASED_USER);
        jobs.deliverDeletions(rootDeletions());
        assertTrue(store().getLibraryEntry(contributed.ownerKey(), roots.get(contributed)).isEmpty(), "contributor erasure");
        assertEquals(0, lineageRows(roots.get(contributed)), "contributor erasure");
        assertTrue(jobs.findByRoot(roots.get(contributed), 10).isEmpty(), "contributor erasure");
        assertEquals(2, lineageRows(roots.get(retained)));
        assertEquals(1, jobs.findByRoot(roots.get(retained), 10).size());

        TeamSpaceLookup spaces = mock(TeamSpaceLookup.class);
        when(spaces.lookup(anyString())).thenReturn(TeamSpaceLookup.State.EXISTS);
        when(spaces.lookup(orphaned.spaceId())).thenReturn(TeamSpaceLookup.State.GONE);
        setLastAccessed(roots.get(retained), now.minus(Duration.ofDays(366)));
        // After every document went into its library, as the grace period counts it.
        var reaper = new DocumentLibraryReaper(store(), DocumentSettings.none(), new SimpleMeterRegistry(),
                Clock.fixed(Instant.now().plusSeconds(60), ZoneOffset.UTC))
                .withTeams(new TeamLibraryReaper(settings, spaces, audit, new SimpleMeterRegistry(), () -> 0));
        // The first pass marks the gone team, the next one deletes its documents.
        reaper.reap();
        reaper.reap();
        jobs.deliverDeletions(rootDeletions());
        for (TeamSpace team : List.of(retained, orphaned)) {
            assertTrue(store().getLibraryEntry(team.ownerKey(), roots.get(team)).isEmpty(), "reaper: " + team.path());
            assertEquals(0, lineageRows(roots.get(team)), "reaper: " + team.path());
            assertTrue(jobs.findByRoot(roots.get(team), 10).isEmpty(), "reaper: " + team.path());
        }
    }

    @Test
    default void theReaperDeletesOnlyWhatIsDueAndIsIdempotent() throws Exception {
        setLibraryLimits(new LibraryStoreSupport.Limits(50, 0, 30, 1000));
        Instant now = Instant.now();
        String expired = upload(ORIGIN, "expired").storageRef();
        String fresh = upload(ORIGIN, "fresh").storageRef();
        String purged = upload(ORIGIN, "purged").storageRef();
        String inGrace = upload(ORIGIN, "in grace").storageRef();
        String othersExpired = upload(LIB_OTHER, "another user's expired").storageRef();
        textView(expired, "u1", "its view", ORIGIN);
        promote(expired, "expired");
        promote(fresh, "fresh");
        promote(purged, "purged");
        promote(inGrace, "in-grace");
        store().promote(othersExpired, LIB_OTHER, libraryOf(ERASED_USER), meta("others"));
        for (String ref : List.of(expired, othersExpired)) {
            setLastAccessed(ref, now.minus(Duration.ofDays(31)));
        }
        setLastAccessed(purged, now.minus(Duration.ofDays(31)));
        store().softRemove(LIB_KEY, purged, now.minus(Duration.ofDays(31)));
        store().softRemove(LIB_KEY, inGrace, now.minus(Duration.ofDays(29)));

        var reaper = new DocumentLibraryReaper(store(), DocumentSettings.none(), null, Clock.fixed(now, ZoneOffset.UTC));
        DocumentLibraryReaper.Result result = reaper.reap();

        assertEquals(2, result.expired(), "both users' expired documents, each under its own owner key");
        assertEquals(1, result.purged(), "removed longer than the grace period ago, although its retention also ran out");
        assertEquals(0, result.failed());
        assertEquals(List.of(fresh), refs(store().listByOwner(LIB_KEY, null, false, 0, 10)));
        assertEquals(List.of(inGrace), refs(store().removedBefore(now, 0, 10)), "still restorable");
        assertTrue(store().listByOwner(libraryOf(ERASED_USER).ownerKey(), null, true, 0, 10).isEmpty());
        assertEquals(0, lineageRows(expired), "with its views");
        assertEquals(3, rootDeletions().size(), "each deletion is announced");

        assertTrue(reaper.reap().isEmpty(), "a second pass finds nothing");
    }

    @Test
    default void aNameIsLookedUpWithinTheLibraryTheAgentSees() throws Exception {
        String scoped = upload(ORIGIN, "one agent's").storageRef();
        String shared = upload(ORIGIN, "all agents'").storageRef();
        String removed = upload(ORIGIN, "removed").storageRef();
        store().promote(scoped, ORIGIN, LIB_MINE, new LibraryMeta("Scoped", "scoped", "agent-1", null));
        store().promote(shared, ORIGIN, LIB_MINE, new LibraryMeta("Shared", "shared", null, null));
        store().promote(removed, ORIGIN, LIB_MINE, new LibraryMeta("Removed", "removed", null, null));
        store().softRemove(LIB_MINE.ownerKey(), removed, Instant.now());
        String mine = LIB_MINE.ownerKey();

        assertEquals(store().getLibraryEntry(mine, scoped), store().libraryEntryBySlug(mine, "agent-1", "scoped"));
        assertEquals(shared, store().libraryEntryBySlug(mine, "agent-1", "shared").orElseThrow().storageRef());
        assertEquals(scoped, store().libraryEntryBySlug(mine, null, "scoped").orElseThrow().storageRef());
        assertTrue(store().libraryEntryBySlug(mine, "agent-2", "scoped").isEmpty(), "another agent's");
        assertTrue(store().libraryEntryBySlug(mine, null, "removed").isEmpty(), "removed");
        assertTrue(store().libraryEntryBySlug(mine, null, "Scoped").isEmpty(), "compared exactly");
        assertTrue(store().libraryEntryBySlug(mine + "x", null, "shared").isEmpty(), "another library");
        assertTrue(store().libraryEntryBySlug(null, null, "shared").isEmpty());
        assertTrue(store().libraryEntryBySlug(mine, null, null).isEmpty());
    }
}
