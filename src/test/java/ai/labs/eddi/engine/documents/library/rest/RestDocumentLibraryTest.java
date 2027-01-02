/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.index.DocumentIndexJobs;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.utils.PageBounds;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.ForbiddenException;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer.Form;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code /documentlibrary} (WP-5a.5): identity, promotion from a conversation,
 * paging, soft removal, downloads with ranges and their safe headers, and the
 * shape of what leaves the server. The authorization matrix, path REST, is in
 * {@code DocumentLibraryAuthorizationMatrixTest}.
 */
@DisplayName("REST /documentlibrary")
class RestDocumentLibraryTest {

    private static final String ALICE_CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String BOB_CONV = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";
    private static final String PDF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String SVG = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String NOTES = "6560a1b2c3d4e5f6a7b8c9d2";
    private static final String BOBS = "6560a1b2c3d4e5f6a7b8c9d3";
    private static final byte[] PDF_BYTES = "%PDF-1.7 the annual report".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SVG_BYTES = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>"
            .getBytes(StandardCharsets.US_ASCII);

    /** The fifteen keys a library document may carry, and nothing else. */
    static final Set<String> VIEW_KEYS = Set.of("ref", "name", "title", "scope", "team", "agentId", "mimeType", "sizeBytes", "pageCount",
            "processingState", "savedAt", "lastAccessedAt", "removedAt", "expiresAt", "contributedBy");

    private InMemoryAttachmentStore store;
    private ConversationAccessGuard guard;
    private IConversationMemoryStore memoryStore;
    private Instance<DocumentJobService> jobs;
    private RestDocumentLibrary rest;
    private String principal;
    private boolean authorization;
    private final Map<String, ConversationMemory> conversations = new HashMap<>();
    private final Map<String, String> owners = new HashMap<>();

    private DocumentLibraryService libraryService;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryAttachmentStore().put(PDF, "annual-report.pdf", "application/pdf", PDF_BYTES, ALICE_CONV)
                .put(SVG, "drawing.svg", "image/svg+xml", SVG_BYTES, ALICE_CONV)
                .put(NOTES, "notes.pdf", "application/pdf", PDF_BYTES, ALICE_CONV)
                .put(BOBS, "bobs.pdf", "application/pdf", PDF_BYTES, BOB_CONV);
        conversation(ALICE_CONV, "alice", PDF, SVG, NOTES);
        conversation(BOB_CONV, "bob", BOBS);
        principal = "alice";
        authorization = true;

        guard = mock(ConversationAccessGuard.class);
        when(guard.authorizationEnabled()).thenAnswer(i -> authorization);
        when(guard.callerActor(any())).thenAnswer(i -> principal);
        when(guard.requireExistingConversationOwner(any())).thenAnswer(i -> {
            String owner = owners.get(i.<String>getArgument(0));
            if (owner == null) {
                throw new NotFoundException();
            }
            if (!owner.equals(principal) && !"admin".equals(principal)) {
                throw new ForbiddenException("not yours");
            }
            return owner;
        });
        memoryStore = mock(IConversationMemoryStore.class);
        when(memoryStore.loadConversationMemorySnapshot(any()))
                .thenAnswer(i -> ConversationMemoryUtilities.convertConversationMemory(conversations.get(i.<String>getArgument(0))));
        @SuppressWarnings("unchecked")
        Instance<IAttachmentStore> stores = mock(Instance.class);
        when(stores.isResolvable()).thenReturn(true);
        when(stores.get()).thenReturn(store);
        @SuppressWarnings("unchecked")
        Instance<DocumentJobService> jobInstance = mock(Instance.class);
        jobs = jobInstance;
        when(jobs.isResolvable()).thenReturn(false);
        libraryService = new DocumentLibraryService(store, null);
        libraryService.useConversationStore(memoryStore);
        rest = new RestDocumentLibrary(stores, libraryService, guard, memoryStore,
                DocumentSettings.of(Map.of(), null), jobs);
    }

    @AfterEach
    void clearProperties() {
        System.clearProperty(LibraryIdentity.ALLOW_SELF_ASSERTED);
        System.clearProperty(DocumentSettings.LIBRARY_ALLOWED_SCOPES);
    }

    private void conversation(String id, String user, String... files) {
        var memory = new ConversationMemory(id, AGENT, 1, user);
        List<Attachment> attachments = new ArrayList<>();
        for (String ref : files) {
            attachments.add(new Attachment("application/pdf", ref + ".pdf", 10, ref));
        }
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), attachments));
        conversations.put(id, memory);
        owners.put(id, user);
    }

    private Response add(String conversationId, String ref, String scope, String title) {
        return rest.addDocument(new AddLibraryDocumentRequest(conversationId, ref, scope, title, null));
    }

    private static int status(Runnable call) {
        try {
            call.run();
            return 200;
        } catch (WebApplicationException e) {
            return e.getResponse().getStatus();
        }
    }

    private static String code(WebApplicationException e) {
        return String.valueOf(((Map<?, ?>) e.getResponse().getEntity()).get("code"));
    }

    private static byte[] body(Response response) throws Exception {
        var out = new ByteArrayOutputStream();
        ((StreamingOutput) response.getEntity()).write(out);
        return out.toByteArray();
    }

    // ------------------------------------------------------------------ identity

    @Nested
    @DisplayName("identity")
    class Identity {

        @Test
        @DisplayName("with authorization off there is no library: every path answers 404")
        void authorizationOffIsNotFound() {
            add(ALICE_CONV, PDF, "global", null);
            authorization = false;

            assertEquals(404, status(() -> rest.listDocuments(null, null, null, null, null, null)));
            assertEquals(404, status(() -> rest.readDocument(PDF, null)));
            assertEquals(404, status(() -> rest.downloadDocument(PDF, null, null)));
            assertEquals(404, status(() -> rest.removeDocument(PDF, null)));
            assertEquals(404, status(() -> add(ALICE_CONV, NOTES, null, null)));
            assertFalse(store.libraryEntries().containsKey(NOTES));
            assertNull(store.libraryEntries().get(PDF).removedAt());
        }

        @Test
        @DisplayName("allow-self-asserted opens it to a named principal with authorization off")
        void selfAssertedOptIn() {
            authorization = false;
            System.setProperty(LibraryIdentity.ALLOW_SELF_ASSERTED, "true");

            assertEquals(201, add(ALICE_CONV, PDF, "global", null).getStatus());
            assertEquals(1, rest.listDocuments(null, null, null, null, null, null).total());
        }

        @Test
        @DisplayName("a request without a principal has no library")
        void noPrincipal() {
            principal = null;
            assertEquals(404, status(() -> rest.listDocuments(null, null, null, null, null, null)));
        }

        @Test
        @DisplayName("every 404 carries the same body, whatever the reason")
        void oneNotFound() {
            add(ALICE_CONV, PDF, "global", null);
            var unknown = assertThrows(WebApplicationException.class, () -> rest.readDocument("6560a1b2c3d4e5f6a7b8ffff", null));
            principal = "bob";
            var foreign = assertThrows(WebApplicationException.class, () -> rest.readDocument(PDF, null));
            principal = null;
            var nobody = assertThrows(WebApplicationException.class, () -> rest.readDocument(PDF, null));
            for (var e : List.of(unknown, foreign, nobody)) {
                assertEquals(404, e.getResponse().getStatus());
                assertEquals(Map.of("error", "Not found", "code", "NOT_FOUND"), e.getResponse().getEntity());
            }
        }
    }

    // ------------------------------------------------------------------ add

    @Nested
    @DisplayName("POST /documentlibrary/documents")
    class Add {

        @Test
        @DisplayName("moves the caller's file into the caller's library and answers 201 with its view")
        void saves() {
            Response response = add(ALICE_CONV, PDF, null, "Annual Report 2025");

            assertEquals(201, response.getStatus());
            assertEquals("/documentlibrary/documents/" + PDF, response.getLocation().toString());
            var view = (LibraryDocumentView) response.getEntity();
            assertEquals("mine/annual-report-2025", view.name());
            assertEquals("Annual Report 2025", view.title());
            assertEquals("self", view.scope());
            assertEquals(AGENT, view.agentId(), "self: the conversation's agent");
            LibraryEntry entry = store.libraryEntries().get(PDF);
            assertEquals(LibraryIdentity.ownerKeyOf("alice"), entry.ownerKey());
            assertEquals(OwnerScope.USER, entry.scope());
            assertTrue(store.isGranted(PDF, ALICE_CONV), "the conversation keeps reading it");
        }

        @Test
        @DisplayName("a turn still running may be deciding on the file: 503, and nothing moves")
        void turnRunning() {
            conversations.get(ALICE_CONV).setConversationState(ConversationState.IN_PROGRESS);

            assertEquals(503, status(() -> add(ALICE_CONV, PDF, null, null)));
            assertNull(store.libraryEntries().get(PDF));
        }

        @Test
        @DisplayName("a file of a conversation an A2A peer reached never reaches the library: 409, and nothing moves")
        void a2aPeerConversation() {
            conversations.get(ALICE_CONV).setA2aPeer(true);

            var e = assertThrows(WebApplicationException.class, () -> add(ALICE_CONV, PDF, null, null));
            assertEquals(409, e.getResponse().getStatus());
            assertEquals("A2A_CONVERSATION", code(e));
            assertNull(store.libraryEntries().get(PDF));
        }

        @Test
        @DisplayName("a peer mark stored after the memory was loaded is still a 409, and nothing moves")
        void a2aPeerMarkStoredMeanwhile() {
            when(memoryStore.isA2aPeer(ALICE_CONV)).thenReturn(true);

            var e = assertThrows(WebApplicationException.class, () -> add(ALICE_CONV, PDF, null, null));
            assertEquals(409, e.getResponse().getStatus());
            assertEquals("A2A_CONVERSATION", code(e));
            assertNull(store.libraryEntries().get(PDF));
        }

        @Test
        @DisplayName("global has no agent; a blank title takes the file name")
        void globalAndFileName() {
            var view = (LibraryDocumentView) add(ALICE_CONV, PDF, "global", "  ").getEntity();
            assertEquals("global", view.scope());
            assertNull(view.agentId());
            assertEquals("annual-report.pdf", view.title());
            assertEquals("mine/annual-report", view.name());
        }

        @Test
        @DisplayName("refuses a file withheld on the latest turn with 409 and moves nothing")
        void withheldOnTheLatestTurn() {
            conversations.get(ALICE_CONV).getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "guard", true));

            var e = assertThrows(WebApplicationException.class, () -> add(ALICE_CONV, PDF, null, null));
            assertEquals(409, e.getResponse().getStatus());
            assertEquals("WITHHELD", code(e));
            assertFalse(store.libraryEntries().containsKey(PDF));
            assertFalse(e.getResponse().getEntity().toString().contains(PDF), "the message names no reference");
        }

        @Test
        @DisplayName("refuses a file withheld on an earlier turn")
        void withheldEarlier() {
            ConversationMemory memory = conversations.get(ALICE_CONV);
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "guard", true));
            memory.startNextStep();

            assertEquals(409, status(() -> add(ALICE_CONV, PDF, null, null)));
            assertFalse(store.libraryEntries().containsKey(PDF));
        }

        @Test
        @DisplayName("another user's conversation is 404, and nothing moves")
        void anotherUsersConversation() {
            assertEquals(404, status(() -> add(BOB_CONV, BOBS, null, null)));
            assertFalse(store.libraryEntries().containsKey(BOBS));
        }

        @Test
        @DisplayName("an administrator, admitted to a user's conversation, cannot take its file into their own library")
        void administratorCannotTakeAUsersFile() {
            principal = "admin";
            assertEquals(404, status(() -> add(ALICE_CONV, PDF, null, null)));
            assertFalse(store.libraryEntries().containsKey(PDF));
        }

        @Test
        @DisplayName("an unknown conversation is 404")
        void unknownConversation() {
            assertEquals(404, status(() -> add("64b7f0c2a1d3e4f5a6b7ffff", PDF, null, null)));
        }

        @Test
        @DisplayName("a file that is not in the named conversation is 404 — even the caller's own from elsewhere")
        void fileOfAnotherConversation() {
            conversation("64b7f0c2a1d3e4f5a6b7c8db", "alice");
            assertEquals(404, status(() -> add("64b7f0c2a1d3e4f5a6b7c8db", PDF, null, null)));
            assertEquals(404, status(() -> add(ALICE_CONV, BOBS, null, null)));
            assertFalse(store.libraryEntries().containsKey(PDF));
            assertFalse(store.libraryEntries().containsKey(BOBS));
        }

        @Test
        @DisplayName("a file already in the library is 404 the second time")
        void onlyOnce() {
            add(ALICE_CONV, PDF, null, null);
            assertEquals(404, status(() -> add(ALICE_CONV, PDF, null, null)));
        }

        @Test
        @DisplayName("every refusal on the add path is the one 404 body — unknown, foreign, administrator, saved already")
        void oneNotFoundBodyOnAdd() {
            add(ALICE_CONV, PDF, null, null);
            List<WebApplicationException> refusals = new ArrayList<>();
            refusals.add(assertThrows(WebApplicationException.class, () -> add("64b7f0c2a1d3e4f5a6b7ffff", NOTES, null, null)));
            refusals.add(assertThrows(WebApplicationException.class, () -> add(BOB_CONV, BOBS, null, null)));
            refusals.add(assertThrows(WebApplicationException.class, () -> add(ALICE_CONV, PDF, null, null)));
            principal = "admin";
            refusals.add(assertThrows(WebApplicationException.class, () -> add(ALICE_CONV, NOTES, null, null)));
            for (var e : refusals) {
                assertEquals(404, e.getResponse().getStatus());
                assertEquals(Map.of("error", "Not found", "code", "NOT_FOUND"), e.getResponse().getEntity());
            }
            assertFalse(store.libraryEntries().containsKey(NOTES));
        }

        @Test
        @DisplayName("a full library answers 409 with the numbers")
        void full() {
            store.libraryMaxDocuments(1);
            add(ALICE_CONV, PDF, null, null);
            var e = assertThrows(WebApplicationException.class, () -> add(ALICE_CONV, NOTES, null, null));
            assertEquals(409, e.getResponse().getStatus());
            assertEquals("LIBRARY_FULL", code(e));
        }

        @Test
        @DisplayName("a large PDF that is not read answers 409, with a code of its own when its reading is not allowed")
        void notRead() {
            DocumentProcessing processing = mock(DocumentProcessing.class);
            when(processing.available()).thenReturn(true);
            when(processing.status(PDF)).thenReturn(new Status(Phase.NOT_STARTED, 0, null, List.of(), "not started."));
            when(processing.request(eq(PDF), eq(ALICE_CONV), any())).thenReturn(new Status(Phase.QUEUED, 0, null, List.of(), "queued."),
                    new Status(Phase.UNAVAILABLE, 0, null, List.of(), "restricted."));
            when(processing.restricted(any())).thenReturn(true);
            libraryService.withProcessing(processing, 0);
            for (String code : List.of("STILL_READING", "PROCESSING_RESTRICTED")) {
                var e = assertThrows(WebApplicationException.class, () -> add(ALICE_CONV, PDF, null, null));
                assertEquals(409, e.getResponse().getStatus());
                assertEquals(code, code(e));
            }
        }

        @ParameterizedTest(name = "scope={0}, team={1} → {2}")
        @CsvSource(nullValues = "null", value = {"team,null,TEAM_REQUIRED", "everyone,null,UNKNOWN_SCOPE"})
        @DisplayName("scope=team without a team and unknown scopes are 400")
        void badScopes(String scope, String team, String expected) {
            var e = assertThrows(WebApplicationException.class,
                    () -> rest.addDocument(new AddLibraryDocumentRequest(ALICE_CONV, PDF, scope, null, team)));
            assertEquals(400, e.getResponse().getStatus());
            assertEquals(expected, code(e));
            assertFalse(store.libraryEntries().containsKey(PDF));
        }

        @Test
        @DisplayName("a team add where there are no team libraries is the one 404")
        void teamWithoutTeamLibraries() {
            var e = assertThrows(WebApplicationException.class,
                    () -> rest.addDocument(new AddLibraryDocumentRequest(ALICE_CONV, PDF, null, null, "finance")));
            assertEquals(404, e.getResponse().getStatus());
            assertFalse(store.libraryEntries().containsKey(PDF));
        }

        @Test
        @DisplayName("a scope the deployment does not offer is 400")
        void scopeNotOffered() {
            System.setProperty(DocumentSettings.LIBRARY_ALLOWED_SCOPES, "self");
            var e = assertThrows(WebApplicationException.class, () -> add(ALICE_CONV, PDF, "global", null));
            assertEquals(400, e.getResponse().getStatus());
            assertEquals("SCOPE_NOT_OFFERED", code(e));
        }

        @Test
        @DisplayName("a request without conversation or file is 400")
        void missingFields() {
            assertEquals(400, status(() -> rest.addDocument(null)));
            assertEquals(400, status(() -> add(ALICE_CONV, " ", null, null)));
            assertEquals(400, status(() -> add(null, PDF, null, null)));
        }
    }

    // ------------------------------------------------------------------ list

    @Test
    @DisplayName("a title is found whichever way Unicode writes it")
    void otherUnicodeSpelling() {
        add(ALICE_CONV, PDF, "global", Normalizer.normalize("Prüfbericht", Form.NFD));
        add(ALICE_CONV, NOTES, "global", "Prüfplan");
        for (String query : List.of("prüf", Normalizer.normalize("PRÜF", Form.NFD))) {
            assertEquals(2, rest.listDocuments(null, query, null, null, null, null).total(), query);
        }
    }

    @Nested
    @DisplayName("GET /documentlibrary/documents")
    class Listing {

        @BeforeEach
        void saveThree() {
            add(ALICE_CONV, PDF, "global", "Annual Report");
            add(ALICE_CONV, SVG, "self", "Drawing");
            add(ALICE_CONV, NOTES, "global", "Meeting notes");
        }

        @Test
        @DisplayName("pages through the library; total counts every match")
        void pages() {
            var first = rest.listDocuments(null, null, null, 0, 2, null);
            assertEquals(2, first.items().size());
            assertEquals(3, first.total());
            var second = rest.listDocuments(null, null, null, 2, 2, null);
            assertEquals(1, second.items().size());
            assertEquals(3, second.total());
            assertEquals(0, rest.listDocuments(null, null, null, 10, 2, null).items().size());
        }

        @Test
        @DisplayName("the limit is clamped to eddi.rest.listing.max-limit, a missing one is 50, a negative offset is 0")
        void clamps() {
            var huge = rest.listDocuments(null, null, null, -5, Integer.MAX_VALUE, null);
            assertEquals(PageBounds.maxLimit(), huge.limit());
            assertEquals(0, huge.offset());
            assertEquals(3, huge.items().size());
            assertEquals(IRestDocumentLibrary.DEFAULT_LIMIT, rest.listDocuments(null, null, null, null, null, null).limit());
            assertEquals(IRestDocumentLibrary.DEFAULT_LIMIT, rest.listDocuments(null, null, null, null, 0, null).limit());
        }

        @Test
        @DisplayName("a search over a library longer than the scan bound says it was truncated")
        void truncatedScan() throws Exception {
            IAttachmentStore big = mock(IAttachmentStore.class);
            when(big.listByOwner(any(), any(), anyBoolean(), anyInt(), anyInt())).thenAnswer(inv -> {
                int offset = inv.getArgument(3);
                int count = inv.getArgument(4);
                List<LibraryEntry> page = new ArrayList<>();
                for (int i = offset; i < Math.min(offset + count, RestDocumentLibrary.MAX_SCANNED + 5); i++) {
                    page.add(new LibraryEntry("ref" + i, "Title " + i, "slug-" + i, OwnerScope.USER, "key", null, null, "f" + i + ".pdf",
                            "application/pdf", 1, null, Instant.now(), Instant.now(), null, null));
                }
                return page;
            });
            @SuppressWarnings("unchecked")
            Instance<IAttachmentStore> stores = mock(Instance.class);
            when(stores.isResolvable()).thenReturn(true);
            when(stores.get()).thenReturn(big);
            var bigRest = new RestDocumentLibrary(stores, new DocumentLibraryService(store, null), guard, memoryStore,
                    DocumentSettings.of(Map.of(), null), jobs);

            var page = bigRest.listDocuments(null, "no-such-title", null, null, null, null);

            assertEquals(0, page.total());
            assertTrue(page.truncated(), "the search covered only what was scanned");
            assertFalse(rest.listDocuments(null, null, null, null, null, null).truncated());
        }

        @Test
        @DisplayName("query matches title, name or file name; scope filters")
        void filters() {
            assertEquals(List.of(NOTES), refs(rest.listDocuments(null, "MEETING", null, null, null, null)));
            assertEquals(List.of(PDF), refs(rest.listDocuments(null, "annual-report.pdf", null, null, null, null)));
            assertEquals(List.of(SVG), refs(rest.listDocuments("self", null, null, null, null, null)));
            assertEquals(2, rest.listDocuments("global", null, null, null, null, null).total());
            assertEquals(400, status(() -> rest.listDocuments("team", null, null, null, null, null)));
        }

        @Test
        @DisplayName("removed documents are listed only on request")
        void removed() {
            rest.removeDocument(PDF, null);
            assertFalse(refs(rest.listDocuments(null, null, null, null, null, null)).contains(PDF));
            assertTrue(refs(rest.listDocuments(null, null, true, null, null, null)).contains(PDF));
        }

        @Test
        @DisplayName("another user sees an empty library, not alice's")
        void anotherUser() {
            principal = "bob";
            assertEquals(0, rest.listDocuments(null, null, true, null, null, null).total());
            principal = "admin";
            assertEquals(0, rest.listDocuments(null, null, true, null, null, null).total());
        }

        private List<String> refs(LibraryDocumentPage page) {
            return page.items().stream().map(LibraryDocumentView::ref).toList();
        }
    }

    // ------------------------------------------------------------------ one

    @Nested
    @DisplayName("GET, DELETE, restore")
    class One {

        @BeforeEach
        void savePdf() {
            add(ALICE_CONV, PDF, "global", "Annual Report");
        }

        @Test
        @DisplayName("removal is soft, repeatable, and undone by restore")
        void softRemoveAndRestore() {
            var removed = rest.removeDocument(PDF, null);
            assertNotNull(removed.removedAt());
            assertNotNull(store.libraryEntries().get(PDF), "nothing is deleted");
            assertEquals(removed.removedAt(), rest.removeDocument(PDF, null).removedAt(), "removing again changes nothing");
            assertNotNull(rest.readDocument(PDF, null).removedAt(), "a removed document can still be read");

            assertNull(rest.restoreDocument(PDF, null).removedAt());
            assertNull(rest.restoreDocument(PDF, null).removedAt(), "restoring again changes nothing");
        }

        @Test
        @DisplayName("another user cannot read, remove or restore it")
        void anotherUser() {
            principal = "bob";
            assertEquals(404, status(() -> rest.readDocument(PDF, null)));
            assertEquals(404, status(() -> rest.removeDocument(PDF, null)));
            principal = "alice";
            rest.removeDocument(PDF, null);
            principal = "bob";
            assertEquals(404, status(() -> rest.restoreDocument(PDF, null)));
            assertNotNull(store.libraryEntries().get(PDF).removedAt());
        }

        @Test
        @DisplayName("expiresAt is the last opening plus the deployment's retention")
        void expires() {
            var view = rest.readDocument(PDF, null);
            assertEquals(view.lastAccessedAt().plus(Duration.ofDays(365)), view.expiresAt());
        }

        @Test
        @DisplayName("a removed document expires when the purge deletes it: its removal plus the grace days")
        void removedExpiresAfterGrace() {
            var removed = rest.removeDocument(PDF, null);
            assertEquals(removed.removedAt().plus(Duration.ofDays(30)), removed.expiresAt());
            var restored = rest.restoreDocument(PDF, null);
            assertEquals(restored.lastAccessedAt().plus(Duration.ofDays(365)), restored.expiresAt(), "restoring brings retention back");
        }

        @Test
        @DisplayName("processingState is the newest job's state, else none")
        void processingState() {
            assertEquals("none", rest.readDocument(PDF, null).processingState());
            DocumentJobService service = mock(DocumentJobService.class);
            DocumentJob job = mock(DocumentJob.class);
            when(job.state()).thenReturn(DocumentJob.State.RUNNING);
            when(service.statusOfRootWithout(PDF, DocumentProcessing.NOT_READING)).thenReturn(List.of(job));
            when(jobs.isResolvable()).thenReturn(true);
            when(jobs.get()).thenReturn(service);
            assertEquals("running", rest.readDocument(PDF, null).processingState());

            // A failed semantic index, newest, says nothing about the document.
            DocumentJob index = mock(DocumentJob.class);
            when(index.stages()).thenReturn(DocumentIndexJobs.STAGES);
            when(index.state()).thenReturn(DocumentJob.State.FAILED);
            when(service.statusOfRootWithout(PDF, DocumentProcessing.NOT_READING)).thenReturn(List.of(job));
            assertEquals("running", rest.readDocument(PDF, null).processingState());
            when(service.statusOfRootWithout(PDF, DocumentProcessing.NOT_READING)).thenReturn(List.of());
            assertEquals("none", rest.readDocument(PDF, null).processingState());
        }

        @Test
        @DisplayName("a failed summary, newest, does not make the document look failed")
        void failedSummaryIsNotTheDocuments() {
            DocumentJobService service = mock(DocumentJobService.class);
            DocumentJob reading = mock(DocumentJob.class);
            when(reading.state()).thenReturn(DocumentJob.State.READY);
            DocumentJob summary = mock(DocumentJob.class);
            when(summary.stages()).thenReturn(DocumentSummaryService.STAGES);
            when(summary.state()).thenReturn(DocumentJob.State.FAILED);
            when(service.statusOfRootWithout(PDF, DocumentProcessing.NOT_READING)).thenReturn(List.of(reading));
            when(jobs.isResolvable()).thenReturn(true);
            when(jobs.get()).thenReturn(service);
            assertEquals("ready", rest.readDocument(PDF, null).processingState());
            when(service.statusOfRootWithout(PDF, DocumentProcessing.NOT_READING)).thenReturn(List.of());
            assertEquals("none", rest.readDocument(PDF, null).processingState());
        }

        @Test
        @DisplayName("a failing job store leaves processingState out and does not fail the listing")
        void failingJobStore() {
            DocumentJobService service = mock(DocumentJobService.class);
            when(service.statusOfRootWithout(any(), any())).thenThrow(new IllegalStateException("job store down"));
            when(jobs.isResolvable()).thenReturn(true);
            when(jobs.get()).thenReturn(service);
            var page = rest.listDocuments(null, null, null, null, null, null);
            assertEquals(1, page.items().size());
            assertNull(page.items().get(0).processingState());
        }
    }

    // ------------------------------------------------------------------ content

    @Nested
    @DisplayName("GET /documentlibrary/documents/{ref}/content")
    class Content {

        @BeforeEach
        void saveBoth() {
            add(ALICE_CONV, PDF, "global", null);
            add(ALICE_CONV, SVG, "global", null);
        }

        private void assertSafeHeaders(Response response, String expectedFilename) {
            assertTrue(String.valueOf(response.getHeaderString("Content-Disposition")).startsWith("attachment;"),
                    "always an attachment: " + response.getHeaderString("Content-Disposition"));
            assertTrue(response.getHeaderString("Content-Disposition").contains("filename=\"" + expectedFilename + "\""));
            assertEquals("nosniff", response.getHeaderString("X-Content-Type-Options"));
            assertEquals(RestDocumentLibrary.CONTENT_CSP, response.getHeaderString("Content-Security-Policy"));
        }

        @Test
        @DisplayName("200: the whole document, as an attachment, nosniff")
        void whole() throws Exception {
            Response response = rest.downloadDocument(PDF, null, null);
            assertEquals(200, response.getStatus());
            assertSafeHeaders(response, "annual-report.pdf");
            assertEquals("application/pdf", response.getMediaType().toString());
            assertEquals(String.valueOf(PDF_BYTES.length), response.getHeaderString("Content-Length"));
            assertArrayEquals(PDF_BYTES, body(response));
        }

        @Test
        @DisplayName("an SVG is never rendered: attachment, nosniff and a sandbox CSP")
        void svg() throws Exception {
            Response response = rest.downloadDocument(SVG, null, null);
            assertSafeHeaders(response, "drawing.svg");
            assertArrayEquals(SVG_BYTES, body(response));
        }

        @ParameterizedTest(name = "{0} → bytes {1}-{2}")
        @CsvSource({"bytes=0-3,0,3", "bytes=9-,9,25", "bytes=-6,20,25", "bytes=20-1000,20,25", "BYTES=1-1,1,1", "bytes=-1000,0,25"})
        @DisplayName("206: one range, with its Content-Range and the safe headers")
        void range(String header, long start, long end) throws Exception {
            Response response = rest.downloadDocument(PDF, header, null);
            assertEquals(206, response.getStatus());
            assertSafeHeaders(response, "annual-report.pdf");
            assertEquals("bytes " + start + "-" + end + "/" + PDF_BYTES.length, response.getHeaderString("Content-Range"));
            byte[] expected = Arrays.copyOfRange(PDF_BYTES, (int) start, (int) end + 1);
            assertArrayEquals(expected, body(response));
            assertEquals(String.valueOf(expected.length), response.getHeaderString("Content-Length"));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"bytes=26-", "bytes=26-30", "bytes=-0", "bytes=99999999999999999999-"})
        @DisplayName("416: a range past the end, with bytes */size and the safe headers")
        void unsatisfiable(String header) {
            Response response = rest.downloadDocument(PDF, header, null);
            assertEquals(416, response.getStatus());
            assertEquals("bytes */" + PDF_BYTES.length, response.getHeaderString("Content-Range"));
            assertSafeHeaders(response, "annual-report.pdf");
            assertNull(response.getEntity());
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"bytes=0-1,4-5", "items=0-3", "bytes=5-2", "bytes=9223372036854775809-9223372036854775808", "bytes=abc", "bytes=",
                "bytes=1"})
        @DisplayName("several ranges or a malformed header: the whole document")
        void ignored(String header) throws Exception {
            Response response = rest.downloadDocument(PDF, header, null);
            assertEquals(200, response.getStatus());
            assertSafeHeaders(response, "annual-report.pdf");
            assertArrayEquals(PDF_BYTES, body(response));
        }

        @Test
        @DisplayName("a document purged after the lookup is the uniform 404, not a failure after the status")
        void purgedMeanwhile() throws Exception {
            IAttachmentStore gone = spy(store);
            doThrow(new IAttachmentStore.AttachmentNotFoundException("gone")).when(gone).openLibraryRange(any(), any(), anyLong(), anyLong());
            @SuppressWarnings("unchecked")
            Instance<IAttachmentStore> stores = mock(Instance.class);
            when(stores.isResolvable()).thenReturn(true);
            when(stores.get()).thenReturn(gone);
            var goneRest = new RestDocumentLibrary(stores, new DocumentLibraryService(store, null), guard, memoryStore,
                    DocumentSettings.of(Map.of(), null), jobs);

            assertEquals(404, status(() -> goneRest.downloadDocument(PDF, null, null)));
        }

        @Test
        @DisplayName("a document whose bytes are gone is an error, not a 200 that breaks off")
        void bytesGone() throws Exception {
            for (Exception lost : List.of(new IOException("no chunk"), new IllegalStateException("no chunk"))) {
                var closed = new AtomicBoolean();
                IAttachmentStore broken = spy(store);
                doReturn(new InputStream() {
                    @Override
                    public int read() throws IOException {
                        if (lost instanceof IOException io) {
                            throw io;
                        }
                        throw (RuntimeException) lost;
                    }

                    @Override
                    public void close() {
                        closed.set(true);
                    }
                }).when(broken).openLibraryRange(any(), any(), anyLong(), anyLong());
                @SuppressWarnings("unchecked")
                Instance<IAttachmentStore> stores = mock(Instance.class);
                when(stores.isResolvable()).thenReturn(true);
                when(stores.get()).thenReturn(broken);
                var brokenRest = new RestDocumentLibrary(stores, new DocumentLibraryService(store, null), guard, memoryStore,
                        DocumentSettings.of(Map.of(), null), jobs);

                assertEquals(503, status(() -> brokenRest.downloadDocument(PDF, null, null)));
                assertTrue(closed.get(), "the stream is closed");
            }
        }

        @Test
        @DisplayName("the end of the request closes the stored stream when the body is never written, as for a HEAD request")
        void bodyNeverWritten() throws Exception {
            var closed = new AtomicBoolean();
            IAttachmentStore watched = spy(store);
            doReturn(new ByteArrayInputStream(PDF_BYTES) {
                @Override
                public void close() {
                    closed.set(true);
                }
            }).when(watched).openLibraryRange(any(), any(), anyLong(), anyLong());
            @SuppressWarnings("unchecked")
            Instance<IAttachmentStore> stores = mock(Instance.class);
            when(stores.isResolvable()).thenReturn(true);
            when(stores.get()).thenReturn(watched);
            var watchedRest = new RestDocumentLibrary(stores, new DocumentLibraryService(store, null), guard, memoryStore,
                    DocumentSettings.of(Map.of(), null), jobs);
            List<Closeable> atTheEnd = new ArrayList<>();
            watchedRest.closer = atTheEnd::add;

            assertEquals(200, watchedRest.downloadDocument(PDF, null, null).getStatus());
            assertFalse(closed.get(), "still to be sent");
            assertEquals(1, atTheEnd.size());
            atTheEnd.getFirst().close();
            assertTrue(closed.get());
        }

        @Test
        @DisplayName("a removed document cannot be downloaded until restored")
        void removed() {
            rest.removeDocument(PDF, null);
            assertEquals(404, status(() -> rest.downloadDocument(PDF, null, null)));
            rest.restoreDocument(PDF, null);
            assertEquals(200, rest.downloadDocument(PDF, null, null).getStatus());
        }

        @Test
        @DisplayName("another user's document, and a conversation file, are 404")
        void notTheCallers() {
            principal = "bob";
            assertEquals(404, status(() -> rest.downloadDocument(PDF, null, null)));
            assertEquals(404, status(() -> rest.downloadDocument(BOBS, null, null)), "a conversation's file is no library document");
        }

        @Test
        @DisplayName("a download is not an opening: retention does not restart")
        void doesNotTouch() throws Exception {
            Instant before = store.libraryEntries().get(PDF).lastAccessedAt();
            body(rest.downloadDocument(PDF, null, null));
            assertEquals(before, store.libraryEntries().get(PDF).lastAccessedAt());
        }

        @Test
        @DisplayName("the file name cannot break out of the header")
        void dispositionIsSafe() {
            String header = RestDocumentLibrary.contentDisposition("a\"b\\c\r\nX-Evil: 1 ü.pdf");
            assertFalse(header.contains("\r") || header.contains("\n"));
            assertTrue(header.startsWith("attachment; filename=\"a_b_c__X-Evil: 1 _.pdf\"; filename*=UTF-8''"), header);
            assertTrue(header.endsWith("%C3%BC.pdf"), header);
            assertEquals("attachment; filename=\"document\"; filename*=UTF-8''document", RestDocumentLibrary.contentDisposition(null));
        }
    }

    // ------------------------------------------------------------------ shape

    @Nested
    @DisplayName("what leaves the server")
    class Shape {

        private final ObjectMapper mapper = mapper();

        private static ObjectMapper mapper() {
            ObjectMapper m = new ObjectMapper();
            new SerializationCustomizer(false).customize(m);
            return m;
        }

        private static Set<String> keys(JsonNode node) {
            Set<String> keys = new TreeSet<>();
            for (Iterator<String> it = node.fieldNames(); it.hasNext();) {
                keys.add(it.next());
            }
            return keys;
        }

        @Test
        @DisplayName("a fully populated view has exactly the fifteen keys — no owner key, tenant or derived reference")
        void allowList() throws Exception {
            var full = new LibraryDocumentView("r", "mine/x", "X", "team", "finance", "agent", "application/pdf", 1, 2, "ready",
                    Instant.EPOCH, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH, "someone");
            assertEquals(new TreeSet<>(VIEW_KEYS), keys(mapper.valueToTree(full)));
            assertEquals(15, VIEW_KEYS.size());
            assertEquals(15, LibraryDocumentView.class.getRecordComponents().length, "a new component needs this allow-list updated");
        }

        @Test
        @DisplayName("a served view and page carry only allowed keys, and not the owner key anywhere")
        void served() throws Exception {
            add(ALICE_CONV, PDF, "self", "Annual Report");
            String ownerKey = LibraryIdentity.ownerKeyOf("alice");

            JsonNode one = mapper.valueToTree(rest.readDocument(PDF, null));
            assertTrue(VIEW_KEYS.containsAll(keys(one)), keys(one).toString());
            JsonNode page = mapper.valueToTree(rest.listDocuments(null, null, null, null, null, null));
            assertEquals(Set.of("items", "offset", "limit", "total", "truncated"), keys(page));
            for (JsonNode item : page.get("items")) {
                assertTrue(VIEW_KEYS.containsAll(keys(item)), keys(item).toString());
            }
            String json = mapper.writeValueAsString(rest.listDocuments(null, null, true, null, null, null));
            assertFalse(json.contains(ownerKey), "the owner key never leaves the server");
            assertFalse(json.contains("ownerKey") || json.contains("tenant"), json);
        }
    }
}
