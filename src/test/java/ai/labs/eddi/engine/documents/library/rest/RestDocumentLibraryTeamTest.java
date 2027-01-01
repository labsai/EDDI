/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryLimits;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettings;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ALICES_DOC;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.CAROL_CONV;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.CAROL_FILE;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ENG;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ENG_DOC;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ENG_DOC_DAVE;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.SALES;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.SALES_DOC;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.code;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.status;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code /documentlibrary} with {@code team=} (WP-5b.1): the team listing and
 * its views, the one 404 for everyone outside, remove/restore/move by level,
 * and the administrators' settings. The actor × action matrix is in
 * {@code DocumentLibraryAuthorizationMatrixTest}.
 */
@DisplayName("REST /documentlibrary — team libraries")
class RestDocumentLibraryTeamTest {

    private TeamLibraryRestFixture f;

    @BeforeEach
    void setUp() throws Exception {
        f = new TeamLibraryRestFixture();
    }

    private static List<String> refs(LibraryDocumentPage page) {
        return page.items().stream().map(LibraryDocumentView::ref).toList();
    }

    @Nested
    @DisplayName("listing and reading")
    class Listing {

        @Test
        @DisplayName("a member lists their team's documents, team-qualified, and nothing of another team")
        void memberLists() {
            f.as("dave", "engineering");
            LibraryDocumentPage page = f.rest.listDocuments(null, null, null, null, null, "team:engineering");
            assertEquals(Set.of(ENG_DOC, ENG_DOC_DAVE), Set.copyOf(refs(page)));
            LibraryDocumentView handbook = page.items().stream().filter(v -> v.ref().equals(ENG_DOC)).findFirst().orElseThrow();
            assertEquals("team:engineering/handbook", handbook.name());
            assertEquals("team", handbook.scope());
            assertEquals("team:engineering", handbook.team());
            assertNull(handbook.agentId());
            assertNotNull(handbook.expiresAt(), "the reaper deletes it by then (WP-5b.3)");
        }

        @Test
        @DisplayName("any spelling of the team, and scope=team, list the same")
        void spellings() {
            f.as("dave", "/engineering");
            assertEquals(2, f.rest.listDocuments("team", null, null, null, null, "engineering").total());
            assertEquals(2, f.rest.listDocuments(null, null, null, null, null, "/engineering/").total());
            var wrong = assertThrows(WebApplicationException.class, () -> f.rest.listDocuments("self", null, null, null, null, "engineering"));
            assertEquals(400, wrong.getResponse().getStatus());
        }

        @Test
        @DisplayName("contributedBy is a display name for members, never a user id, and nothing for an administrator outside the team")
        void contributedBy() {
            f.as("dave", "engineering");
            assertEquals("Carol Writer", f.rest.readDocument(ENG_DOC, "engineering").contributedBy());
            assertNull(f.rest.readDocument(ENG_DOC_DAVE, "engineering").contributedBy(), "dave has no directory name: not his id");

            f.as("root");
            f.admin = true;
            assertNull(f.rest.readDocument(ENG_DOC, "engineering").contributedBy());
        }

        @Test
        @DisplayName("a query filters a team listing; paging is exact")
        void queryAndPaging() {
            f.as("carol", "engineering");
            assertEquals(List.of(ENG_DOC), refs(f.rest.listDocuments(null, "HANDBOOK", null, null, null, "engineering")));
            assertEquals(List.of(ENG_DOC), refs(f.rest.listDocuments(null, "team:engineering/handbook", null, null, null, "engineering")));
            LibraryDocumentPage first = f.rest.listDocuments(null, null, null, 0, 1, "engineering");
            assertEquals(1, first.items().size());
            assertEquals(2, first.total());
        }

        @Test
        @DisplayName("a member downloads a team document with the safe headers")
        void download() {
            f.as("dave", "engineering");
            Response response = f.rest.downloadDocument(ENG_DOC, null, "engineering");
            assertEquals(200, response.getStatus());
            assertTrue(String.valueOf(response.getHeaderString("Content-Disposition")).startsWith("attachment;"));
            assertEquals("nosniff", response.getHeaderString("X-Content-Type-Options"));
        }

        @Test
        @DisplayName("an unsatisfiable range delivers nothing and records no download")
        void unsatisfiableRangeIsNotADownload() {
            f.as("dave", "engineering");
            assertEquals(416, f.rest.downloadDocument(ENG_DOC, "bytes=999999999-", "engineering").getStatus());
            verify(f.ledger, never()).submit(any());
            assertEquals(206, f.rest.downloadDocument(ENG_DOC, "bytes=0-1", "engineering").getStatus());
            verify(f.ledger).submit(any());
        }

        @Test
        @DisplayName("a document whose bytes are gone records no download")
        void lostBytesAreNotADownload() throws Exception {
            f.as("dave", "engineering");
            IAttachmentStore broken = spy(f.store);
            doReturn(new InputStream() {
                @Override
                public int read() throws IOException {
                    throw new IOException("no chunk");
                }
            }).when(broken).openLibraryRange(any(), any(), anyLong(), anyLong());
            f.storeInUse = broken;

            assertEquals(503, status(() -> f.rest.downloadDocument(ENG_DOC, null, "engineering")));

            verify(f.ledger, never()).submit(any());
        }

        @Test
        @DisplayName("a document is found only under its own library: a team ref without team, a personal ref with one, another team's ref")
        void oneOwnerPerRequest() {
            f.as("alice", "engineering");
            assertEquals(404, status(() -> f.rest.readDocument(ENG_DOC, null)), "a team document is not in the personal library");
            assertEquals(404, status(() -> f.rest.readDocument(ALICES_DOC, "engineering")), "a personal document is not in the team's");
            assertEquals(404, status(() -> f.rest.readDocument(SALES_DOC, "engineering")), "named under the wrong team");
            assertEquals(ALICES_DOC, f.rest.readDocument(ALICES_DOC, null).ref(), "the personal path is unchanged");
        }

        @Test
        @DisplayName("scope=team without a team is refused, listing or adding")
        void scopeTeamNeedsATeam() {
            f.as("carol", "engineering");
            var noTeam = assertThrows(WebApplicationException.class, () -> f.rest.listDocuments("team", null, null, null, null, null));
            assertEquals("TEAM_REQUIRED", code(noTeam));
            var scoped = assertThrows(WebApplicationException.class,
                    () -> f.rest.addDocument(new AddLibraryDocumentRequest(CAROL_CONV, CAROL_FILE, "team", null, null)));
            assertEquals(400, scoped.getResponse().getStatus());
            assertEquals("TEAM_REQUIRED", code(scoped));
        }
    }

    @Nested
    @DisplayName("adding (WP-5b.2): the member's own request is the confirmation")
    class Adding {

        private Response add(String team) {
            return f.rest.addDocument(new AddLibraryDocumentRequest(CAROL_CONV, CAROL_FILE, null, "Style guide", team));
        }

        @Test
        @DisplayName("a verified member adds a file of their own conversation: 201, a team view, the team's quota, one ADDED record")
        void memberAdds() throws Exception {
            f.as("carol", "engineering");
            Response created = add("team:engineering");
            assertEquals(201, created.getStatus());
            assertTrue(created.getLocation().toString().endsWith(CAROL_FILE + "?team=team%3Aengineering"), created.getLocation().toString());
            LibraryDocumentView view = (LibraryDocumentView) created.getEntity();
            assertEquals("team:engineering/style-guide", view.name());
            var entry = f.store.getLibraryEntry(ENG.ownerKey(), CAROL_FILE).orElseThrow();
            assertEquals("carol", entry.contributedBy());
            assertNull(entry.approvedBy(), "a direct add needs no approval, so none is recorded");
            ArgumentCaptor<AuditEntry> audit = ArgumentCaptor.forClass(AuditEntry.class);
            verify(f.ledger).submit(audit.capture());
            assertEquals("team:engineering", f.settingsStore.record(ENG.ownerKey()).orElseThrow().spaceId(), "the library is noted with its team");
            assertEquals("TEAM_LIBRARY_ADDED", audit.getValue().input().get("action"));
            assertEquals("carol", audit.getValue().userId());
            assertEquals("rest", audit.getValue().output().get("surface"));
        }

        @Test
        @DisplayName("not a member — an administrator outside the team included — gets the one 404, and nothing moves")
        void nonMemberRefused() throws Exception {
            f.as("carol", "sales");
            assertEquals(404, status(() -> add("team:engineering")));
            f.as("carol", "sales");
            f.admin = true;
            assertEquals(404, status(() -> add("team:engineering")), "an administrator is not the member whose confirmation this is");
            assertTrue(f.store.getLibraryEntry(ENG.ownerKey(), CAROL_FILE).isEmpty());
            verify(f.ledger, never()).submit(any());
        }

        @Test
        @DisplayName("an agent's tool call holding the member's token adds nothing to a team: 403 AGENT_ORIGINATED, nothing stored, no record")
        void agentCallRefused() throws Exception {
            f.as("carol", "engineering");
            f.agentCall = true;
            var e = assertThrows(WebApplicationException.class, () -> add("team:engineering"));
            assertEquals(403, e.getResponse().getStatus());
            assertEquals("AGENT_ORIGINATED", code(e));
            assertTrue(f.store.getLibraryEntry(ENG.ownerKey(), CAROL_FILE).isEmpty());
            verify(f.ledger, never()).submit(any());
            f.agentCall = false;
            assertEquals(201, add("team:engineering").getStatus(), "the member's own request still adds");
        }

        @Test
        @DisplayName("someone else's conversation, or a deployment without the team scope, is refused")
        void otherRefusals() {
            f.as("dave", "engineering");
            assertEquals(404, status(() -> add("team:engineering")), "carol's conversation");
            f.as("carol", "engineering");
            System.setProperty(DocumentSettings.LIBRARY_ALLOWED_SCOPES, "self,global");
            try {
                var e = assertThrows(WebApplicationException.class, () -> add("team:engineering"));
                assertEquals("SCOPE_NOT_OFFERED", code(e));
            } finally {
                System.clearProperty(DocumentSettings.LIBRARY_ALLOWED_SCOPES);
            }
            f.teamLibraryEnabled = false;
            assertEquals(404, status(() -> add("team:engineering")), "no team library");
        }

        @Test
        @DisplayName("downloads, removals, restores, moves, searches and settings changes are audited; a search without its query")
        void changesAreAudited() {
            f.as("carol", "engineering", "sales");
            f.rest.listDocuments(null, "handbook confidential", null, null, null, "engineering");
            f.rest.downloadDocument(ENG_DOC, null, "engineering");
            f.rest.removeDocument(ENG_DOC, "engineering");
            f.rest.restoreDocument(ENG_DOC, "engineering");
            f.rest.moveDocument(ENG_DOC, "engineering", new MoveLibraryDocumentRequest("sales"));
            f.admin = true;
            f.rest.writeTeamSettings("team:sales", new TeamLibrarySettings(null, 10, null, null, false, null));
            ArgumentCaptor<AuditEntry> audit = ArgumentCaptor.forClass(AuditEntry.class);
            verify(f.ledger, atLeast(6)).submit(audit.capture());
            List<Object> actions = audit.getAllValues().stream().map(e -> e.input().get("action")).toList();
            assertEquals(List.of("TEAM_LIBRARY_SEARCHED", "TEAM_LIBRARY_DOWNLOADED", "TEAM_LIBRARY_REMOVED", "TEAM_LIBRARY_RESTORED",
                    "TEAM_LIBRARY_MOVED", "TEAM_LIBRARY_SETTINGS_CHANGED"), actions);
            assertTrue(audit.getAllValues().stream().noneMatch(e -> String.valueOf(e.output()).contains("confidential")),
                    "no query text");
        }

        @Test
        @DisplayName("a HEAD of the content delivers nothing, so it is not audited as a download; a GET is")
        @SuppressWarnings("unchecked")
        void headIsNoDownload() {
            f.as("carol", "engineering", "sales");
            HttpServerRequest request = mock(HttpServerRequest.class);
            RoutingContext routing = mock(RoutingContext.class);
            CurrentVertxRequest current = mock(CurrentVertxRequest.class);
            Instance<CurrentVertxRequest> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(current);
            when(current.getCurrent()).thenReturn(routing);
            when(routing.request()).thenReturn(request);
            f.rest.currentVertxRequest = instance;

            when(request.method()).thenReturn(HttpMethod.HEAD);
            assertEquals(200, f.rest.downloadDocument(ENG_DOC, null, "engineering").getStatus());
            verify(f.ledger, never()).submit(any());

            when(request.method()).thenReturn(HttpMethod.GET);
            f.rest.downloadDocument(ENG_DOC, null, "engineering");
            verify(f.ledger).submit(any());
        }

        @Test
        @DisplayName("a removal and a restore are audited even when the read-back after them fails")
        void auditedBeforeTheReadBack() {
            f.as("carol", "engineering");
            var down = new AtomicBoolean();
            var failing = spy(f.store);
            doAnswer(invocation -> {
                Object changed = invocation.callRealMethod();
                down.set(true);
                return changed;
            }).when(failing).softRemove(any(), any(), any());
            doAnswer(invocation -> {
                Object changed = invocation.callRealMethod();
                down.set(true);
                return changed;
            }).when(failing).restore(any(), any());
            doAnswer(invocation -> {
                if (down.get()) {
                    throw new IllegalStateException("the database is away");
                }
                return invocation.callRealMethod();
            }).when(failing).getLibraryEntry(any(), any());
            f.storeInUse = failing;

            assertEquals(503, status(() -> f.rest.removeDocument(ENG_DOC, "engineering")));
            down.set(false);
            assertEquals(503, status(() -> f.rest.restoreDocument(ENG_DOC, "engineering")));

            ArgumentCaptor<AuditEntry> audit = ArgumentCaptor.forClass(AuditEntry.class);
            verify(f.ledger, atLeast(1)).submit(audit.capture());
            assertEquals(List.of("TEAM_LIBRARY_REMOVED", "TEAM_LIBRARY_RESTORED"),
                    audit.getAllValues().stream().map(e -> e.input().get("action")).toList());
        }

        @Test
        @DisplayName("an add that moved the file and then failed is finished by the same user asking again, and by nobody else")
        void retryFinishesAHalfDoneAdd() throws Exception {
            f.as("carol", "engineering");
            var request = new AddLibraryDocumentRequest(CAROL_CONV, CAROL_FILE, "team", "Guide", "engineering");
            f.store.failAfterNextPromotion = true;
            assertEquals(503, status(() -> f.rest.addDocument(request)));
            assertEquals(ENG.ownerKey(), f.store.getLibraryEntry(ENG.ownerKey(), CAROL_FILE).orElseThrow().ownerKey(), "it moved");

            f.as("erin", "engineering");
            assertEquals(404, status(() -> f.rest.addDocument(request)), "another user");
            f.as("carol", "engineering", "sales");
            assertEquals(404,
                    status(() -> f.rest.addDocument(new AddLibraryDocumentRequest(CAROL_CONV, CAROL_FILE, "team", "Guide", "sales"))),
                    "another team");

            f.as("carol", "engineering");
            assertEquals(201, f.rest.addDocument(request).getStatus());
            assertEquals(404, status(() -> f.rest.addDocument(request)), "a finished add is not repeated");
        }

        @Test
        @DisplayName("a half-done add of a document removed or moved since is not finished")
        void aRemovedOrMovedHalfDoneAddStaysRefused() throws Exception {
            f.as("carol", "engineering");
            var request = new AddLibraryDocumentRequest(CAROL_CONV, CAROL_FILE, "team", "Guide", "engineering");
            f.store.failAfterNextPromotion = true;
            assertEquals(503, status(() -> f.rest.addDocument(request)));

            f.store.softRemove(ENG.ownerKey(), CAROL_FILE, Instant.now());
            f.store.restore(ENG.ownerKey(), CAROL_FILE);
            assertEquals(404, status(() -> f.rest.addDocument(request)), "removed and restored");
        }

        @Test
        @DisplayName("a half-done add of a document moved away and back is not finished")
        void aMovedHalfDoneAddStaysRefused() throws Exception {
            f.as("carol", "engineering");
            var request = new AddLibraryDocumentRequest(CAROL_CONV, CAROL_FILE, "team", "Guide", "engineering");
            f.store.failAfterNextPromotion = true;
            assertEquals(503, status(() -> f.rest.addDocument(request)));

            f.store.moveOwner(CAROL_FILE, ENG.ownerKey(), new OwnerRef(OwnerScope.TEAM, "team:sales", null));
            f.store.moveOwner(CAROL_FILE, "team:sales", new OwnerRef(OwnerScope.TEAM, ENG.ownerKey(), null));
            assertEquals(404, status(() -> f.rest.addDocument(request)), "moved away and back");
        }

        @Test
        @DisplayName("a team view carries only the fifteen keys, and never an owner key")
        void jsonKeys() throws Exception {
            f.as("dave", "engineering");
            ObjectMapper mapper = new ObjectMapper();
            new SerializationCustomizer(false).customize(mapper);
            JsonNode page = mapper.valueToTree(f.rest.listDocuments(null, null, null, null, null, "engineering"));
            for (JsonNode item : page.get("items")) {
                Set<String> keys = new TreeSet<>();
                for (Iterator<String> it = item.fieldNames(); it.hasNext();) {
                    keys.add(it.next());
                }
                assertTrue(RestDocumentLibraryTest.VIEW_KEYS.containsAll(keys), keys.toString());
            }
            String json = mapper.writeValueAsString(page);
            assertTrue(!json.contains(ENG.ownerKey()), "no owner key in the JSON");
        }
    }

    @Nested
    @DisplayName("remove, restore, move")
    class Changes {

        @Test
        @DisplayName("the contributor removes and restores; a member who did not contribute cannot")
        void removeRestore() {
            f.as("dave", "engineering");
            assertEquals(404, status(() -> f.rest.removeDocument(ENG_DOC, "engineering")));
            f.as("carol", "engineering");
            assertNotNull(f.rest.removeDocument(ENG_DOC, "engineering").removedAt());
            assertEquals(404, status(() -> f.rest.downloadDocument(ENG_DOC, null, "engineering")), "a removed document is not served");
            assertEquals(List.of(ENG_DOC_DAVE), refs(f.rest.listDocuments(null, null, null, null, null, "engineering")));
            assertNull(f.rest.restoreDocument(ENG_DOC, "engineering").removedAt());
        }

        @Test
        @DisplayName("a removed team document shows its purge date, not its retention date")
        void removedShowsThePurgeDate() {
            f.as("carol", "engineering");
            var removed = f.rest.removeDocument(ENG_DOC, "engineering");
            assertEquals(removed.removedAt().plus(Duration.ofDays(30)), removed.expiresAt());
            var restored = f.rest.restoreDocument(ENG_DOC, "engineering");
            assertEquals(restored.lastAccessedAt().plus(Duration.ofDays(365)), restored.expiresAt(), "the operator's retention");
        }

        @Test
        @DisplayName("WP-5b.3: an active team document shows when the shorter of the operator's and the team's retention deletes it")
        void activeShowsItsRetention() {
            f.as("carol", "engineering");
            f.settingsStore.write(ENG.ownerKey(), new TeamLibrarySettings(ENG.spaceId(), null, null, 30, false, null));
            var listed = f.rest.listDocuments(null, null, null, null, null, "engineering").items();
            listed.forEach(d -> assertEquals(d.lastAccessedAt().plus(Duration.ofDays(30)), d.expiresAt()));
            assertEquals(2, listed.size());
        }

        @Test
        @DisplayName("WP-5b.3: while the team counts as gone its retention rests, so no active document shows when it runs out")
        void noExpiryWhileOrphaned() {
            f.as("carol", "engineering");
            f.settingsStore.note(ENG.ownerKey(), ENG.spaceId());
            f.settingsStore.markOrphaned(ENG.ownerKey(), Instant.now());

            var listed = f.rest.listDocuments(null, null, null, null, null, "engineering").items();

            assertFalse(listed.isEmpty());
            listed.forEach(d -> assertNull(d.expiresAt()));
        }

        @Test
        @DisplayName("WP-5b.3: a move notes the target team, and is refused when that is impossible: an unnoted library is never cleaned up")
        void moveNotesTheTeam() {
            f.as("carol", "engineering", "sales");
            f.settingsStore.failing = true;
            assertEquals(503, status(() -> f.rest.moveDocument(ENG_DOC, "engineering", new MoveLibraryDocumentRequest("sales"))));
            f.settingsStore.failing = false;
            assertTrue(f.store.getLibraryEntry(ENG.ownerKey(), ENG_DOC).isPresent(), "it did not move");
            assertTrue(f.settingsStore.record(SALES.ownerKey()).isEmpty());
            f.rest.moveDocument(ENG_DOC, "engineering", new MoveLibraryDocumentRequest("sales"));
            assertEquals("team:sales", f.settingsStore.record(SALES.ownerKey()).orElseThrow().spaceId());
        }

        @Test
        @DisplayName("a failed move leaves the target team's grace period as it was; a move that happened starts it over")
        void moveAndTheGracePeriod() {
            f.as("carol", "engineering", "sales");
            Instant since = Instant.parse("2026-12-01T10:00:00Z");
            f.settingsStore.note(SALES.ownerKey(), SALES.spaceId());
            f.settingsStore.markOrphaned(SALES.ownerKey(), since);

            assertEquals(404, status(() -> f.rest.moveDocument("no-such-ref", "engineering", new MoveLibraryDocumentRequest("sales"))));
            f.store.refuseMoves = true;
            assertEquals(409, status(() -> f.rest.moveDocument(ENG_DOC, "engineering", new MoveLibraryDocumentRequest("sales"))));
            assertEquals(since, f.settingsStore.record(SALES.ownerKey()).orElseThrow().orphanedSince());

            f.store.refuseMoves = false;
            Instant before = Instant.now();
            f.rest.moveDocument(ENG_DOC, "engineering", new MoveLibraryDocumentRequest("sales"));
            assertFalse(f.settingsStore.record(SALES.ownerKey()).orElseThrow().orphanedSince().isBefore(before));
        }

        @Test
        @DisplayName("a removed team document is the contributor's and the administrators' only: other members do not see it")
        void removedIsHiddenFromOtherMembers() {
            f.as("carol", "engineering");
            f.rest.removeDocument(ENG_DOC, "engineering");
            assertTrue(refs(f.rest.listDocuments(null, null, true, null, null, "engineering")).contains(ENG_DOC), "the contributor sees it");

            f.as("dave", "engineering");
            assertEquals(List.of(ENG_DOC_DAVE), refs(f.rest.listDocuments(null, null, true, null, null, "engineering")));
            assertEquals(404, status(() -> f.rest.readDocument(ENG_DOC, "engineering")));

            f.as("root");
            f.admin = true;
            assertNotNull(f.rest.readDocument(ENG_DOC, "engineering").removedAt());
            assertTrue(refs(f.rest.listDocuments(null, null, true, null, null, "engineering")).contains(ENG_DOC));
        }

        @Test
        @DisplayName("an agent's tool call removes, restores and moves no team document; it still reads them")
        void agentCallRefused() {
            f.as("carol", "engineering", "sales");
            f.agentCall = true;
            for (Runnable call : List.<Runnable>of(() -> f.rest.removeDocument(ENG_DOC, "engineering"),
                    () -> f.rest.restoreDocument(ENG_DOC, "engineering"),
                    () -> f.rest.moveDocument(ENG_DOC, "engineering", new MoveLibraryDocumentRequest("sales")))) {
                var e = assertThrows(WebApplicationException.class, call::run);
                assertEquals(403, e.getResponse().getStatus());
                assertEquals("AGENT_ORIGINATED", code(e));
            }
            assertNull(f.rest.readDocument(ENG_DOC, "engineering").removedAt(), "not removed, and reads are not refused");
            assertEquals("team:engineering", f.rest.readDocument(ENG_DOC, "engineering").team(), "not moved");
        }

        @Test
        @DisplayName("the contributor moves a document to another team of theirs; the contributor stays")
        void move() {
            f.as("carol", "engineering", "sales");
            LibraryDocumentView moved = f.rest.moveDocument(ENG_DOC, "engineering", new MoveLibraryDocumentRequest("sales"));
            assertEquals("team:sales", moved.team());
            assertEquals("team:sales/handbook", moved.name());
            assertEquals("Carol Writer", moved.contributedBy());
            assertEquals(Set.of(ENG_DOC, SALES_DOC), Set.copyOf(refs(f.rest.listDocuments(null, null, null, null, null, "sales"))));
            assertEquals(List.of(ENG_DOC_DAVE), refs(f.rest.listDocuments(null, null, null, null, null, "engineering")));
        }

        @Test
        @DisplayName("not into a team the caller is not in — the same 404; an administrator moves into any team")
        void moveTarget() {
            f.as("carol", "engineering");
            assertEquals(404, status(() -> f.rest.moveDocument(ENG_DOC, "engineering", new MoveLibraryDocumentRequest("sales"))));
            f.as("root");
            f.admin = true;
            assertEquals("team:sales", f.rest.moveDocument(ENG_DOC_DAVE, "engineering", new MoveLibraryDocumentRequest("sales")).team());
        }

        @Test
        @DisplayName("a move needs both teams, two different teams, a live document and room")
        void moveRefusals() {
            f.as("carol", "engineering", "sales");
            assertEquals("TEAM_REQUIRED",
                    code(assertThrows(WebApplicationException.class,
                            () -> f.rest.moveDocument(ALICES_DOC, null, new MoveLibraryDocumentRequest("sales")))));
            assertEquals("MISSING_FIELD",
                    code(assertThrows(WebApplicationException.class, () -> f.rest.moveDocument(ENG_DOC, "engineering", null))));
            assertEquals("SAME_TEAM", code(assertThrows(WebApplicationException.class,
                    () -> f.rest.moveDocument(ENG_DOC, "engineering", new MoveLibraryDocumentRequest("team:engineering")))));
            f.rest.removeDocument(ENG_DOC, "engineering");
            assertEquals("REMOVED", code(assertThrows(WebApplicationException.class,
                    () -> f.rest.moveDocument(ENG_DOC, "engineering", new MoveLibraryDocumentRequest("sales")))));
            f.rest.restoreDocument(ENG_DOC, "engineering");
            f.store.libraryMaxDocuments(1);
            var full = assertThrows(WebApplicationException.class,
                    () -> f.rest.moveDocument(ENG_DOC, "engineering", new MoveLibraryDocumentRequest("sales")));
            assertEquals(409, full.getResponse().getStatus());
            assertEquals("LIBRARY_FULL", code(full));
        }
    }

    @Nested
    @DisplayName("team settings")
    class Settings {

        @Test
        @DisplayName("an administrator reads the defaults: nothing stored, the operator's values")
        void readDefaults() {
            f.as("root");
            f.admin = true;
            TeamLibrarySettingsView view = f.rest.readTeamSettings("team:engineering");
            assertEquals(TeamLibrarySettings.none("team:engineering"), view.settings());
            assertEquals(f.operator, view.operatorMaximum());
            assertEquals(new TeamLibraryLimits(500, 1_000_000, 365, false, 2), view.effective(), "not shared out until the team says so");
        }

        @Test
        @DisplayName("an administrator tightens; the view and the store agree; a looser value is refused naming the bound")
        void write() {
            f.as("root");
            f.admin = true;
            TeamLibrarySettingsView view = f.rest.writeTeamSettings("engineering", new TeamLibrarySettings(null, 20, null, 30, true, 1));
            assertEquals(new TeamLibraryLimits(20, 1_000_000, 30, true, 1), view.effective());
            assertEquals("team:engineering", f.settingsRows.get(ENG.ownerKey()).spaceId());
            assertEquals(view.settings(), f.rest.readTeamSettings("team:engineering").settings());

            var loose = assertThrows(WebApplicationException.class,
                    () -> f.rest.writeTeamSettings("engineering", new TeamLibrarySettings(null, 501, null, null, false, null)));
            assertEquals("INVALID_SETTINGS", code(loose));
            assertTrue(String.valueOf(((Map<?, ?>) loose.getResponse().getEntity()).get("error"))
                    .contains("eddi.documents.team-library.max-per-team"));
            assertEquals(20, f.settingsRows.get(ENG.ownerKey()).maxDocuments(), "a refused write changes nothing");

            assertEquals("OTHER_TEAM", code(assertThrows(WebApplicationException.class,
                    () -> f.rest.writeTeamSettings("engineering", new TeamLibrarySettings("team:sales", 5, null, null, false, null)))));
            assertEquals(400, status(() -> f.rest.writeTeamSettings("engineering", null)));
        }

        @Test
        @DisplayName("a member — the contributor too — gets the one 404, reading or writing")
        void notAdmin() {
            f.as("carol", "engineering");
            assertEquals(404, status(() -> f.rest.readTeamSettings("engineering")));
            assertEquals(404, status(() -> f.rest.writeTeamSettings("engineering", TeamLibrarySettings.none(null))));
            assertTrue(f.settingsRows.isEmpty());
        }

        @Test
        @DisplayName("the team's quota is what the attachment store is told")
        void quotaReachesTheStorePolicy() {
            f.as("root");
            f.admin = true;
            f.rest.writeTeamSettings("sales", new TeamLibrarySettings(null, 1, null, null, false, null));
            assertEquals(1,
                    f.settings.libraryLimits(SALES.ownerKey(), new TeamLibraryLimits(500, 1, 365, false, 2).asStoreLimits(1000)).maxPerOwner());
        }
    }
}
