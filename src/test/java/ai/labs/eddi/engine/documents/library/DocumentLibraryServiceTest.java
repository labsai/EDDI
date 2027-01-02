/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.LibraryRefusal;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Reason;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Scope;
import ai.labs.eddi.engine.documents.library.LibraryIdentity.LibraryUser;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.engine.security.spaces.SpaceTenants;
import ai.labs.eddi.engine.security.spaces.Subjects;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import org.junit.jupiter.api.function.Executable;
import java.text.Normalizer.Form;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-5a.2: the library service — identity, names, save, list, open and soft
 * removal — against the in-memory store's library.
 */
@DisplayName("DocumentLibraryService")
class DocumentLibraryServiceTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String CONV_2 = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String REPORT = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String MINUTES = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";
    private static final String OTHER_AGENT = "6560a1b2c3d4e5f6a7b8ca02";

    // Numeric, not unicode escapes: the formatter would decode those into invisible
    // characters.
    private static final char RIGHT_TO_LEFT_OVERRIDE = (char) 0x202E;
    private static final char NUL = (char) 0;
    private static final char ZERO_WIDTH_SPACE = (char) 0x200B;

    private InMemoryAttachmentStore store;
    private SimpleMeterRegistry meters;
    private DocumentLibraryService service;
    private LibraryUser alice;

    @BeforeEach
    void setUp() {
        store = spy(new InMemoryAttachmentStore().put(REPORT, "annual-report.pdf", "application/pdf", 1200, CONV).put(MINUTES,
                "minutes.txt", "text/plain", 40, CONV));
        meters = new SimpleMeterRegistry();
        service = new DocumentLibraryService(store, meters);
        alice = LibraryIdentity.of("alice", Provenance.VERIFIED, false).orElseThrow();
    }

    private Caller caller(String agent, String conversation) {
        return new Caller(alice, agent, conversation);
    }

    private double refused(Reason reason) {
        var counter = meters.find(DocumentLibraryService.METER_REFUSED).tag("reason", reason.tag()).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("a conversation whose stored mark says an A2A peer reached it saves nothing, whatever the turn's memory says")
    void storedPeerMarkRefusesTheSave() throws Exception {
        var conversations = mock(IConversationMemoryStore.class);
        when(conversations.isA2aPeer(CONV)).thenReturn(true);
        service.useConversationStore(conversations);

        var refusal = assertThrows(DocumentLibraryService.LibraryRefusal.class,
                () -> service.save(caller(AGENT, CONV), REPORT, Set.of(), null, null, "annual-report.pdf"));

        assertTrue(refusal.getMessage().contains("A2A peer"), refusal.getMessage());
        verify(store, never()).promote(anyString(), anyString(), any(), any());
    }

    @Test
    @DisplayName("a mark stored after the turn started refuses listing, opening and removing too")
    void storedPeerMarkRefusesTheReads() {
        var conversations = mock(IConversationMemoryStore.class);
        when(conversations.isA2aPeer(CONV)).thenReturn(true);
        service.useConversationStore(conversations);

        for (Executable read : List.<Executable>of(() -> service.list(caller(AGENT, CONV), null, null, 10),
                () -> service.open(caller(AGENT, CONV), "mine/annual-report", Set.of()),
                () -> service.remove(caller(AGENT, CONV), "mine/annual-report"))) {
            var refusal = assertThrows(DocumentLibraryService.LibraryRefusal.class, read);
            assertTrue(refusal.getMessage().contains("A2A peer"), refusal.getMessage());
        }
        verify(store, never()).listByOwner(anyString(), any(), anyBoolean(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("a mark that cannot be read saves nothing")
    void unreadablePeerMarkRefusesTheSave() {
        var conversations = mock(IConversationMemoryStore.class);
        when(conversations.isA2aPeer(CONV)).thenThrow(new IllegalStateException("down"));
        service.useConversationStore(conversations);

        assertThrows(DocumentLibraryService.LibraryRefusal.class,
                () -> service.save(caller(AGENT, CONV), REPORT, Set.of(), null, null, "annual-report.pdf"));
    }

    @Nested
    @DisplayName("identity (I2)")
    class Identity {

        @Test
        @DisplayName("verified with a user id: the owner key is the personal space's tenant, as erasure computes it")
        void verified() {
            LibraryUser user = LibraryIdentity.of("alice", Provenance.VERIFIED, false).orElseThrow();
            assertEquals(SpaceTenants.tenantFor(Subjects.personalSpace("alice")), user.ownerKey());
            assertEquals(OwnerScope.USER, user.owner().scope());
            assertEquals("alice", user.owner().ownerUserId());
        }

        @Test
        @DisplayName("self-asserted or unknown provenance: no library, unless the operator allows self-asserted ids")
        void selfAsserted() {
            assertTrue(LibraryIdentity.of("alice", Provenance.SELF_ASSERTED, false).isEmpty());
            assertTrue(LibraryIdentity.of("alice", null, false).isEmpty());
            assertTrue(LibraryIdentity.of("alice", Provenance.SELF_ASSERTED, true).isPresent());
        }

        @Test
        @DisplayName("a blank user id never has a library, whatever the setting")
        void blankUser() {
            assertTrue(LibraryIdentity.of(" ", Provenance.VERIFIED, true).isEmpty());
            assertTrue(LibraryIdentity.of(null, Provenance.VERIFIED, true).isEmpty());
        }

        @Test
        @DisplayName("read from the conversation's memory")
        void fromMemory() {
            var memory = new ConversationMemory(CONV, AGENT, 1, "alice");
            assertTrue(LibraryIdentity.verifiedUser(memory, false).isEmpty(), "a memory without provenance is not verified");
            memory.setResolutionProvenance(Provenance.VERIFIED);
            assertEquals(Optional.of(alice), LibraryIdentity.verifiedUser(memory, false));
        }
    }

    @Nested
    @DisplayName("qualified names")
    class Names {

        @Test
        @DisplayName("mine/<slug> and team:<path>/<slug> parse and format; unqualified and malformed names do not parse")
        void parse() {
            assertEquals(Optional.of(QualifiedName.mine("annual-report")), QualifiedName.parse(" Mine/Annual-Report "));
            QualifiedName team = QualifiedName.parse("team:finance/emea/budget").orElseThrow();
            assertEquals(QualifiedName.Kind.TEAM, team.kind());
            assertEquals("finance/emea", team.team());
            assertEquals("team:finance/emea/budget", team.format());
            assertEquals(Optional.empty(), QualifiedName.parse("annual-report"));
            assertEquals(Optional.empty(), QualifiedName.parse("mine/"));
            assertEquals(Optional.empty(), QualifiedName.parse("mine/a b"));
            assertEquals(Optional.empty(), QualifiedName.parse("team:budget"));
            assertTrue(QualifiedName.isQualified("mine/a b"));
            assertFalse(QualifiedName.isQualified("report"));
        }

        @Test
        @DisplayName("a slug is folded from the title, capped, and never empty")
        void slugs() {
            assertEquals("annual-report-2025", QualifiedName.slugOf("  Annual Report: 2025!  "));
            assertEquals("resume-final", QualifiedName.slugOf("Résumé (final)"));
            assertEquals(QualifiedName.FALLBACK_SLUG, QualifiedName.slugOf("年度報告"));
            assertEquals(QualifiedName.FALLBACK_SLUG, QualifiedName.slugOf("---"));
            assertEquals(LibraryMeta.MAX_SLUG_CHARS, QualifiedName.slugOf("a".repeat(500)).length());
            assertFalse(QualifiedName.slugOf("a".repeat(79) + " b").endsWith("-"));
        }

        @Test
        @DisplayName("titles lose control and format characters and are capped")
        void titles() {
            assertEquals("Q3 report", DocumentLibraryService.sanitizeTitle("Q3\n\treport" + RIGHT_TO_LEFT_OVERRIDE + NUL));
            assertEquals(LibraryMeta.MAX_TITLE_CHARS, DocumentLibraryService.sanitizeTitle("x".repeat(1000)).length());
            assertEquals("", DocumentLibraryService.sanitizeTitle(ZERO_WIDTH_SPACE + " \n"));
        }
    }

    @Nested
    @DisplayName("scopes")
    class Scopes {

        private EffectiveDocumentsConfig.Library library(List<String> scopes) {
            return new EffectiveDocumentsConfig.Library(true, EffectiveDocumentsConfig.Promote.TOOL, scopes, List.of(), true, 5, null);
        }

        @Test
        @DisplayName("offered = the agent's scopes ∩ the deployment's, without team")
        void offered() {
            assertEquals(Set.of(Scope.SELF, Scope.GLOBAL),
                    DocumentLibraryService.offeredScopes(library(List.of("self", "global", "team")), List.of("self", "global", "team")));
            assertEquals(Set.of(Scope.SELF), DocumentLibraryService.offeredScopes(library(List.of("self", "global")), List.of("self")));
            assertEquals(Set.of(), DocumentLibraryService.offeredScopes(library(List.of("global")), List.of("self", "team")));
        }
    }

    @Nested
    @DisplayName("save")
    class Save {

        @Test
        @DisplayName("moves the file into the user's library under a slug from the file name, for this agent, and counts it")
        void savesSelf() throws Exception {
            LibraryEntry saved = service.save(caller(AGENT, CONV), REPORT, Set.of(), null, null, "annual-report.pdf");

            assertEquals("annual-report", saved.slug());
            assertEquals("annual-report.pdf", saved.title());
            assertEquals(alice.ownerKey(), saved.ownerKey());
            assertEquals(AGENT, saved.agentScope());
            assertNull(saved.retentionDays());
            assertTrue(store.isGranted(REPORT, CONV), "the saving conversation keeps a grant");
            assertEquals(1.0, meters.find(DocumentLibraryService.METER_DOCUMENTS).tag("scope", "self").counter().count());
        }

        @Test
        @DisplayName("WP-5a.4: the retention the agent's settings give is stored on the document")
        void savesRetention() throws Exception {
            LibraryEntry saved = service.save(caller(AGENT, CONV), REPORT, Set.of(), null, null, "annual-report.pdf", true, null, 7);
            assertEquals(7, saved.retentionDays());
            assertEquals(7, store.getLibraryEntry(alice.ownerKey(), REPORT).orElseThrow().retentionDays());
            LibraryEntry unlimited = service.save(caller(AGENT, CONV), MINUTES, Set.of(), null, null, "minutes.txt", true, null, 0);
            assertEquals(0, unlimited.retentionDays());
        }

        @Test
        @DisplayName("global scope has no agent; a given title is kept and slugged, collisions get a suffix")
        void savesGlobalWithTitle() throws Exception {
            LibraryEntry first = service.save(caller(AGENT, CONV), REPORT, Set.of(), Scope.GLOBAL, "Board pack", "annual-report.pdf");
            LibraryEntry second = service.save(caller(AGENT, CONV), MINUTES, Set.of(), Scope.GLOBAL, "Board  pack", "minutes.txt");

            assertNull(first.agentScope());
            assertEquals("Board pack", first.title());
            assertEquals("board-pack", first.slug());
            assertEquals("board-pack-2", second.slug());
        }

        @Test
        @DisplayName("a withheld root is refused before the store is asked (I3b)")
        void withheld() throws Exception {
            var e = assertThrows(LibraryRefusal.class,
                    () -> service.save(caller(AGENT, CONV), REPORT, Set.of(REPORT), null, null, "annual-report.pdf"));
            assertEquals(Reason.WITHHELD, e.reason());
            verify(store, never()).promote(any(), any(), any(), any());
            assertEquals(1.0, refused(Reason.WITHHELD));
        }

        @Test
        @DisplayName("the withheld set is required")
        void withheldRequired() {
            assertThrows(IllegalArgumentException.class, () -> service.save(caller(AGENT, CONV), REPORT, null, null, null, "x"));
        }

        @Test
        @DisplayName("another conversation's file, or one already in the library, is not the caller's to save")
        void notOwned() throws Exception {
            var e = assertThrows(LibraryRefusal.class, () -> service.save(caller(AGENT, CONV_2), REPORT, Set.of(), null, null, "x.pdf"));
            assertEquals(Reason.NOT_OWNED, e.reason());
            service.save(caller(AGENT, CONV), REPORT, Set.of(), null, null, "annual-report.pdf");
            var again = assertThrows(LibraryRefusal.class, () -> service.save(caller(AGENT, CONV), REPORT, Set.of(), null, null, "x"));
            assertEquals(Reason.NOT_OWNED, again.reason());
        }

        @Test
        @DisplayName("a full library refuses with the store's numbers")
        void full() {
            store.libraryMaxDocuments(1);
            assertDoesNotThrow(() -> service.save(caller(AGENT, CONV), REPORT, Set.of(), null, null, "annual-report.pdf"));
            var e = assertThrows(LibraryRefusal.class, () -> service.save(caller(AGENT, CONV), MINUTES, Set.of(), null, null, "m"));
            assertEquals(Reason.LIBRARY_FULL, e.reason());
            assertEquals("The library is full: 1 of 1 documents. A removed document counts until it is purged, after the grace period.",
                    e.getMessage());
        }

        @Test
        @DisplayName("a store failure is a neutral refusal, never an exception")
        void storeFailure() throws Exception {
            IAttachmentStore failing = mock(IAttachmentStore.class);
            when(failing.promote(anyString(), anyString(), any(), any())).thenThrow(new AttachmentStoreException("db down"));
            var e = assertThrows(LibraryRefusal.class, () -> new DocumentLibraryService(failing, meters).save(caller(AGENT, CONV), REPORT,
                    Set.of(), null, null, "a.pdf"));
            assertEquals(Reason.UNAVAILABLE, e.reason());
            assertFalse(e.getMessage().contains("db down"));
        }
    }

    @Nested
    @DisplayName("names resolve within what this agent sees")
    class Resolve {

        @BeforeEach
        void saveTwo() throws Exception {
            service.save(caller(AGENT, CONV), REPORT, Set.of(), Scope.GLOBAL, "Annual report", "annual-report.pdf");
            service.save(caller(AGENT, CONV), MINUTES, Set.of(), Scope.SELF, "Minutes", "minutes.txt");
        }

        @Test
        @DisplayName("by qualified name, slug, title or file name")
        void forms() throws Exception {
            for (String name : List.of("mine/annual-report", "annual-report", "ANNUAL REPORT", "annual-report.pdf")) {
                assertEquals(REPORT, service.resolve(caller(AGENT, CONV), name).storageRef(), name);
            }
        }

        @Test
        @DisplayName("a title or file name is found whichever way Unicode writes it")
        void otherUnicodeSpelling() throws Exception {
            String composed = "Prüfbericht é";
            String decomposed = Normalizer.normalize(composed, Form.NFD);
            store.put("6560a1b2c3d4e5f6a7b8c9d4", decomposed + ".pdf", "application/pdf", 10, CONV);
            service.save(caller(AGENT, CONV), "6560a1b2c3d4e5f6a7b8c9d4", Set.of(), Scope.GLOBAL, decomposed, decomposed + ".pdf");
            for (String name : List.of(composed, decomposed, composed.toUpperCase(Locale.ROOT), composed + ".pdf")) {
                assertEquals("6560a1b2c3d4e5f6a7b8c9d4", service.resolve(caller(AGENT, CONV), name).storageRef(), name);
                assertEquals(1, service.list(caller(AGENT, CONV), name, null, 10).matched(), name);
            }
        }

        @Test
        @DisplayName("two titles that differ only in how the accent is written, or in case: the one typed is found, a third spelling is ambiguous")
        void exactTitleFirst() throws Exception {
            String composed = "Pr\u00fcfplan";
            String decomposed = Normalizer.normalize(composed, Form.NFD);
            String upper = composed.toUpperCase(Locale.ROOT);
            List<Map.Entry<String, String>> refs = List.of(Map.entry(composed, "6560a1b2c3d4e5f6a7b8c9d4"),
                    Map.entry(decomposed, "6560a1b2c3d4e5f6a7b8c9d5"), Map.entry(upper, "6560a1b2c3d4e5f6a7b8c9d6"));
            for (var entry : refs) {
                store.put(entry.getValue(), entry.getValue() + ".pdf", "application/pdf", 10, CONV);
                service.save(caller(AGENT, CONV), entry.getValue(), Set.of(), Scope.GLOBAL, entry.getKey(), "slug" + entry.getValue());
            }
            for (var entry : refs) {
                assertEquals(entry.getValue(), service.resolve(caller(AGENT, CONV), entry.getKey()).storageRef(), entry.getKey());
            }
            var e = assertThrows(LibraryRefusal.class, () -> service.resolve(caller(AGENT, CONV), composed.toLowerCase(Locale.ROOT)));
            assertEquals(Reason.AMBIGUOUS, e.reason());
        }

        @Test
        @DisplayName("the same in a team's library")
        void exactTeamTitleFirst() throws Exception {
            TeamSpace team = TeamSpace.parse("team:engineering").orElseThrow();
            String composed = "Pr\u00fcfplan";
            List<Map.Entry<String, String>> refs = List.of(Map.entry(composed, "6560a1b2c3d4e5f6a7b8c9d4"),
                    Map.entry(Normalizer.normalize(composed, Form.NFD), "6560a1b2c3d4e5f6a7b8c9d5"),
                    Map.entry(composed.toUpperCase(Locale.ROOT), "6560a1b2c3d4e5f6a7b8c9d6"));
            for (var entry : refs) {
                store.put(entry.getValue(), entry.getValue() + ".pdf", "application/pdf", 10, CONV);
                store.promote(entry.getValue(), CONV, new OwnerRef(OwnerScope.TEAM, team.ownerKey(), "alice"),
                        new LibraryMeta(entry.getKey(), "slug-" + entry.getValue(), null, null));
            }
            for (var entry : refs) {
                assertEquals(entry.getValue(), service.resolveTeam(caller(AGENT, CONV), team, entry.getKey()).storageRef(), entry.getKey());
            }
            var e = assertThrows(LibraryRefusal.class, () -> service.resolveTeam(caller(AGENT, CONV), team, composed.toLowerCase(Locale.ROOT)));
            assertEquals(Reason.AMBIGUOUS, e.reason());
        }

        @Test
        @DisplayName("another agent sees global documents, not this agent's own")
        void otherAgent() throws Exception {
            assertEquals(REPORT, service.resolve(caller(OTHER_AGENT, CONV_2), "mine/annual-report").storageRef());
            var e = assertThrows(LibraryRefusal.class, () -> service.resolve(caller(OTHER_AGENT, CONV_2), "mine/minutes"));
            assertEquals(Reason.NOT_FOUND, e.reason());
            assertEquals(List.of(REPORT),
                    service.list(caller(OTHER_AGENT, CONV_2), null, null, 50).entries().stream().map(LibraryEntry::storageRef).toList());
            verify(store, never()).listByOwner(anyString(), isNull(), anyBoolean(), anyInt(), anyInt());
        }

        @Test
        @DisplayName("an unqualified name that matches two documents is refused with both qualified names")
        void ambiguous() throws Exception {
            store.put("6560a1b2c3d4e5f6a7b8c9d4", "Annual report", "application/pdf", 10, CONV);
            service.save(caller(AGENT, CONV), "6560a1b2c3d4e5f6a7b8c9d4", Set.of(), Scope.GLOBAL, "Annual report", "x");

            var e = assertThrows(LibraryRefusal.class, () -> service.resolve(caller(AGENT, CONV), "annual report"));
            assertEquals(Reason.AMBIGUOUS, e.reason());
            assertEquals(Set.of("mine/annual-report", "mine/annual-report-2"), Set.copyOf(e.candidates()));
            assertEquals(REPORT, service.resolve(caller(AGENT, CONV), "mine/annual-report").storageRef());
        }

        @Test
        @DisplayName("team names are not available yet; unknown and malformed names are not found")
        void notFound() {
            for (String name : List.of("team:finance/annual-report", "mine/nothing", "nothing", "mine/a b", "  ")) {
                var e = assertThrows(LibraryRefusal.class, () -> service.resolve(caller(AGENT, CONV), name), name);
                assertEquals(Reason.NOT_FOUND, e.reason(), name);
            }
        }

        @Test
        @DisplayName("a soft-removed document is not found, by any name")
        void removed() throws Exception {
            service.remove(caller(AGENT, CONV), "mine/annual-report");
            assertThrows(LibraryRefusal.class, () -> service.resolve(caller(AGENT, CONV), "mine/annual-report"));
            assertThrows(LibraryRefusal.class, () -> service.remove(caller(AGENT, CONV), "mine/annual-report"));
        }

        @Test
        @DisplayName("a listing filters by query and scope")
        void listing() throws Exception {
            assertEquals(2, service.list(caller(AGENT, CONV), null, null, 50).matched());
            assertEquals(List.of(MINUTES), service.list(caller(AGENT, CONV), "MINU", null, 50).entries().stream()
                    .map(LibraryEntry::storageRef).toList());
            assertEquals(List.of(REPORT), service.list(caller(AGENT, CONV), null, Scope.GLOBAL, 50).entries().stream()
                    .map(LibraryEntry::storageRef).toList());
            var capped = service.list(caller(AGENT, CONV), null, null, 1);
            assertEquals(1, capped.entries().size());
            assertEquals(2, capped.matched());
        }
    }

    @Nested
    @DisplayName("open and remove")
    class OpenRemove {

        @BeforeEach
        void saveOne() throws Exception {
            service.save(caller(AGENT, CONV), REPORT, Set.of(), Scope.GLOBAL, null, "annual-report.pdf");
        }

        @Test
        @DisplayName("open grants the acting conversation and records the access")
        void open() throws Exception {
            LibraryEntry entry = service.open(caller(AGENT, CONV_2), "mine/annual-report", Set.of());
            assertEquals(REPORT, entry.storageRef());
            assertTrue(store.isGranted(REPORT, CONV_2));
            verify(store).touchAccess(REPORT);
        }

        @Test
        @DisplayName("open refuses a root withheld in the acting conversation, without granting")
        void openWithheld() throws Exception {
            var e = assertThrows(LibraryRefusal.class, () -> service.open(caller(AGENT, CONV_2), "mine/annual-report", Set.of(REPORT)));
            assertEquals(Reason.WITHHELD, e.reason());
            assertFalse(store.isGranted(REPORT, CONV_2));
            verify(store, never()).grantAccessIfOwnedBy(anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("remove is soft: hidden, restorable, never deleted")
        void removeIsSoft() throws Exception {
            service.remove(caller(AGENT, CONV), "mine/annual-report");
            LibraryEntry hidden = store.libraryEntries().get(REPORT);
            assertTrue(hidden.removed());
            verify(store, never()).deleteLibraryDocument(any(), any());
            verify(store, never()).deleteByOwner(any());
            assertTrue(store.restore(alice.ownerKey(), REPORT));
        }
    }

    @Nested
    @DisplayName("a large document whose reading has not finished")
    class StillReading {

        private final DocumentProcessing processing = mock(DocumentProcessing.class);
        private final TeamSpace team = TeamSpace.parse("team:sales").orElseThrow();

        @BeforeEach
        void large() {
            when(processing.available()).thenReturn(true);
            service.withProcessing(processing, 1000);
        }

        private Status at(Phase phase) {
            return new Status(phase, 3, 10, List.of(), phase.label() + ": 3 of 10 pages read.");
        }

        private LibraryRefusal refusedSave() {
            return assertThrows(LibraryRefusal.class, () -> service.save(caller(AGENT, CONV), REPORT, Set.of(), null, null, "annual-report.pdf"));
        }

        @Test
        @DisplayName("is not moved into a personal or a team library, and the answer says why")
        void refusedWhileReading() throws Exception {
            for (Phase phase : List.of(Phase.QUEUED, Phase.RUNNING)) {
                when(processing.status(REPORT)).thenReturn(at(phase));

                LibraryRefusal personal = refusedSave();
                LibraryRefusal shared = assertThrows(LibraryRefusal.class,
                        () -> service.saveToTeam(caller(AGENT, CONV), team, REPORT, Set.of(), null, "annual-report.pdf", null, Surface.REST));

                for (LibraryRefusal refusal : List.of(personal, shared)) {
                    assertEquals(Reason.STILL_READING, refusal.reason());
                    assertTrue(refusal.getMessage().contains("still being read"), refusal.getMessage());
                    assertTrue(refusal.getMessage().contains("3 of 10 pages read"), refusal.getMessage());
                }
            }
            verify(processing, never()).request(any(), any(), any());
            verify(store, never()).promote(anyString(), anyString(), any(), any());
            assertEquals(4, refused(Reason.STILL_READING));
        }

        @Test
        @DisplayName("nobody asked for its reading yet: the save asks for it, and waits")
        void startsTheReading() {
            when(processing.status(REPORT)).thenReturn(at(Phase.NOT_STARTED));
            when(processing.request(REPORT, CONV, "alice")).thenReturn(at(Phase.QUEUED));
            assertEquals(Reason.STILL_READING, refusedSave().reason());

            when(processing.request(REPORT, CONV, "alice")).thenReturn(at(Phase.UNAVAILABLE));
            LibraryRefusal refusal = refusedSave();
            assertEquals(Reason.STILL_READING, refusal.reason());
            assertTrue(refusal.getMessage().contains("has not been read yet"), refusal.getMessage());
        }

        @Test
        @DisplayName("a user whose data may not be processed is told that, not to try again")
        void restrictedUser() throws Exception {
            when(processing.status(REPORT)).thenReturn(at(Phase.NOT_STARTED));
            when(processing.request(REPORT, CONV, "alice")).thenReturn(at(Phase.UNAVAILABLE));
            when(processing.restricted("alice")).thenReturn(true);

            LibraryRefusal refusal = refusedSave();

            assertEquals(Reason.PROCESSING_RESTRICTED, refusal.reason());
            assertTrue(refusal.getMessage().contains("Art. 18"), refusal.getMessage());
            assertFalse(refusal.getMessage().contains("Try again later"), refusal.getMessage());
            verify(store, never()).promote(anyString(), anyString(), any(), any());
        }

        @Test
        @DisplayName("whether a file waits is told without starting its reading, and the save itself reports a file that cannot be checked")
        void waitsForReading() throws Exception {
            for (Phase phase : Phase.values()) {
                when(processing.status(REPORT)).thenReturn(at(phase));
                assertEquals(!phase.terminal(), service.waitsForReading(REPORT, caller(AGENT, CONV)), phase.name());
            }
            verify(processing, never()).request(any(), any(), any());
            doThrow(new AttachmentStoreException("down")).when(store).getMetadata(REPORT, CONV);
            assertFalse(service.waitsForReading(REPORT, caller(AGENT, CONV)));
        }

        @Test
        @DisplayName("once the reading ended, whatever came of it, the document is saved")
        void savedOnceEnded() throws Exception {
            for (Phase phase : List.of(Phase.READY, Phase.PARTIAL, Phase.FAILED, Phase.CANCELLED)) {
                setUp();
                service.withProcessing(processing, 1000);
                when(processing.status(REPORT)).thenReturn(at(phase));
                assertEquals("annual-report", service.save(caller(AGENT, CONV), REPORT, Set.of(), null, null, "annual-report.pdf").slug());
            }
        }

        @Test
        @DisplayName("a file read without a job, and a server without jobs, save as before; a saved file keeps its own refusal")
        void nothingToWaitFor() throws Exception {
            when(processing.status(any())).thenReturn(at(Phase.RUNNING));
            service.withProcessing(processing, 1200);
            service.save(caller(AGENT, CONV), REPORT, Set.of(), null, null, "annual-report.pdf");
            service.withProcessing(processing, 1000);
            assertEquals(Reason.NOT_OWNED, refusedSave().reason());

            setUp();
            when(processing.available()).thenReturn(false);
            service.withProcessing(processing, 1000);
            service.save(caller(AGENT, CONV), REPORT, Set.of(), null, null, "annual-report.pdf");
        }

        @Test
        @DisplayName("a file that cannot be checked is not moved")
        void uncheckable() throws Exception {
            doThrow(new AttachmentStoreException("down")).when(store).getMetadata(REPORT, CONV);
            assertEquals(Reason.UNAVAILABLE, refusedSave().reason());
            verify(store, never()).promote(anyString(), anyString(), any(), any());
        }
    }

    @Test
    @DisplayName("a document is found by its name however many were opened since; a title says when the search was cut")
    void namesBeyondTheScan() throws Exception {
        TeamSpace team = TeamSpace.parse("team:sales").orElseThrow();
        String teamRef = "fffffffffffffffffffffffe";
        store.put(teamRef, "plan.pdf", "application/pdf", 10, CONV);
        service.save(caller(AGENT, CONV), REPORT, Set.of(), null, "Annual report", "annual-report.pdf");
        service.saveToTeam(caller(AGENT, CONV), team, teamRef, Set.of(), "Sales plan", "plan.pdf", null, Surface.REST);
        // The scan reads the most recently opened: others fill it.
        List<LibraryEntry> others = IntStream.range(0, DocumentLibraryService.PAGE).mapToObj(i -> i).map(i -> other(i)).toList();
        doReturn(others).when(store).listByOwner(anyString(), any(), anyBoolean(), anyInt(), anyInt());

        Caller caller = caller(AGENT, CONV);
        assertEquals(REPORT, service.resolve(caller, "mine/annual-report").storageRef());
        assertEquals(REPORT, service.resolve(caller, "Annual-Report").storageRef());
        assertEquals(teamRef, service.resolveTeam(caller, team, "team:sales/sales-plan").storageRef());
        assertEquals(teamRef, service.resolveTeam(caller, team, "sales-plan").storageRef());

        for (Executable byTitle : List.<Executable>of(() -> service.resolve(caller, "Annual report"),
                () -> service.resolveTeam(caller, team, "Sales plan"))) {
            LibraryRefusal refusal = assertThrows(LibraryRefusal.class, byTitle);
            assertEquals(Reason.NOT_FOUND, refusal.reason());
            assertTrue(refusal.getMessage().contains("2000 most recently opened"), refusal.getMessage());
        }
        assertEquals(Reason.NOT_FOUND, assertThrows(LibraryRefusal.class,
                () -> service.resolve(caller(OTHER_AGENT, CONV), "mine/annual-report")).reason(), "saved for the other agent only");
    }

    private LibraryEntry other(int i) {
        Instant now = Instant.now();
        return new LibraryEntry("other-" + i, "Other " + i, "other-" + i, OwnerScope.USER, alice.ownerKey(), null, "alice", "o.pdf",
                "application/pdf",
                1, 1, now, now, null, null);
    }
}
