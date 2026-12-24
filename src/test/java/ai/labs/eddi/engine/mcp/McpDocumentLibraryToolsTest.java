/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import ai.labs.eddi.engine.documents.library.rest.RestDocumentLibrary;
import ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture;
import ai.labs.eddi.engine.hitl.oversight.OversightErrors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkiverse.mcp.server.FilterContext;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkiverse.mcp.server.ToolManager.ToolInfo;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ALICES_DOC;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.CAROL_CONV;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.CAROL_FILE;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ENG;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ENG_DOC;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.ENG_DOC_DAVE;
import static ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture.SALES_DOC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The document library over MCP (WP-5b.4) — the authorization matrix with path
 * = MCP. The tools run against the real {@link RestDocumentLibrary} of
 * {@link TeamLibraryRestFixture} (real team gate, real access check, an
 * in-memory store), so every row here is decided by the code REST runs; what is
 * MCP's own is the role gate, the error mapping and the surface the audit
 * records name.
 */
@DisplayName("McpDocumentLibraryTools")
class McpDocumentLibraryToolsTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private TeamLibraryRestFixture f;
    private McpDocumentLibraryTools tools;

    @BeforeEach
    void setUp() throws Exception {
        f = new TeamLibraryRestFixture();
        tools = tools(f.rest, Set.of("eddi-user"));
    }

    private McpDocumentLibraryTools tools(RestDocumentLibrary rest, Set<String> roles) {
        return new McpDocumentLibraryTools(rest, new JsonSerialization(new PersistenceMapperProducer().persistenceMapper()), identity(roles), true);
    }

    private static SecurityIdentity identity(Set<String> roles) {
        SecurityIdentity id = mock(SecurityIdentity.class);
        when(id.isAnonymous()).thenReturn(false);
        when(id.hasRole(anyString())).thenAnswer(inv -> roles.contains(inv.getArgument(0, String.class)));
        when(id.getRoles()).thenReturn(roles);
        Principal principal = mock(Principal.class);
        when(principal.getName()).thenReturn("caller");
        when(id.getPrincipal()).thenReturn(principal);
        return id;
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text);
    }

    private List<String> refs(String result) throws Exception {
        List<String> refs = new ArrayList<>();
        json(result).path("items").forEach(item -> refs.add(item.path("ref").asText()));
        return refs;
    }

    private static boolean isError(String result) {
        return McpErrorResultInterceptor.isErrorPayload(result);
    }

    private String errorCode(String result) throws Exception {
        assertTrue(isError(result), "expected a tool error, got " + result);
        return json(result).path("errorCode").asText();
    }

    private AuditEntry onlyAuditEntry() {
        ArgumentCaptor<AuditEntry> audit = ArgumentCaptor.forClass(AuditEntry.class);
        verify(f.ledger).submit(audit.capture());
        return audit.getValue();
    }

    @Test
    @DisplayName("times are ISO-8601, as REST shows them, though the tools' mapper writes an Instant as epoch seconds")
    void timesAreIso() throws Exception {
        f.as("alice");
        String expected = f.rest.readDocument(ALICES_DOC, null).savedAt().toString();
        assertEquals(expected, json(tools.readLibraryDocument(ALICES_DOC, null)).path("savedAt").asText());
        JsonNode listed = json(tools.listLibraryDocuments(null, null, null, null, null)).path("items").get(0);
        assertEquals(expected, listed.path("savedAt").asText());
        assertTrue(listed.path("expiresAt").isMissingNode() || listed.path("expiresAt").isTextual(), listed.toString());
        JsonNode found = json(tools.searchLibraryDocument(listed.path("title").asText(), null, null, null)).path("items").get(0);
        assertEquals(expected, found.path("savedAt").asText());
    }

    @ParameterizedTest(name = "limit {0}")
    @ValueSource(ints = {0, -1})
    @DisplayName("a page size of 0 or less is the default page, as over REST")
    void noPositiveLimitIsTheDefault(int limit) throws Exception {
        f.as("alice");
        int rest = f.rest.listDocuments(null, null, null, null, limit, null).limit();
        assertEquals(50, rest);
        assertEquals(rest, json(tools.listLibraryDocuments(null, null, null, null, limit)).path("limit").asInt());
        assertEquals(rest, json(tools.searchLibraryDocument("a", null, null, limit)).path("limit").asInt());
    }

    @Nested
    @DisplayName("whose library: the caller's own, never one they name")
    class Whose {

        @Test
        @DisplayName("the personal listing is the caller's: alice sees hers, carol does not see alice's")
        void personalListingIsTheCallers() throws Exception {
            f.as("alice");
            assertEquals(List.of(ALICES_DOC), refs(tools.listLibraryDocuments(null, null, null, null, null)));
            f.as("carol", "engineering");
            assertFalse(refs(tools.listLibraryDocuments(null, null, null, null, null)).contains(ALICES_DOC));
        }

        @Test
        @DisplayName("another user's document, an unknown ref and a team the caller is not in answer one NOT_FOUND, word for word")
        void notYoursAndNotThereLookTheSame() throws Exception {
            f.as("alice");
            assertEquals(ALICES_DOC, json(tools.readLibraryDocument(ALICES_DOC, null)).path("ref").asText());

            f.as("carol", "engineering");
            String othersDoc = tools.readLibraryDocument(ALICES_DOC, null);
            String unknown = tools.readLibraryDocument("6560a1b2c3d4e5f6a7b8c9ff", null);
            String otherTeam = tools.readLibraryDocument(SALES_DOC, "team:sales");
            String otherTeamsList = tools.listLibraryDocuments("team:sales", null, null, null, null);
            assertEquals("NOT_FOUND", errorCode(othersDoc));
            assertEquals(othersDoc, unknown);
            assertEquals(othersDoc, otherTeam);
            assertEquals(othersDoc, otherTeamsList);
        }

        @Test
        @DisplayName("no tool takes a user id or an owner: the arguments are refs, teams, conversations and filters")
        void noArgumentNamesAPerson() {
            Set<String> forbidden = Set.of("userid", "user", "owner", "ownerkey", "principal", "subject", "tenant", "tenantid");
            Set<String> found = new TreeSet<>();
            for (Method m : McpDocumentLibraryTools.class.getDeclaredMethods()) {
                if (!m.isAnnotationPresent(Tool.class)) {
                    continue;
                }
                for (Parameter p : m.getParameters()) {
                    if (p.isAnnotationPresent(ToolArg.class)) {
                        found.add(p.getName());
                        assertFalse(forbidden.contains(p.getName().toLowerCase(Locale.ROOT)), m.getName() + " takes " + p.getName());
                    }
                }
            }
            assertEquals(Set.of("team", "scope", "includeRemoved", "offset", "limit", "ref", "query", "conversationId", "storageRef", "title"),
                    found);
        }

        @Test
        @DisplayName("with authorization off there is no verified caller: the team library is NOT_FOUND")
        void noVerifiedCallerNoTeamLibrary() throws Exception {
            f.as("carol", "engineering");
            f.authorization = false;
            assertEquals("NOT_FOUND", errorCode(tools.listLibraryDocuments("team:engineering", null, null, null, null)));
        }
    }

    @Nested
    @DisplayName("team libraries: the REST access levels, path MCP")
    class Teams {

        @Test
        @DisplayName("a verified member lists the team's documents; an administrator outside it lists too")
        void memberAndAdministratorList() throws Exception {
            f.as("dave", "engineering");
            assertEquals(Set.of(ENG_DOC, ENG_DOC_DAVE), Set.copyOf(refs(tools.listLibraryDocuments("team:engineering", null, null, null, null))));
            f.as("root");
            f.admin = true;
            assertEquals(2, refs(tools.listLibraryDocuments("engineering", null, null, null, null)).size());
        }

        @Test
        @DisplayName("the contributor removes softly: hidden, restorable, still stored; the record names the surface mcp")
        void contributorRemovesSoftly() throws Exception {
            f.as("carol", "engineering");
            JsonNode removed = json(tools.deleteLibraryDocument(ENG_DOC, "team:engineering"));
            assertFalse(removed.path("removedAt").isMissingNode() || removed.path("removedAt").isNull(), removed.toString());
            assertTrue(f.store.getLibraryEntry(ENG.ownerKey(), ENG_DOC).orElseThrow().removed(), "soft: the entry is kept, marked removed");
            AuditEntry entry = onlyAuditEntry();
            assertEquals("TEAM_LIBRARY_REMOVED", entry.input().get("action"));
            assertEquals("mcp", entry.output().get("surface"));
        }

        @Test
        @DisplayName("a member who did not contribute the document cannot remove it: NOT_FOUND, nothing changes")
        void memberWhoIsNotTheContributorCannotRemove() throws Exception {
            f.as("dave", "engineering");
            assertEquals("NOT_FOUND", errorCode(tools.deleteLibraryDocument(ENG_DOC, "team:engineering")));
            assertFalse(f.store.getLibraryEntry(ENG.ownerKey(), ENG_DOC).orElseThrow().removed());
            verify(f.ledger, never()).submit(any());
        }

        @Test
        @DisplayName("an agent's own tool call cannot remove a team document: AGENT_ORIGINATED, not a missing role, and nothing changes")
        void agentCallCannotRemoveATeamDocument() throws Exception {
            f.agentCall = true;
            f.as("carol", "engineering");
            assertEquals(OversightErrors.AGENT_ORIGINATED, errorCode(tools.deleteLibraryDocument(ENG_DOC, "team:engineering")));
            assertFalse(f.store.getLibraryEntry(ENG.ownerKey(), ENG_DOC).orElseThrow().removed());
            verify(f.ledger, never()).submit(any());
        }

        @Test
        @DisplayName("a removed team document is its contributor's: another member gets NOT_FOUND and does not see it listed")
        void removedTeamDocumentIsHiddenFromOtherMembers() throws Exception {
            f.as("carol", "engineering");
            tools.deleteLibraryDocument(ENG_DOC, "team:engineering");
            assertEquals(ENG_DOC, json(tools.readLibraryDocument(ENG_DOC, "team:engineering")).path("ref").asText());
            f.as("dave", "engineering");
            assertEquals("NOT_FOUND", errorCode(tools.readLibraryDocument(ENG_DOC, "team:engineering")));
            assertEquals(List.of(ENG_DOC_DAVE), refs(tools.listLibraryDocuments("team:engineering", null, true, null, null)));
        }

        @Test
        @DisplayName("a personal document is removed softly too")
        void personalRemoveIsSoft() throws Exception {
            f.as("alice");
            JsonNode removed = json(tools.deleteLibraryDocument(ALICES_DOC, null));
            assertFalse(removed.path("removedAt").isMissingNode() || removed.path("removedAt").isNull(), removed.toString());
            assertTrue(f.store.getLibraryEntry(LibraryIdentity.ownerKeyOf("alice"), ALICES_DOC)
                    .isPresent());
        }
    }

    @Nested
    @DisplayName("search: lexical over names, and says so")
    class Search {

        @Test
        @DisplayName("a member's team search finds by title, says it is lexical, and records the search without its words under mcp")
        void teamSearch() throws Exception {
            f.as("dave", "engineering");
            JsonNode result = json(tools.searchLibraryDocument("HandBook", "team:engineering", null, null));
            assertEquals("lexical", result.path("search").asText());
            assertTrue(result.path("searched").asText().contains("not the documents' text"), result.toString());
            assertEquals(List.of(ENG_DOC), refs(result.toString()));
            AuditEntry entry = onlyAuditEntry();
            assertEquals("TEAM_LIBRARY_SEARCHED", entry.input().get("action"));
            assertEquals("mcp", entry.output().get("surface"));
            assertFalse(entry.toString().toLowerCase(Locale.ROOT).contains("handbook"), "the words never reach the ledger: " + entry);
        }

        @Test
        @DisplayName("a query is required; a non-member's team search is NOT_FOUND and records nothing")
        void refusals() throws Exception {
            assertEquals("BAD_REQUEST", errorCode(tools.searchLibraryDocument(" ", null, null, null)));
            f.as("carol", "sales");
            assertEquals("NOT_FOUND", errorCode(tools.searchLibraryDocument("handbook", "team:engineering", null, null)));
            verify(f.ledger, never()).submit(any());
        }

        @Test
        @DisplayName("the plain listing records no search")
        void listingIsNotASearch() throws Exception {
            f.as("dave", "engineering");
            tools.listLibraryDocuments("team:engineering", null, null, null, null);
            verify(f.ledger, never()).submit(any());
        }
    }

    @Nested
    @DisplayName("adding: the caller's own conversation; a team add by a verified member, never by an agent's call")
    class Adding {

        @Test
        @DisplayName("a verified member adds a file of their own conversation to the team: the team view, one ADDED record under mcp")
        void memberAddsToTeam() throws Exception {
            f.as("carol", "engineering");
            JsonNode view = json(tools.addLibraryDocument(CAROL_CONV, CAROL_FILE, "Style guide", null, "team:engineering"));
            assertEquals("team:engineering/style-guide", view.path("name").asText(), view.toString());
            assertEquals("carol", f.store.getLibraryEntry(ENG.ownerKey(), CAROL_FILE).orElseThrow().contributedBy());
            AuditEntry entry = onlyAuditEntry();
            assertEquals("TEAM_LIBRARY_ADDED", entry.input().get("action"));
            assertEquals("mcp", entry.output().get("surface"));
        }

        @Test
        @DisplayName("not a member — an administrator outside the team included — gets NOT_FOUND, and nothing moves")
        void nonMemberRefused() throws Exception {
            f.as("carol", "sales");
            assertEquals("NOT_FOUND", errorCode(tools.addLibraryDocument(CAROL_CONV, CAROL_FILE, null, null, "team:engineering")));
            f.admin = true;
            assertEquals("NOT_FOUND", errorCode(tools.addLibraryDocument(CAROL_CONV, CAROL_FILE, null, null, "team:engineering")));
            assertTrue(f.store.getLibraryEntry(ENG.ownerKey(), CAROL_FILE).isEmpty());
            verify(f.ledger, never()).submit(any());
        }

        @Test
        @DisplayName("a team add made by an agent's own tool call is REST's AGENT_ORIGINATED refusal, and nothing moves")
        void agentCallCannotConfirmATeamAdd() throws Exception {
            f.agentCall = true;
            f.as("carol", "engineering");
            assertEquals(OversightErrors.AGENT_ORIGINATED,
                    errorCode(tools.addLibraryDocument(CAROL_CONV, CAROL_FILE, null, null, "team:engineering")));
            assertTrue(f.store.getLibraryEntry(ENG.ownerKey(), CAROL_FILE).isEmpty(), "nothing moved");
            verify(f.ledger, never()).submit(any());
        }

        @Test
        @DisplayName("an agent's call may still save to the caller's personal library, as the in-conversation tool may")
        void agentCallMaySavePersonally() throws Exception {
            f.agentCall = true;
            f.as("carol", "engineering");
            JsonNode view = json(tools.addLibraryDocument(CAROL_CONV, CAROL_FILE, null, null, null));
            assertEquals(CAROL_FILE, view.path("ref").asText(), view.toString());
            assertEquals("self", view.path("scope").asText());
        }

        @Test
        @DisplayName("a withheld file or a full library keeps REST's 409 as CONFLICT, with REST's message")
        void conflictsKeepTheirStatus() throws Exception {
            RestDocumentLibrary rest = mock(RestDocumentLibrary.class);
            String message = "This file was part of a message that was refused, so it cannot be saved to the library.";
            when(rest.addDocument(eq(Surface.MCP), any()))
                    .thenThrow(new WebApplicationException(Response.status(409).entity(Map.of("error", message, "code", "WITHHELD")).build()));
            String result = tools(rest, Set.of("eddi-user")).addLibraryDocument(CAROL_CONV, CAROL_FILE, null, null, null);
            assertEquals("CONFLICT", errorCode(result));
            assertEquals(message, json(result).path("error").asText());
        }

        @Test
        @DisplayName("someone else's conversation is NOT_FOUND; missing arguments are BAD_REQUEST")
        void otherRefusals() throws Exception {
            f.as("dave", "engineering");
            assertEquals("NOT_FOUND", errorCode(tools.addLibraryDocument(CAROL_CONV, CAROL_FILE, null, null, "team:engineering")));
            assertEquals("NOT_FOUND", errorCode(tools.addLibraryDocument(CAROL_CONV, CAROL_FILE, null, null, null)));
            assertEquals("BAD_REQUEST", errorCode(tools.addLibraryDocument(CAROL_CONV, " ", null, null, null)));
            assertEquals("BAD_REQUEST", errorCode(tools.addLibraryDocument(null, CAROL_FILE, null, null, null)));
        }
    }

    @Nested
    @DisplayName("the role gate and the filter")
    class GateAndFilter {

        @Test
        @DisplayName("eddi-viewer, which has no library over REST, is refused by every library tool before the library is asked")
        void viewerRefused() {
            RestDocumentLibrary rest = mock(RestDocumentLibrary.class);
            McpDocumentLibraryTools viewer = tools(rest, Set.of("eddi-viewer"));
            assertThrows(ForbiddenException.class, () -> viewer.listLibraryDocuments(null, null, null, null, null));
            assertThrows(ForbiddenException.class, () -> viewer.readLibraryDocument(ALICES_DOC, null));
            assertThrows(ForbiddenException.class, () -> viewer.searchLibraryDocument("x", null, null, null));
            assertThrows(ForbiddenException.class, () -> viewer.addLibraryDocument(CAROL_CONV, CAROL_FILE, null, null, null));
            assertThrows(ForbiddenException.class, () -> viewer.deleteLibraryDocument(ALICES_DOC, null));
            verifyNoInteractions(rest);
        }

        @Test
        @DisplayName("TOOLS names exactly the class's tools")
        void toolsConstantMatchesTheClass() {
            Set<String> declared = new TreeSet<>();
            for (Method m : McpDocumentLibraryTools.class.getDeclaredMethods()) {
                if (m.isAnnotationPresent(Tool.class)) {
                    declared.add(McpToolContractTest.toolName(m));
                }
            }
            assertEquals(declared, new TreeSet<>(McpDocumentLibraryTools.TOOLS));
        }

        @Test
        @DisplayName("where no library can exist, the filter hides the five library tools and nothing else")
        void filterHidesLibraryToolsWhenUnavailable() {
            McpToolFilter off = new McpToolFilter(() -> false);
            McpToolFilter on = new McpToolFilter(() -> true);
            for (String name : McpToolFilter.MCP_TOOLS) {
                ToolInfo info = mock(ToolInfo.class);
                when(info.name()).thenReturn(name);
                assertTrue(on.test(info, (FilterContext) null), name);
                assertEquals(!McpDocumentLibraryTools.TOOLS.contains(name), off.test(info, (FilterContext) null), name);
            }
        }

        @Test
        @DisplayName("a library can exist with a store and a verifiable caller, or with the self-asserted opt-in")
        void libraryAvailability() {
            assertTrue(McpToolFilter.libraryAvailable(true, true, false));
            assertTrue(McpToolFilter.libraryAvailable(true, false, true));
            assertFalse(McpToolFilter.libraryAvailable(true, false, false), "authorization off, no opt-in: every call is NOT_FOUND");
            assertFalse(McpToolFilter.libraryAvailable(false, true, true), "no attachment store, no library");
        }

        @Test
        @DisplayName("a refusal from the library is a tool error with its status, never INTERNAL")
        void refusalsKeepTheirStatus() throws Exception {
            f.as("carol", "engineering");
            String result = tools.readLibraryDocument("not-a-ref", null);
            assertEquals("NOT_FOUND", errorCode(result));
            assertNull(json(result).get("details"), "no reference id: nothing was logged as a server failure");
        }
    }
}
