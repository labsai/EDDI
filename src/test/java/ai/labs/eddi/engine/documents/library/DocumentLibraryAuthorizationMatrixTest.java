/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.hitl.oversight.AgentOriginatedRequests;
import ai.labs.eddi.engine.mcp.McpDocumentLibraryTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.identity.SecurityIdentity;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Scope;
import ai.labs.eddi.engine.documents.library.rest.AddLibraryDocumentRequest;
import ai.labs.eddi.engine.documents.library.rest.LibraryDocumentView;
import ai.labs.eddi.engine.documents.library.rest.MoveLibraryDocumentRequest;
import ai.labs.eddi.engine.documents.library.rest.RestDocumentLibrary;
import ai.labs.eddi.engine.documents.library.rest.TeamLibraryRestFixture;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettings;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.impl.LibraryToolsAccess;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.impl.LibrarySaveTool;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTools;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.ForbiddenException;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The library authorization matrix (plan §3.4), path = <b>tool</b> (and, in
 * {@link RestPath}, <b>REST</b>, and in {@link McpPath}, <b>MCP</b>), created
 * by WP-5a.2. REST joins in WP-5a.5, team actors in WP-5b.1/5b.2, MCP in
 * WP-5b.4.
 * <p>
 * One row per actor × action, read against D§12.2/12.3 for the personal
 * library: only the verified owner reaches their documents; a self-asserted
 * user gets no library tool at all; another user — an administrator included,
 * who in a conversation is just its user — finds nothing and is shown no
 * candidates; another agent of the owner sees the owner's {@code global}
 * documents, not those saved for one agent. The tool path offers list, open,
 * add and (soft) remove; search, read, download, restore, move and settings are
 * not tool actions in this version and are absent for every actor.
 * <p>
 * Ids are realistic 24-hex ids; mutations recorded in the PR description.
 */
@DisplayName("Library authorization matrix — tool, REST and MCP paths")
class DocumentLibraryAuthorizationMatrixTest {

    private static final String OWNER_CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String ACTING_CONV = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String GLOBAL_DOC = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String SELF_DOC = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String NEW_UPLOAD = "6560a1b2c3d4e5f6a7b8c9d2";
    private static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";
    private static final String OTHER_AGENT = "6560a1b2c3d4e5f6a7b8ca02";

    /** Who acts. */
    enum Actor {
        SELF_ASSERTED_OWNER("alice", Provenance.SELF_ASSERTED, AGENT), SELF_ASSERTED_OWNER_OPTED_IN("alice", Provenance.SELF_ASSERTED,
                AGENT), VERIFIED_OWNER("alice", Provenance.VERIFIED, AGENT), OWNER_OTHER_AGENT("alice", Provenance.VERIFIED, OTHER_AGENT), NON_MEMBER(
                        "bob", Provenance.VERIFIED,
                        AGENT), ADMINISTRATOR("admin", Provenance.VERIFIED, AGENT), TOKEN_LESS(null, Provenance.VERIFIED, AGENT);

        final String user;
        final Provenance provenance;
        final String agent;

        Actor(String user, Provenance provenance, String agent) {
            this.user = user;
            this.provenance = provenance;
            this.agent = agent;
        }
    }

    /** What it tries. */
    enum Action {
        LIST_SEES_GLOBAL, LIST_SEES_SELF, OPEN_GLOBAL, OPEN_SELF, ADD, REMOVE_GLOBAL, REMOVE_SELF
    }

    /** What happens. */
    enum Outcome {
        /** No library tool is assembled. */
        ABSENT,
        /** Done. */
        ALLOWED,
        /** "Not found", nothing changed, no candidate named. */
        NOT_FOUND
    }

    static Stream<Arguments> matrix() {
        return Stream.of(
                // Self-asserted: fail closed — no tool at all (I2).
                row(Actor.SELF_ASSERTED_OWNER, Action.LIST_SEES_GLOBAL, Outcome.ABSENT),
                row(Actor.SELF_ASSERTED_OWNER, Action.OPEN_GLOBAL, Outcome.ABSENT),
                row(Actor.SELF_ASSERTED_OWNER, Action.ADD, Outcome.ABSENT),
                row(Actor.SELF_ASSERTED_OWNER, Action.REMOVE_GLOBAL, Outcome.ABSENT),
                // ... unless the operator opted in (allow-self-asserted).
                row(Actor.SELF_ASSERTED_OWNER_OPTED_IN, Action.OPEN_GLOBAL, Outcome.ALLOWED),
                row(Actor.SELF_ASSERTED_OWNER_OPTED_IN, Action.ADD, Outcome.ALLOWED),
                // The verified owner, through the agent that saved the self document.
                row(Actor.VERIFIED_OWNER, Action.LIST_SEES_GLOBAL, Outcome.ALLOWED),
                row(Actor.VERIFIED_OWNER, Action.LIST_SEES_SELF, Outcome.ALLOWED),
                row(Actor.VERIFIED_OWNER, Action.OPEN_GLOBAL, Outcome.ALLOWED),
                row(Actor.VERIFIED_OWNER, Action.OPEN_SELF, Outcome.ALLOWED),
                row(Actor.VERIFIED_OWNER, Action.ADD, Outcome.ALLOWED),
                row(Actor.VERIFIED_OWNER, Action.REMOVE_GLOBAL, Outcome.ALLOWED),
                row(Actor.VERIFIED_OWNER, Action.REMOVE_SELF, Outcome.ALLOWED),
                // The owner through another agent: global yes, the other agent's self no.
                row(Actor.OWNER_OTHER_AGENT, Action.LIST_SEES_GLOBAL, Outcome.ALLOWED),
                row(Actor.OWNER_OTHER_AGENT, Action.LIST_SEES_SELF, Outcome.NOT_FOUND),
                row(Actor.OWNER_OTHER_AGENT, Action.OPEN_GLOBAL, Outcome.ALLOWED),
                row(Actor.OWNER_OTHER_AGENT, Action.OPEN_SELF, Outcome.NOT_FOUND),
                row(Actor.OWNER_OTHER_AGENT, Action.REMOVE_SELF, Outcome.NOT_FOUND),
                // Another user, and an administrator in a conversation of their own.
                row(Actor.NON_MEMBER, Action.LIST_SEES_GLOBAL, Outcome.NOT_FOUND),
                row(Actor.NON_MEMBER, Action.OPEN_GLOBAL, Outcome.NOT_FOUND),
                row(Actor.NON_MEMBER, Action.OPEN_SELF, Outcome.NOT_FOUND),
                row(Actor.NON_MEMBER, Action.REMOVE_GLOBAL, Outcome.NOT_FOUND),
                row(Actor.NON_MEMBER, Action.ADD, Outcome.ALLOWED),
                row(Actor.ADMINISTRATOR, Action.LIST_SEES_GLOBAL, Outcome.NOT_FOUND),
                row(Actor.ADMINISTRATOR, Action.OPEN_GLOBAL, Outcome.NOT_FOUND),
                row(Actor.ADMINISTRATOR, Action.REMOVE_GLOBAL, Outcome.NOT_FOUND),
                // A run without a user (a token-less cadence) has no library.
                row(Actor.TOKEN_LESS, Action.LIST_SEES_GLOBAL, Outcome.ABSENT),
                row(Actor.TOKEN_LESS, Action.ADD, Outcome.ABSENT));
    }

    private static Arguments row(Actor actor, Action action, Outcome outcome) {
        return Arguments.of(actor, action, outcome);
    }

    private InMemoryAttachmentStore store;
    private DocumentLibraryService library;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryAttachmentStore().put(GLOBAL_DOC, "board-book.pdf", "application/pdf", 100, OWNER_CONV)
                .put(SELF_DOC, "notes.pdf", "application/pdf", 100, OWNER_CONV)
                .put(NEW_UPLOAD, "upload.pdf", "application/pdf", 100, ACTING_CONV);
        library = new DocumentLibraryService(store, new SimpleMeterRegistry());
        var owner = new Caller(LibraryIdentity.of("alice", Provenance.VERIFIED, false).orElseThrow(), AGENT, OWNER_CONV);
        library.save(owner, GLOBAL_DOC, Set.of(), Scope.GLOBAL, "Board book", "board-book.pdf");
        library.save(owner, SELF_DOC, Set.of(), Scope.SELF, "Notes", "notes.pdf");
    }

    @AfterEach
    void clearOptIn() {
        System.clearProperty(LibraryIdentity.ALLOW_SELF_ASSERTED);
    }

    /** The tools the actor's conversation is assembled with, if any. */
    private Optional<LibraryTools> assemble(Actor actor, ConversationMemory memory, List<Object> sink) {
        if (actor == Actor.SELF_ASSERTED_OWNER_OPTED_IN) {
            System.setProperty(LibraryIdentity.ALLOW_SELF_ASSERTED, "true");
        }
        var task = new LlmConfiguration.Task();
        var documents = new DocumentsConfig();
        var config = new DocumentsConfig.Library();
        config.setEnabled(true);
        config.setScopes(List.of("self", "global"));
        documents.setLibrary(config);
        task.setDocuments(documents);
        LibraryToolsAccess.assemble(store, library, DocumentSettings.of(Map.of(), null), task, memory, sink);
        return sink.stream().filter(LibraryTools.class::isInstance).map(LibraryTools.class::cast).findFirst();
    }

    @ParameterizedTest(name = "{0} × {1} → {2}")
    @MethodSource("matrix")
    void cell(Actor actor, Action action, Outcome expected) {
        var memory = new ConversationMemory(ACTING_CONV, actor.agent, 1, actor.user);
        memory.setResolutionProvenance(actor.provenance);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "upload.pdf", 100, NEW_UPLOAD))));
        List<Object> sink = new ArrayList<>();
        Optional<LibraryTools> tools = assemble(actor, memory, sink);
        if (expected == Outcome.ABSENT) {
            assertTrue(sink.isEmpty(), "no library tool for " + actor);
            return;
        }
        LibraryTools t = tools.orElseThrow(() -> new AssertionError("library tools missing for " + actor));
        LibrarySaveTool save = sink.stream().filter(LibrarySaveTool.class::isInstance).map(LibrarySaveTool.class::cast).findFirst()
                .orElseThrow();
        boolean allowed = expected == Outcome.ALLOWED;
        switch (action) {
            case LIST_SEES_GLOBAL -> assertEquals(allowed, t.listLibraryDocuments(null, null).contains("mine/board-book"));
            case LIST_SEES_SELF -> assertEquals(allowed, t.listLibraryDocuments(null, null).contains("mine/notes"));
            case OPEN_GLOBAL -> checkOpen(t.openLibraryDocument("mine/board-book"), GLOBAL_DOC, allowed);
            case OPEN_SELF -> checkOpen(t.openLibraryDocument("notes"), SELF_DOC, allowed);
            case ADD -> {
                String result = save.saveToLibrary("upload.pdf", null, null);
                assertEquals(allowed, result.startsWith("Saved"), result);
                assertEquals(allowed, store.libraryEntries().containsKey(NEW_UPLOAD));
            }
            case REMOVE_GLOBAL -> checkRemove(t.removeFromLibrary("mine/board-book"), GLOBAL_DOC, allowed);
            case REMOVE_SELF -> checkRemove(t.removeFromLibrary("mine/notes"), SELF_DOC, allowed);
        }
    }

    private void checkOpen(String result, String ref, boolean allowed) {
        assertEquals(allowed, result.startsWith("Opened"), result);
        assertEquals(allowed, store.isGranted(ref, ACTING_CONV));
        if (!allowed) {
            assertNotFoundWithoutCandidates(result);
        }
    }

    private void checkRemove(String result, String ref, boolean allowed) {
        assertEquals(allowed, result.startsWith("Removed"), result);
        assertEquals(allowed, store.libraryEntries().get(ref).removed());
        if (!allowed) {
            assertNotFoundWithoutCandidates(result);
        }
    }

    private static void assertNotFoundWithoutCandidates(String result) {
        assertTrue(result.startsWith("No document of that name is in your library."), result);
        assertFalse(result.contains("mine/"), result);
    }

    /**
     * Path = <b>REST</b> (WP-5a.5). Identity is the request's principal: verified
     * with authorization on; with it off, nobody — unless the operator opted in
     * with {@code allow-self-asserted} and a principal is still named. Every
     * refusal is a 404, never a 403. An administrator has no access to a user's
     * library over REST and cannot move a user's file into their own library,
     * although the conversation guard admits them to the user's conversation.
     * Search, move and settings are not REST actions in this version.
     */
    @Nested
    @DisplayName("path REST")
    class RestPath {

        /** Who asks, over REST. */
        enum RestActor {
            SELF_ASSERTED_OWNER("alice", false, false), SELF_ASSERTED_OWNER_OPTED_IN("alice", false, true), VERIFIED_OWNER("alice", true,
                    false), NON_MEMBER("bob", true, false), ADMINISTRATOR("admin", true, false), TOKEN_LESS(null, true, false);

            final String principal;
            final boolean authorization;
            final boolean optIn;

            RestActor(String principal, boolean authorization, boolean optIn) {
                this.principal = principal;
                this.authorization = authorization;
                this.optIn = optIn;
            }
        }

        /** What they try, on alice's {@code global} document or alice's upload. */
        enum RestAction {
            LIST, READ, DOWNLOAD, ADD, REMOVE, RESTORE
        }

        /** What happens. */
        enum RestOutcome {
            /** Done. */
            ALLOWED,
            /** 404, nothing changed. */
            NOT_FOUND,
            /** 200 with an empty library: the caller's own, which holds nothing. */
            NOTHING_LISTED
        }

        static Stream<Arguments> restMatrix() {
            List<Arguments> rows = new ArrayList<>();
            for (RestAction action : RestAction.values()) {
                rows.add(Arguments.of(RestActor.SELF_ASSERTED_OWNER, action, RestOutcome.NOT_FOUND));
                rows.add(Arguments.of(RestActor.SELF_ASSERTED_OWNER_OPTED_IN, action, RestOutcome.ALLOWED));
                rows.add(Arguments.of(RestActor.VERIFIED_OWNER, action, RestOutcome.ALLOWED));
                RestOutcome stranger = action == RestAction.LIST ? RestOutcome.NOTHING_LISTED : RestOutcome.NOT_FOUND;
                rows.add(Arguments.of(RestActor.NON_MEMBER, action, stranger));
                rows.add(Arguments.of(RestActor.ADMINISTRATOR, action, stranger));
                rows.add(Arguments.of(RestActor.TOKEN_LESS, action, RestOutcome.NOT_FOUND));
            }
            return rows.stream();
        }

        private RestDocumentLibrary rest(RestActor actor) throws Exception {
            if (actor.optIn) {
                System.setProperty(LibraryIdentity.ALLOW_SELF_ASSERTED, "true");
            }
            ConversationAccessGuard guard = mock(ConversationAccessGuard.class);
            when(guard.authorizationEnabled()).thenReturn(actor.authorization);
            when(guard.callerActor(any())).thenReturn(actor.principal);
            // The real guard: the owner, and any administrator, are admitted; others 403.
            when(guard.requireExistingConversationOwner(any())).thenAnswer(i -> {
                if ("alice".equals(actor.principal) || "admin".equals(actor.principal)) {
                    return "alice";
                }
                throw new ForbiddenException("not the owner");
            });
            var acting = new ConversationMemory(ACTING_CONV, AGENT, 1, "alice");
            acting.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                    List.of(new Attachment("application/pdf", "upload.pdf", 100, NEW_UPLOAD))));
            IConversationMemoryStore memoryStore = mock(IConversationMemoryStore.class);
            when(memoryStore.loadConversationMemorySnapshot(ACTING_CONV)).thenReturn(ConversationMemoryUtilities.convertConversationMemory(acting));
            @SuppressWarnings("unchecked")
            Instance<IAttachmentStore> stores = mock(Instance.class);
            when(stores.isResolvable()).thenReturn(true);
            when(stores.get()).thenReturn(store);
            @SuppressWarnings("unchecked")
            Instance<DocumentJobService> jobs = mock(Instance.class);
            return new RestDocumentLibrary(stores, library, guard, memoryStore, DocumentSettings.of(Map.of(), null), jobs);
        }

        private static int status(ThrowingCall call) {
            try {
                return call.call();
            } catch (WebApplicationException e) {
                return e.getResponse().getStatus();
            }
        }

        @FunctionalInterface
        interface ThrowingCall {
            int call();
        }

        @ParameterizedTest(name = "{0} × {1} → {2}")
        @MethodSource("restMatrix")
        void cell(RestActor actor, RestAction action, RestOutcome expected) throws Exception {
            RestDocumentLibrary rest = rest(actor);
            if (action == RestAction.RESTORE) {
                store.softRemove(LibraryIdentity.ownerKeyOf("alice"), GLOBAL_DOC, Instant.parse("2026-11-01T10:00:00Z"));
            }
            boolean allowed = expected == RestOutcome.ALLOWED;
            int expectedStatus = expected == RestOutcome.NOT_FOUND ? 404 : 200;
            switch (action) {
                case LIST -> {
                    int status = status(() -> {
                        var page = rest.listDocuments(null, null, null, null, null, null);
                        List<String> refs = page.items().stream().map(LibraryDocumentView::ref).toList();
                        assertEquals(allowed, refs.contains(GLOBAL_DOC) && refs.contains(SELF_DOC), refs.toString());
                        assertEquals(allowed ? 2 : 0, page.total());
                        return 200;
                    });
                    assertEquals(expectedStatus, status);
                }
                case READ -> assertEquals(expectedStatus, status(() -> {
                    assertEquals(GLOBAL_DOC, rest.readDocument(GLOBAL_DOC, null).ref());
                    return 200;
                }));
                case DOWNLOAD -> assertEquals(expectedStatus, status(() -> rest.downloadDocument(GLOBAL_DOC, null, null).getStatus()));
                case ADD -> {
                    int status = status(() -> rest.addDocument(new AddLibraryDocumentRequest(ACTING_CONV, NEW_UPLOAD, null, null, null))
                            .getStatus());
                    assertEquals(allowed ? 201 : 404, status);
                    assertEquals(allowed, store.libraryEntries().containsKey(NEW_UPLOAD), "moved only for the owner");
                }
                case REMOVE -> {
                    assertEquals(expectedStatus, status(() -> {
                        rest.removeDocument(GLOBAL_DOC, null);
                        return 200;
                    }));
                    assertEquals(allowed, store.libraryEntries().get(GLOBAL_DOC).removed());
                }
                case RESTORE -> {
                    assertEquals(expectedStatus, status(() -> {
                        rest.restoreDocument(GLOBAL_DOC, null);
                        return 200;
                    }));
                    assertEquals(!allowed, store.libraryEntries().get(GLOBAL_DOC).removed());
                }
            }
        }
    }

    /**
     * Path REST, team actors (WP-5b.1), against the engineering library: read
     * against D§12.2. A member lists, reads and downloads; the contributor or an
     * administrator removes, restores and moves; settings are an administrator's
     * only; a member adds a file of their own conversation (WP-5b.2), an
     * administrator outside the team does not. Everyone else — a non-member, a
     * contributor who left, a self-asserted caller (authorization off makes every
     * caller an "administrator", which must not count), anyone while the team
     * library is off — gets the one 404 and changes nothing.
     */
    @Nested
    @DisplayName("path REST, team actors")
    class TeamRestPath {

        /** Who acts on the engineering library. */
        enum TeamActor {
            CONTRIBUTOR("carol", false, true, true, "engineering", "sales"), MEMBER("dave", false, true, true, "engineering",
                    "sales"), NON_MEMBER("erin", false, true, true, "sales"), CONTRIBUTOR_WHO_LEFT("carol", false, true, true,
                            "sales"), ADMINISTRATOR("root", true, true, true), SELF_ASSERTED_MEMBER("carol", false, false, true, "engineering",
                                    "sales"), TEAM_LIBRARY_OFF("carol", false, true, false, "engineering", "sales");

            final String principal;
            final boolean admin;
            final boolean authorization;
            final boolean enabled;
            final String[] groups;

            TeamActor(String principal, boolean admin, boolean authorization, boolean enabled, String... groups) {
                this.principal = principal;
                this.admin = admin;
                this.authorization = authorization;
                this.enabled = enabled;
                this.groups = groups;
            }
        }

        /** What it tries, on carol's engineering document. */
        enum TeamAction {
            LIST, READ, DOWNLOAD, ADD, REMOVE, RESTORE, MOVE, SETTINGS_READ, SETTINGS_WRITE
        }

        static Stream<Arguments> teamMatrix() {
            List<Arguments> rows = new ArrayList<>();
            for (TeamAction action : TeamAction.values()) {
                boolean view = action == TeamAction.LIST || action == TeamAction.READ || action == TeamAction.DOWNLOAD;
                boolean own = action == TeamAction.REMOVE || action == TeamAction.RESTORE || action == TeamAction.MOVE;
                boolean settings = action == TeamAction.SETTINGS_READ || action == TeamAction.SETTINGS_WRITE;
                // ADD (WP-5b.2) adds carol's own upload: only a verified member adding a file
                // of their own conversation; an administrator outside the team does not add.
                rows.add(Arguments.of(TeamActor.CONTRIBUTOR, action, view || own || action == TeamAction.ADD ? 200 : 404));
                rows.add(Arguments.of(TeamActor.MEMBER, action, view ? 200 : 404));
                rows.add(Arguments.of(TeamActor.ADMINISTRATOR, action, view || own || settings ? 200 : 404));
                rows.add(Arguments.of(TeamActor.NON_MEMBER, action, 404));
                rows.add(Arguments.of(TeamActor.CONTRIBUTOR_WHO_LEFT, action, 404));
                // No team path is reached at all.
                rows.add(Arguments.of(TeamActor.SELF_ASSERTED_MEMBER, action, 404));
                rows.add(Arguments.of(TeamActor.TEAM_LIBRARY_OFF, action, 404));
            }
            return rows.stream();
        }

        @ParameterizedTest(name = "{0} × {1} → {2}")
        @MethodSource("teamMatrix")
        void cell(TeamActor actor, TeamAction action, int expected) throws Exception {
            TeamLibraryRestFixture f = new TeamLibraryRestFixture();
            if (action == TeamAction.RESTORE) {
                f.store.softRemove(TeamLibraryRestFixture.ENG.ownerKey(), TeamLibraryRestFixture.ENG_DOC, Instant.parse("2026-11-01T10:00:00Z"));
            }
            f.as(actor.principal, actor.groups);
            f.admin = actor.admin;
            f.authorization = actor.authorization;
            f.teamLibraryEnabled = actor.enabled;
            RestDocumentLibrary rest = f.rest;
            String team = "team:engineering";
            String doc = TeamLibraryRestFixture.ENG_DOC;
            int status = TeamLibraryRestFixture.status(() -> {
                switch (action) {
                    case LIST -> assertTrue(rest.listDocuments(null, null, null, null, null, team).items().stream()
                            .anyMatch(v -> v.ref().equals(doc)));
                    case READ -> assertEquals(doc, rest.readDocument(doc, team).ref());
                    case DOWNLOAD -> assertEquals(200, rest.downloadDocument(doc, null, team).getStatus());
                    case ADD -> rest.addDocument(new AddLibraryDocumentRequest(TeamLibraryRestFixture.CAROL_CONV, TeamLibraryRestFixture.CAROL_FILE,
                            null, null, team));
                    case REMOVE -> rest.removeDocument(doc, team);
                    case RESTORE -> rest.restoreDocument(doc, team);
                    case MOVE -> rest.moveDocument(doc, team, new MoveLibraryDocumentRequest("sales"));
                    case SETTINGS_READ -> rest.readTeamSettings(team);
                    case SETTINGS_WRITE -> rest.writeTeamSettings(team, new TeamLibrarySettings(null, 10, null, null, false, null));
                }
            });
            assertEquals(expected, status);
            boolean changed = expected == 200;
            var entry = f.store.libraryEntries().get(doc);
            switch (action) {
                case REMOVE -> assertEquals(changed, entry.removed(), "removed only when allowed");
                case RESTORE -> assertEquals(!changed, entry.removed(), "restored only when allowed");
                case MOVE -> assertEquals(changed ? TeamLibraryRestFixture.SALES.ownerKey() : TeamLibraryRestFixture.ENG.ownerKey(),
                        entry.ownerKey(), "moved only when allowed");
                case SETTINGS_WRITE -> assertEquals(changed, !f.settingsRows.isEmpty(), "stored only when allowed");
                case ADD -> assertEquals(changed, f.store.getLibraryEntry(TeamLibraryRestFixture.ENG.ownerKey(), TeamLibraryRestFixture.CAROL_FILE)
                        .isPresent(), "added only when allowed");
                default -> {
                    // Reads change nothing.
                }
            }
        }
    }

    /**
     * An MCP caller with {@code eddi-user} (the library tier), over the real
     * {@link McpDocumentLibraryTools}, around a {@link RestDocumentLibrary}. The
     * role gate runs only where authorization is enforced, as in the deployment.
     */
    private static McpDocumentLibraryTools mcp(RestDocumentLibrary rest, boolean authorization) {
        SecurityIdentity identity = mock(SecurityIdentity.class);
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.hasRole(anyString())).thenAnswer(i -> "eddi-user".equals(i.getArgument(0)));
        return new McpDocumentLibraryTools(rest, mock(AgentOriginatedRequests.class), new JsonSerialization(MAPPER), identity, authorization);
    }

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    /**
     * 404 for a tool error whose code is {@code NOT_FOUND}, 200 for a result; any
     * other error fails the cell.
     */
    private static int mcpStatus(String result) throws Exception {
        if (!result.startsWith("{\"error\":")) {
            return 200;
        }
        String code = MAPPER.readTree(result).path("errorCode").asText();
        assertEquals("NOT_FOUND", code, result);
        return 404;
    }

    private static List<String> mcpRefs(String result) throws Exception {
        List<String> refs = new ArrayList<>();
        for (JsonNode item : MAPPER.readTree(result).path("items")) {
            refs.add(item.path("ref").asText());
        }
        return refs;
    }

    /**
     * Path = <b>MCP</b> (WP-5b.4), personal library: the REST rows, through the MCP
     * tools — list, read, search, add and (soft) remove. Download, restore, move
     * and settings are not MCP actions. Every refusal is the one {@code NOT_FOUND};
     * a stranger's listing and search are their own empty library.
     */
    @Nested
    @DisplayName("path MCP")
    class McpPath {

        enum McpAction {
            LIST, READ, SEARCH, ADD, REMOVE
        }

        static Stream<Arguments> mcpMatrix() {
            List<Arguments> rows = new ArrayList<>();
            for (McpAction action : McpAction.values()) {
                boolean listing = action == McpAction.LIST || action == McpAction.SEARCH;
                rows.add(Arguments.of(RestPath.RestActor.SELF_ASSERTED_OWNER, action, RestPath.RestOutcome.NOT_FOUND));
                rows.add(Arguments.of(RestPath.RestActor.SELF_ASSERTED_OWNER_OPTED_IN, action, RestPath.RestOutcome.ALLOWED));
                rows.add(Arguments.of(RestPath.RestActor.VERIFIED_OWNER, action, RestPath.RestOutcome.ALLOWED));
                RestPath.RestOutcome stranger = listing ? RestPath.RestOutcome.NOTHING_LISTED : RestPath.RestOutcome.NOT_FOUND;
                rows.add(Arguments.of(RestPath.RestActor.NON_MEMBER, action, stranger));
                rows.add(Arguments.of(RestPath.RestActor.ADMINISTRATOR, action, stranger));
                rows.add(Arguments.of(RestPath.RestActor.TOKEN_LESS, action, RestPath.RestOutcome.NOT_FOUND));
            }
            return rows.stream();
        }

        @ParameterizedTest(name = "{0} × {1} → {2}")
        @MethodSource("mcpMatrix")
        void cell(RestPath.RestActor actor, McpAction action, RestPath.RestOutcome expected) throws Exception {
            McpDocumentLibraryTools tools = mcp(new RestPath().rest(actor), actor.authorization);
            boolean allowed = expected == RestPath.RestOutcome.ALLOWED;
            int expectedStatus = expected == RestPath.RestOutcome.NOT_FOUND ? 404 : 200;
            switch (action) {
                case LIST -> {
                    String result = tools.listLibraryDocuments(null, null, null, null, null);
                    assertEquals(expectedStatus, mcpStatus(result), result);
                    if (expectedStatus == 200) {
                        List<String> refs = mcpRefs(result);
                        assertEquals(allowed, refs.contains(GLOBAL_DOC) && refs.contains(SELF_DOC), refs.toString());
                        assertEquals(allowed ? 2 : 0, refs.size());
                    }
                }
                case READ -> {
                    String result = tools.readLibraryDocument(GLOBAL_DOC, null);
                    assertEquals(expectedStatus, mcpStatus(result), result);
                    if (expectedStatus == 200) {
                        assertEquals(GLOBAL_DOC, MAPPER.readTree(result).path("ref").asText());
                    }
                }
                case SEARCH -> {
                    String result = tools.searchLibraryDocument("book", null, null, null);
                    assertEquals(expectedStatus, mcpStatus(result), result);
                    if (expectedStatus == 200) {
                        assertEquals(allowed ? List.of(GLOBAL_DOC) : List.of(), mcpRefs(result));
                    }
                }
                case ADD -> {
                    String result = tools.addLibraryDocument(ACTING_CONV, NEW_UPLOAD, null, null, null);
                    assertEquals(allowed ? 200 : 404, mcpStatus(result), result);
                    assertEquals(allowed, store.libraryEntries().containsKey(NEW_UPLOAD), "moved only for the owner");
                }
                case REMOVE -> {
                    String result = tools.deleteLibraryDocument(GLOBAL_DOC, null);
                    assertEquals(expectedStatus, mcpStatus(result), result);
                    assertEquals(allowed, store.libraryEntries().get(GLOBAL_DOC).removed());
                }
            }
        }
    }

    /**
     * Path MCP, team actors (WP-5b.4): the REST team rows for the actions MCP
     * offers, on the engineering library. A member lists, reads and searches; the
     * contributor or an administrator removes; only a verified member adds (an
     * administrator outside the team does not). Everyone else gets NOT_FOUND and
     * changes nothing.
     */
    @Nested
    @DisplayName("path MCP, team actors")
    class TeamMcpPath {

        enum TeamMcpAction {
            LIST, READ, SEARCH, ADD, REMOVE
        }

        static Stream<Arguments> teamMcpMatrix() {
            List<Arguments> rows = new ArrayList<>();
            for (TeamMcpAction action : TeamMcpAction.values()) {
                boolean view = action == TeamMcpAction.LIST || action == TeamMcpAction.READ || action == TeamMcpAction.SEARCH;
                boolean own = action == TeamMcpAction.REMOVE;
                rows.add(Arguments.of(TeamRestPath.TeamActor.CONTRIBUTOR, action, view || own || action == TeamMcpAction.ADD ? 200 : 404));
                rows.add(Arguments.of(TeamRestPath.TeamActor.MEMBER, action, view ? 200 : 404));
                rows.add(Arguments.of(TeamRestPath.TeamActor.ADMINISTRATOR, action, view || own ? 200 : 404));
                rows.add(Arguments.of(TeamRestPath.TeamActor.NON_MEMBER, action, 404));
                rows.add(Arguments.of(TeamRestPath.TeamActor.CONTRIBUTOR_WHO_LEFT, action, 404));
                rows.add(Arguments.of(TeamRestPath.TeamActor.SELF_ASSERTED_MEMBER, action, 404));
                rows.add(Arguments.of(TeamRestPath.TeamActor.TEAM_LIBRARY_OFF, action, 404));
            }
            return rows.stream();
        }

        @ParameterizedTest(name = "{0} × {1} → {2}")
        @MethodSource("teamMcpMatrix")
        void cell(TeamRestPath.TeamActor actor, TeamMcpAction action, int expected) throws Exception {
            TeamLibraryRestFixture f = new TeamLibraryRestFixture();
            f.as(actor.principal, actor.groups);
            f.admin = actor.admin;
            f.authorization = actor.authorization;
            f.teamLibraryEnabled = actor.enabled;
            McpDocumentLibraryTools tools = mcp(f.rest, actor.authorization);
            String team = "team:engineering";
            String doc = TeamLibraryRestFixture.ENG_DOC;
            String result = switch (action) {
                case LIST -> tools.listLibraryDocuments(team, null, null, null, null);
                case READ -> tools.readLibraryDocument(doc, team);
                case SEARCH -> tools.searchLibraryDocument("handbook", team, null, null);
                case ADD -> tools.addLibraryDocument(TeamLibraryRestFixture.CAROL_CONV, TeamLibraryRestFixture.CAROL_FILE, null, null, team);
                case REMOVE -> tools.deleteLibraryDocument(doc, team);
            };
            assertEquals(expected, mcpStatus(result), result);
            boolean changed = expected == 200;
            switch (action) {
                case LIST, SEARCH -> {
                    if (changed) {
                        assertTrue(mcpRefs(result).contains(doc), result);
                    }
                }
                case READ -> {
                    if (changed) {
                        assertEquals(doc, MAPPER.readTree(result).path("ref").asText());
                    }
                }
                case ADD -> assertEquals(changed, f.store.getLibraryEntry(TeamLibraryRestFixture.ENG.ownerKey(), TeamLibraryRestFixture.CAROL_FILE)
                        .isPresent(), "added only when allowed");
                case REMOVE -> assertEquals(changed, f.store.libraryEntries().get(doc).removed(), "removed only when allowed");
            }
        }
    }
}
