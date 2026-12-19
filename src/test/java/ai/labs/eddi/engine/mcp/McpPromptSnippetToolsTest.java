/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.IRestDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.patch.PatchInstruction;
import ai.labs.eddi.configs.snippets.IPromptSnippetStore;
import ai.labs.eddi.configs.snippets.IRestPromptSnippetStore;
import ai.labs.eddi.configs.snippets.model.PromptSnippet;
import ai.labs.eddi.configs.snippets.rest.RestPromptSnippetStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.llm.impl.PromptSnippetService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The prompt snippet tools run against the real {@link RestPromptSnippetStore}
 * (store, descriptor store, access guard and snippet cache mocked), which is
 * what {@code /snippetstore/snippets} serves the loopback request with. So the
 * cache invalidation, the access guard and the validation asserted here are
 * REST's, reached the way production reaches them. The loopback-only shape of a
 * refusal — a plain {@link WebApplicationException} carrying the status — is
 * covered separately with a stub proxy.
 */
@DisplayName("McpPromptSnippetTools")
class McpPromptSnippetToolsTest {

    private static final String ID = "6aba70011a25f8be7920e0c1";
    private static final String NAME_RULE = "Snippet name must match [a-z0-9_]+ (lowercase letters, digits, underscores only). Got: Bad Name";

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private IPromptSnippetStore snippetStore;
    private IDocumentDescriptorStore descriptorStore;
    private PromptSnippetService snippetService;
    private ResourceAccessGuard guard;
    private IRestInterfaceFactory factory;
    private IRestDocumentDescriptorStore descriptorRest;
    private McpPromptSnippetTools tools;

    @BeforeEach
    void setUp() throws Exception {
        snippetStore = mock(IPromptSnippetStore.class);
        descriptorStore = mock(IDocumentDescriptorStore.class);
        snippetService = mock(PromptSnippetService.class);
        guard = mock(ResourceAccessGuard.class);
        var rest = new RestPromptSnippetStore(snippetStore, descriptorStore, snippetService, guard);
        factory = mock(IRestInterfaceFactory.class);
        when(factory.get(IRestPromptSnippetStore.class)).thenReturn(rest);
        descriptorRest = mock(IRestDocumentDescriptorStore.class);
        when(factory.get(IRestDocumentDescriptorStore.class)).thenReturn(descriptorRest);
        tools = tools(Set.of("eddi-editor"));
    }

    private McpPromptSnippetTools tools(Set<String> roles) {
        return new McpPromptSnippetTools(factory, new JsonSerialization(mapper), identity(roles), true);
    }

    private static SecurityIdentity identity(Set<String> roles) {
        SecurityIdentity id = mock(SecurityIdentity.class);
        when(id.isAnonymous()).thenReturn(false);
        when(id.hasRole(anyString())).thenAnswer(inv -> roles.contains(inv.getArgument(0, String.class)));
        when(id.getRoles()).thenReturn(roles);
        return id;
    }

    private static IResourceStore.IResourceId resourceId(String id, int version) {
        // A plain implementation, not a mock: it is built inside thenReturn(...),
        // where stubbing another mock is an UnfinishedStubbing error.
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    private static PromptSnippet snippet(String name) {
        return new PromptSnippet(name, "governance", "Be careful", "Double-check every claim.", List.of("safety"), true);
    }

    private JsonNode json(String result) throws Exception {
        return mapper.readTree(result);
    }

    /**
     * Swaps the REST resource for a proxy whose call fails as the loopback client
     * does.
     */
    private IRestPromptSnippetStore loopbackProxy() throws Exception {
        var proxy = mock(IRestPromptSnippetStore.class);
        when(factory.get(IRestPromptSnippetStore.class)).thenReturn(proxy);
        return proxy;
    }

    private static WebApplicationException loopbackError(int status, Object body, MediaType type) {
        return new WebApplicationException(Response.status(status).type(type).entity(body).build());
    }

    // ---------------------------------------------------------------- create

    @Nested
    @DisplayName("create_prompt_snippet")
    class Create {

        @Test
        @DisplayName("creates through REST, returns id, version and template variable, and invalidates the snippet cache")
        void createsAndInvalidates() throws Exception {
            when(snippetStore.create(any())).thenReturn(resourceId(ID, 1));

            JsonNode result = json(tools.createPromptSnippet("cautious_mode", "Double-check every claim.", "governance", "Be careful",
                    "safety, production,", null));

            assertEquals("created", result.get("action").asText());
            assertEquals(ID, result.get("snippetId").asText());
            assertEquals(1, result.get("version").asInt());
            assertEquals("{snippets.cautious_mode}", result.get("templateVariable").asText());
            var captor = ArgumentCaptor.forClass(PromptSnippet.class);
            verify(snippetStore).create(captor.capture());
            assertEquals("cautious_mode", captor.getValue().getName());
            assertEquals("Double-check every claim.", captor.getValue().getContent());
            assertEquals(List.of("safety", "production"), captor.getValue().getTags());
            assertTrue(captor.getValue().isTemplateEnabled());
            verify(snippetService).invalidateCache();
            @SuppressWarnings("unchecked")
            ArgumentCaptor<PatchInstruction<DocumentDescriptor>> patch = ArgumentCaptor.forClass(PatchInstruction.class);
            verify(descriptorRest).patchDescriptor(eq(ID), eq(1), patch.capture());
            assertEquals("cautious_mode", patch.getValue().getDocument().getName());
            assertEquals("Be careful", patch.getValue().getDocument().getDescription());
            assertFalse(result.has("warning"));
        }

        @Test
        @DisplayName("a descriptor that cannot be named leaves the snippet created and says so")
        void descriptorNamingFailure() throws Exception {
            when(snippetStore.create(any())).thenReturn(resourceId(ID, 1));
            doThrow(new WebApplicationException(403)).when(descriptorRest).patchDescriptor(anyString(), anyInt(), any());

            JsonNode result = json(tools.createPromptSnippet("cautious_mode", "x", null, null, null, null));

            assertEquals("created", result.get("action").asText());
            assertTrue(result.has("warning"), result.toString());
        }

        @Test
        @DisplayName("a name the store rejects surfaces its rule as the error, and nothing is invalidated")
        void storeValidationSurfaces() throws Exception {
            when(snippetStore.create(any())).thenThrow(new IllegalArgumentException(NAME_RULE));

            JsonNode result = json(tools.createPromptSnippet("Bad Name", "text", null, null, null, null));

            assertTrue(result.get("error").asText().contains("[a-z0-9_]+"), result.toString());
            verify(snippetService, never()).invalidateCache();
        }

        @Test
        @DisplayName("a 400 answered over the loopback keeps the resource's message and BAD_REQUEST")
        void loopbackBadRequest() throws Exception {
            var proxy = loopbackProxy();
            when(proxy.createSnippet(any()))
                    .thenThrow(loopbackError(400, Map.of("error", "bad_request", "message", NAME_RULE), MediaType.APPLICATION_JSON_TYPE));

            JsonNode result = json(tools.createPromptSnippet("Bad Name", "text", null, null, null, null));

            assertEquals("BAD_REQUEST", result.get("errorCode").asText());
            assertTrue(result.get("error").asText().contains(NAME_RULE), result.toString());
        }

        @Test
        @DisplayName("missing name or content is refused before any request")
        void requiredArguments() throws Exception {
            assertEquals("BAD_REQUEST", json(tools.createPromptSnippet(" ", "text", null, null, null, null)).get("errorCode").asText());
            assertEquals("BAD_REQUEST", json(tools.createPromptSnippet("ok_name", "", null, null, null, null)).get("errorCode").asText());
            verifyNoInteractions(factory);
        }
    }

    // ---------------------------------------------------------------- read / list

    @Nested
    @DisplayName("read_prompt_snippet and list_prompt_snippets")
    class Reads {

        @Test
        @DisplayName("read without a version resolves the current one and returns the full snippet")
        void readLatest() throws Exception {
            when(snippetStore.getCurrentResourceId(ID)).thenReturn(resourceId(ID, 3));
            when(snippetStore.read(ID, 3)).thenReturn(snippet("cautious_mode"));

            JsonNode result = json(tools.readPromptSnippet(ID, null));

            assertEquals(3, result.get("version").asInt());
            assertEquals("Double-check every claim.", result.get("snippet").get("content").asText());
            assertEquals("{snippets.cautious_mode}", result.get("templateVariable").asText());
            verify(guard, atLeastOnce()).requireAccess(eq(ID), eq(AccessLevel.VIEW), anyString());
        }

        @Test
        @DisplayName("an unknown snippet is reported as such, not as an internal failure")
        void readNotFound() throws Exception {
            when(snippetStore.read(ID, 1)).thenThrow(new IResourceStore.ResourceNotFoundException("Resource not found"));

            JsonNode result = json(tools.readPromptSnippet(ID, 1));

            assertTrue(result.get("error").asText().contains("Resource not found"), result.toString());
            assertFalse(result.has("details"), "a not-found is the caller's, not an internal reference: " + result);
        }

        @Test
        @DisplayName("a 403 answered over the loopback (the access guard, behind REST) is FORBIDDEN")
        void loopbackForbidden() throws Exception {
            var proxy = loopbackProxy();
            when(proxy.readSnippet(ID, 1))
                    .thenThrow(loopbackError(403, Map.of("error", "Access denied to snippet"), MediaType.APPLICATION_JSON_TYPE));

            JsonNode result = json(tools.readPromptSnippet(ID, 1));

            assertEquals("FORBIDDEN", result.get("errorCode").asText());
        }

        @Test
        @DisplayName("a 404 answered over the loopback is NOT_FOUND with the resource's text")
        void loopbackNotFound() throws Exception {
            var proxy = loopbackProxy();
            when(proxy.readSnippet(ID, 1)).thenThrow(loopbackError(404, "Resource 'x' not found", MediaType.TEXT_PLAIN_TYPE));

            JsonNode result = json(tools.readPromptSnippet(ID, 1));

            assertEquals("NOT_FOUND", result.get("errorCode").asText());
            assertTrue(result.get("error").asText().contains("Resource 'x' not found"), result.toString());
        }

        @Test
        @DisplayName("a snippet the access guard refuses is FORBIDDEN")
        void readForbidden() throws Exception {
            doThrow(new ForbiddenException("Access denied to snippet")).when(guard).requireAccess(eq(ID), eq(AccessLevel.VIEW), anyString());

            JsonNode result = json(tools.readPromptSnippet(ID, 1));

            assertEquals("FORBIDDEN", result.get("errorCode").asText());
            verify(snippetStore, never()).read(anyString(), anyInt());
        }

        @Test
        @DisplayName("list enriches each descriptor with the snippet's name, never its content, and caps the page")
        void listEnriches() throws Exception {
            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.snippet/snippetstore/snippets/" + ID + "?version=2"));
            when(descriptorStore.readDescriptors(anyString(), anyString(), anyInt(), anyInt(), eq(false), any())).thenReturn(List.of(descriptor));
            when(snippetStore.read(ID, 2)).thenReturn(snippet("cautious_mode"));

            JsonNode result = json(tools.listPromptSnippets(null, null, 5000));

            assertEquals(McpPromptSnippetTools.MAX_LIMIT, result.get("limit").asInt());
            JsonNode row = result.get("snippets").get(0);
            assertEquals(ID, row.get("snippetId").asText());
            assertEquals(2, row.get("version").asInt());
            assertEquals("cautious_mode", row.get("name").asText());
            assertEquals("{snippets.cautious_mode}", row.get("templateVariable").asText());
            assertFalse(row.has("content"));
            verify(descriptorStore).readDescriptors(anyString(), eq(""), eq(0), eq(McpPromptSnippetTools.MAX_LIMIT), eq(false), any());
        }

        @Test
        @DisplayName("a row whose snippet cannot be read keeps its id and says so, without failing the page")
        void listRowFailure() throws Exception {
            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.snippet/snippetstore/snippets/" + ID + "?version=1"));
            when(descriptorStore.readDescriptors(anyString(), anyString(), anyInt(), anyInt(), eq(false), any())).thenReturn(List.of(descriptor));
            when(snippetStore.read(ID, 1)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

            JsonNode row = json(tools.listPromptSnippets("", 0, 20)).get("snippets").get(0);

            assertEquals(ID, row.get("snippetId").asText());
            assertTrue(row.has("error"));
        }
    }

    // ---------------------------------------------------------------- update

    @Nested
    @DisplayName("update_prompt_snippet")
    class Update {

        @Test
        @DisplayName("changes only the fields given, stores a new version and invalidates the snippet cache")
        void partialUpdate() throws Exception {
            when(snippetStore.read(ID, 1)).thenReturn(snippet("cautious_mode"));
            when(snippetStore.update(eq(ID), eq(1), any())).thenReturn(2);

            JsonNode result = json(tools.updatePromptSnippet(ID, 1, null, "New text.", null, null, null, null));

            assertEquals("updated", result.get("action").asText());
            assertEquals(2, result.get("newVersion").asInt());
            var captor = ArgumentCaptor.forClass(PromptSnippet.class);
            verify(snippetStore).update(eq(ID), eq(1), captor.capture());
            assertEquals("cautious_mode", captor.getValue().getName());
            assertEquals("New text.", captor.getValue().getContent());
            assertEquals("governance", captor.getValue().getCategory());
            assertEquals(List.of("safety"), captor.getValue().getTags());
            verify(snippetService).invalidateCache();
            verify(descriptorRest, never()).patchDescriptor(anyString(), anyInt(), any());
        }

        @Test
        @DisplayName("a rename also renames the new version's descriptor")
        void renameNamesDescriptor() throws Exception {
            when(snippetStore.read(ID, 1)).thenReturn(snippet("cautious_mode"));
            when(snippetStore.update(eq(ID), eq(1), any())).thenReturn(2);

            JsonNode result = json(tools.updatePromptSnippet(ID, 1, "careful_mode", null, null, null, null, null));

            assertEquals("{snippets.careful_mode}", result.get("templateVariable").asText());
            @SuppressWarnings("unchecked")
            ArgumentCaptor<PatchInstruction<DocumentDescriptor>> patch = ArgumentCaptor.forClass(PatchInstruction.class);
            verify(descriptorRest).patchDescriptor(eq(ID), eq(2), patch.capture());
            assertEquals("careful_mode", patch.getValue().getDocument().getName());
        }

        @Test
        @DisplayName("an empty tags argument clears the tags")
        void clearTags() throws Exception {
            when(snippetStore.read(ID, 1)).thenReturn(snippet("cautious_mode"));
            when(snippetStore.update(eq(ID), eq(1), any())).thenReturn(2);

            tools.updatePromptSnippet(ID, 1, null, null, null, null, "", null);

            var captor = ArgumentCaptor.forClass(PromptSnippet.class);
            verify(snippetStore).update(eq(ID), eq(1), captor.capture());
            assertEquals(List.of(), captor.getValue().getTags());
        }

        @Test
        @DisplayName("a caller without EDIT on the snippet is FORBIDDEN and nothing is written")
        void editRefused() throws Exception {
            when(snippetStore.read(ID, 1)).thenReturn(snippet("cautious_mode"));
            doThrow(new ForbiddenException("No edit access")).when(guard).requireAccess(eq(ID), eq(AccessLevel.EDIT), anyString());

            JsonNode result = json(tools.updatePromptSnippet(ID, 1, null, "x", null, null, null, null));

            assertEquals("FORBIDDEN", result.get("errorCode").asText());
            verify(snippetStore, never()).update(anyString(), anyInt(), any());
            verify(snippetService, never()).invalidateCache();
        }

        @Test
        @DisplayName("a stale version answered 409 over the loopback is CONFLICT")
        void loopbackConflict() throws Exception {
            var proxy = loopbackProxy();
            when(proxy.readSnippet(ID, 1)).thenReturn(snippet("cautious_mode"));
            when(proxy.updateSnippet(eq(ID), eq(1), any())).thenThrow(loopbackError(409, "", MediaType.TEXT_PLAIN_TYPE));

            JsonNode result = json(tools.updatePromptSnippet(ID, 1, null, "x", null, null, null, null));

            assertEquals("CONFLICT", result.get("errorCode").asText());
        }

        @Test
        @DisplayName("an oversized body answered 413 over the loopback is a size refusal, not an internal error")
        void loopbackTooLarge() throws Exception {
            var proxy = loopbackProxy();
            when(proxy.readSnippet(ID, 1)).thenReturn(snippet("cautious_mode"));
            when(proxy.updateSnippet(eq(ID), eq(1), any())).thenThrow(loopbackError(413, "", MediaType.TEXT_PLAIN_TYPE));

            JsonNode result = json(tools.updatePromptSnippet(ID, 1, null, "x", null, null, null, null));

            assertEquals("BAD_REQUEST", result.get("errorCode").asText());
            assertTrue(result.toString().contains("larger than this server accepts"), result.toString());
        }

        @Test
        @DisplayName("id and version are required, and blank content is refused, before any request")
        void requiredArguments() throws Exception {
            assertEquals("BAD_REQUEST", json(tools.updatePromptSnippet("", 1, null, "x", null, null, null, null)).get("errorCode").asText());
            assertEquals("BAD_REQUEST", json(tools.updatePromptSnippet(ID, null, null, "x", null, null, null, null)).get("errorCode").asText());
            assertEquals("BAD_REQUEST", json(tools.updatePromptSnippet(ID, 1, null, " ", null, null, null, null)).get("errorCode").asText());
            verifyNoInteractions(factory);
        }
    }

    // ---------------------------------------------------------------- delete

    @Nested
    @DisplayName("delete_prompt_snippet")
    class Delete {

        @Test
        @DisplayName("soft-deletes through REST and invalidates the snippet cache")
        void deletes() throws Exception {
            JsonNode result = json(tools.deletePromptSnippet(ID, 1, null));

            assertEquals("deleted", result.get("action").asText());
            assertFalse(result.get("permanent").asBoolean());
            verify(snippetStore).delete(ID, 1);
            verify(guard).requireAccess(eq(ID), eq(AccessLevel.OWN), anyString());
            verify(snippetService).invalidateCache();
        }

        @Test
        @DisplayName("a caller without OWN on the snippet is FORBIDDEN and nothing is deleted")
        void deleteRefused() throws Exception {
            doThrow(new ForbiddenException("No own access")).when(guard).requireAccess(eq(ID), eq(AccessLevel.OWN), anyString());

            JsonNode result = json(tools.deletePromptSnippet(ID, 1, false));

            assertEquals("FORBIDDEN", result.get("errorCode").asText());
            verify(snippetStore, never()).delete(anyString(), anyInt());
        }

        @Test
        @DisplayName("version is required")
        void versionRequired() throws Exception {
            assertEquals("BAD_REQUEST", json(tools.deletePromptSnippet(ID, null, null)).get("errorCode").asText());
            verifyNoInteractions(factory);
        }
    }

    // ---------------------------------------------------------------- role gate

    @Nested
    @DisplayName("role gate — the /snippetstore/snippets tier, eddi-admin and eddi-editor")
    class RoleGate {

        private void refusedFor(String role, Consumer<McpPromptSnippetTools> call) {
            var gated = tools(Set.of(role));
            assertThrows(McpRoleRefusedException.class, () -> call.accept(gated), role);
        }

        @Test
        @DisplayName("eddi-user and eddi-viewer are refused by every tool before any request is made")
        void refused() {
            for (String role : List.of("eddi-user", "eddi-viewer", "eddi-approver")) {
                refusedFor(role, t -> t.listPromptSnippets(null, null, null));
                refusedFor(role, t -> t.readPromptSnippet(ID, 1));
                refusedFor(role, t -> t.createPromptSnippet("ok_name", "x", null, null, null, null));
                refusedFor(role, t -> t.updatePromptSnippet(ID, 1, null, "x", null, null, null, null));
                refusedFor(role, t -> t.deletePromptSnippet(ID, 1, null));
            }
            verifyNoInteractions(factory);
            verifyNoInteractions(snippetService);
        }

        @Test
        @DisplayName("eddi-admin is admitted")
        void adminAdmitted() throws Exception {
            when(snippetStore.create(any())).thenReturn(resourceId(ID, 1));

            JsonNode result = json(tools(Set.of("eddi-admin")).createPromptSnippet("ok_name", "x", null, null, null, null));

            assertEquals("created", result.get("action").asText());
        }
    }
}
