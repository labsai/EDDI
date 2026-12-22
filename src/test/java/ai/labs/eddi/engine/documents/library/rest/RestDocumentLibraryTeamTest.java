/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryLimits;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettings;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ALICES_DOC;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ENG;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ENG_DOC;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ENG_DOC_DAVE;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.SALES;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.SALES_DOC;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.code;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.status;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
            assertNull(handbook.expiresAt(), "no schedule expires a team document");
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
        @DisplayName("a document is found only under its own library: a team ref without team, a personal ref with one, another team's ref")
        void oneOwnerPerRequest() {
            f.as("alice", "engineering");
            assertEquals(404, status(() -> f.rest.readDocument(ENG_DOC, null)), "a team document is not in the personal library");
            assertEquals(404, status(() -> f.rest.readDocument(ALICES_DOC, "engineering")), "a personal document is not in the team's");
            assertEquals(404, status(() -> f.rest.readDocument(SALES_DOC, "engineering")), "named under the wrong team");
            assertEquals(ALICES_DOC, f.rest.readDocument(ALICES_DOC, null).ref(), "the personal path is unchanged");
        }

        @Test
        @DisplayName("scope=team without a team is refused; adding to a team is not available, for anyone")
        void addingIsNotAvailable() {
            f.as("carol", "engineering");
            var noTeam = assertThrows(WebApplicationException.class, () -> f.rest.listDocuments("team", null, null, null, null, null));
            assertEquals("TEAM_REQUIRED", code(noTeam));
            for (boolean admin : new boolean[]{false, true}) {
                f.admin = admin;
                var add = assertThrows(WebApplicationException.class,
                        () -> f.rest.addDocument(new AddLibraryDocumentRequest(TeamLibraryRestFixture.CONV, ALICES_DOC, null, null, "engineering")));
                assertEquals(400, add.getResponse().getStatus());
                var scoped = assertThrows(WebApplicationException.class,
                        () -> f.rest.addDocument(new AddLibraryDocumentRequest(TeamLibraryRestFixture.CONV, ALICES_DOC, "team", null, null)));
                assertEquals(400, scoped.getResponse().getStatus());
            }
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
            assertNull(restored.expiresAt());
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
