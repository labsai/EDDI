/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes.rest;

import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.changes.ChangeContextCodec;
import ai.labs.eddi.configs.changes.ChangeNotePolicy;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.security.Principal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ConfigChangeRequestFilter")
class ConfigChangeRequestFilterTest {

    private ConfigChangeContext context;
    private ChangeContextCodec codec;
    private SecurityIdentity identity;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        context = mock(ConfigChangeContext.class);
        codec = new ChangeContextCodec();
        identity = mock(SecurityIdentity.class);
        Principal principal = () -> "alice";
        when(identity.getPrincipal()).thenReturn(principal);
    }

    @SuppressWarnings("unchecked")
    private ConfigChangeRequestFilter filter(String noteMode) {
        Instance<SecurityIdentity> identities = mock(Instance.class);
        when(identities.isResolvable()).thenReturn(true);
        when(identities.get()).thenReturn(identity);
        return new ConfigChangeRequestFilter(context, codec, new ChangeNotePolicy(noteMode, 280, new SecretScrubber(new ObjectMapper())),
                identities);
    }

    private static ContainerRequestContext request(String method, String path, Map<String, String> headers, Map<String, String> query) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        when(request.getMethod()).thenReturn(method);
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getPath()).thenReturn(path);
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        query.forEach(params::putSingle);
        when(uriInfo.getQueryParameters()).thenReturn(params);
        headers.forEach((name, value) -> when(request.getHeaderString(name)).thenReturn(value));
        return request;
    }

    private ChangeContext attached() {
        ArgumentCaptor<ChangeContext> captor = ArgumentCaptor.forClass(ChangeContext.class);
        verify(context).attachToRequest(captor.capture());
        return captor.getValue();
    }

    @Test
    void anExternalWriteIsAnApiChangeByThePrincipalWithItsHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("X-EDDI-Client", "manager");
        headers.put("X-EDDI-Change-Note", "Shorter%20greeting%20%2B%20emoji%20%F0%9F%98%80");
        headers.put("X-EDDI-Changeset", "save-42");
        headers.put("X-EDDI-Restored-From", "3");

        Instant before = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        filter("optional").filter(request("PUT", "/agentstore/agents/abc", headers, Map.of("version", "4", "compatible", "true")));
        Instant after = Instant.now();

        ChangeContext ctx = attached();
        assertEquals(new ChangeContext("alice", ChangeOrigin.API, "manager", null, "Shorter greeting + emoji 😀", "save-42", 3, true),
                ctx.withAdmittedAt(null));
        assertNotNull(ctx.admittedAt(), "the request is stamped with its admission time");
        assertFalse(ctx.admittedAt().isBefore(before));
        assertFalse(ctx.admittedAt().isAfter(after));
    }

    @Test
    void aForwardedContextKeepsTheOuterRequestsAdmissionTime() {
        Instant admitted = Instant.parse("2026-12-06T09:59:00.250Z");
        String signed = codec.encode(new ChangeContext("bob", ChangeOrigin.MCP, null, "update_resource", null, "cs-9", null, null, admitted));

        filter("optional").filter(request("PUT", "/llmstore/llms/abc", Map.of(ChangeContextCodec.HEADER, signed), Map.of()));

        assertEquals(admitted, attached().admittedAt(), "the inner loopback request is not a new admission");
    }

    @Test
    void aForgedChangeContextHeaderIsIgnored() {
        ChangeContextCodec otherProcess = new ChangeContextCodec();
        String forged = otherProcess.encode(new ChangeContext("mallory", ChangeOrigin.IMPORT, null, null, null, "cs", null, null));

        filter("optional").filter(request("PUT", "/llmstore/llms/abc", Map.of(ChangeContextCodec.HEADER, forged), Map.of()));

        ChangeContext ctx = attached();
        assertEquals(ChangeOrigin.API, ctx.origin(), "an unverifiable origin claim is dropped");
        assertEquals("alice", ctx.actor());
    }

    @Test
    void aValidlySignedLoopbackContextIsAdoptedAndSkipsTheNoteCheck() {
        String signed = codec.encode(new ChangeContext("bob", ChangeOrigin.MCP, null, "update_resource", null, "cs-9", null, null));

        filter("required").filter(request("PUT", "/agentstore/agents/abc", Map.of(ChangeContextCodec.HEADER, signed), Map.of("compatible", "false")));

        assertEquals(new ChangeContext("bob", ChangeOrigin.MCP, null, "update_resource", null, "cs-9", null, false), attached());
    }

    @Test
    void aForwardedApiContextWithoutANoteIsRefusedInRequiredMode() {
        // agent setup is outside the configuration collections, so its outer request
        // was
        // not asked; the inner loopback write to the agent store must be
        String signed = codec.encode(new ChangeContext("bob", ChangeOrigin.API, null, null, null, "cs", null, null));
        ContainerRequestContext request = request("POST", "/agentstore/agents", Map.of(ChangeContextCodec.HEADER, signed), Map.of());

        filter("required").filter(request);

        var response = ArgumentCaptor.forClass(Response.class);
        verify(request).abortWith(response.capture());
        // The UIs send a request again after "… header (": here the outer request may
        // already have written something, so the wording must differ.
        assertFalse(String.valueOf(response.getValue().getEntity()).contains("X-EDDI-Change-Note header ("));
        verify(context, never()).attachToRequest(any());
    }

    @Test
    void theSetupAndTemplateEntrypointsAreAskedForANoteBeforeAnythingIsWritten() {
        for (String path : List.of("/administration/agents/setup", "/administration/agents/setup-api",
                "/administration/agents/agent-1/setup-api/sync", "/groupstore/templates/tpl-1/instantiate")) {
            ContainerRequestContext refused = request("POST", path, Map.of(), Map.of());
            filter("required").filter(refused);
            verify(refused).abortWith(any());

            ConfigChangeContext perPath = mock(ConfigChangeContext.class);
            context = perPath;
            filter("required").filter(request("POST", path, Map.of("X-EDDI-Change-Note", "new%20support%20agent"), Map.of()));
            assertEquals("new support agent", attached().note(), path + ": the note travels on to the loopback writes");
        }
    }

    @Test
    void aSharingWriteRecordsANoteButIsNeverAskedForOne() {
        ContainerRequestContext withoutNote = request("PUT", "/descriptorstore/descriptors/abc/shares", Map.of(), Map.of());
        filter("required").filter(withoutNote);
        verify(withoutNote, never()).abortWith(any());

        context = mock(ConfigChangeContext.class);
        filter("required").filter(request("PUT", "/descriptorstore/descriptors/abc/shares", Map.of("X-EDDI-Change-Note", "for%20QA"), Map.of()));
        assertEquals("for QA", attached().note());
    }

    @Test
    void withNotesOffAMalformedNoteHeaderIsIgnored() {
        ContainerRequestContext request = request("PUT", "/agentstore/agents/abc", Map.of("X-EDDI-Change-Note", "%"), Map.of());

        filter("off").filter(request);

        verify(request, never()).abortWith(any());
        assertNull(attached().note());
    }

    @Test
    void aMatrixParameterCannotHideAConfigurationPathFromTheNoteCheck() {
        ContainerRequestContext refused = request("PUT", "/agentstore/agents;x=1/abc", Map.of(), Map.of());
        withSegments(refused, "agentstore", "agents", "abc");
        filter("required").filter(refused);
        verify(refused).abortWith(any());

        ContainerRequestContext accepted = request("PUT", "/agentstore/agents;x=1/abc", Map.of("X-EDDI-Change-Note", "why"), Map.of());
        withSegments(accepted, "agentstore", "agents", "abc");
        filter("required").filter(accepted);
        verify(accepted, never()).abortWith(any());
        assertEquals("why", attached().note());
    }

    private static void withSegments(ContainerRequestContext request, String... values) {
        List<PathSegment> segments = new ArrayList<>();
        for (String value : values) {
            PathSegment segment = mock(PathSegment.class);
            when(segment.getPath()).thenReturn(value);
            segments.add(segment);
        }
        when(request.getUriInfo().getPathSegments()).thenReturn(segments);
    }

    @Test
    void aCredentialShapedChangesetIsReplacedSoTheLedgerAndTheLogNameTheSameOne() {
        String replaced = ConfigChangeRequestFilter.changeset("sk-configuration-change-20261206");

        assertFalse(replaced.startsWith("sk-"));
        assertEquals(replaced, SecretRedactionFilter.redact(replaced), "a generated id survives the ledger's redaction");
        assertEquals("save-42", ConfigChangeRequestFilter.changeset("save-42"));
    }

    @Test
    void entrypointsAreMatchedWholly() {
        assertTrue(ConfigChangeRequestFilter.isConfigEntrypoint("administration/agents/setup"));
        assertFalse(ConfigChangeRequestFilter.isConfigEntrypoint("administration/agents/setup/extra"));
        assertFalse(ConfigChangeRequestFilter.isConfigEntrypoint("groupstore/templates/a/b/instantiate"));
    }

    @Test
    void aNoteHeaderOutsideTheRecordedPathsIsIgnoredNotRefused() {
        ContainerRequestContext request = request("POST", "/agents/agent-1/conv-1", Map.of("X-EDDI-Change-Note", "100%"), Map.of());

        filter("required").filter(request);

        verify(request, never()).abortWith(any());
        assertNull(attached().note());
    }

    @Test
    void requiredModeRefusesAConfigWriteWithoutANote() {
        ContainerRequestContext request = request("POST", "/workflowstore/workflows", Map.of(), Map.of());

        filter("required").filter(request);

        ArgumentCaptor<Response> response = ArgumentCaptor.forClass(Response.class);
        verify(request).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        verify(context, never()).attachToRequest(any());
    }

    @Test
    void theReverseReferenceLookupsAreReadsAndAreNeverAskedForANote() {
        ContainerRequestContext agents = request("POST", "/agentstore/agents/descriptors", Map.of(), Map.of());
        ContainerRequestContext workflows = request("POST", "/workflowstore/workflows/descriptors/", Map.of(), Map.of());

        filter("required").filter(agents);
        filter("required").filter(workflows);

        verify(agents, never()).abortWith(any());
        verify(workflows, never()).abortWith(any());
        assertFalse(ConfigChangeRequestFilter.isConfigWrite("POST", "/agentstore/agents/descriptors"));
        // Only the lookup: a write to the collection, or another method on that path,
        // is still a configuration write.
        assertTrue(ConfigChangeRequestFilter.isConfigWrite("PUT", "/agentstore/agents/descriptors"));
        assertTrue(ConfigChangeRequestFilter.isConfigWrite("POST", "/agentstore/agents"));
        assertTrue(ConfigChangeRequestFilter.isConfigWrite("POST", "/workflowstore/workflows/descriptors/x"));

        ContainerRequestContext create = request("POST", "/agentstore/agents", Map.of(), Map.of());
        filter("required").filter(create);
        verify(create).abortWith(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/apicallstore/apicalls/discover-endpoints", "/mcpcallsstore/mcpcalls/discover-tools", "/ragstore/rags/kb1/search",
            "/ragstore/rags/kb1/evaluate/", "/ragstore/rags/kb1/sources/docs/preview"})
    void readOnlyPostsUnderAConfigurationCollectionAreNeverAskedForANote(String path) {
        ContainerRequestContext request = request("POST", path, Map.of(), Map.of("version", "1"));

        filter("required").filter(request);

        verify(request, never()).abortWith(any());
        assertFalse(ConfigChangeRequestFilter.isConfigWrite("POST", path));
        // Only the POST: the same path with any other method is still a write.
        for (String method : List.of("PUT", "PATCH", "DELETE")) {
            assertTrue(ConfigChangeRequestFilter.isConfigWrite(method, path), method + " " + path);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/apicallstore/apicalls", "/apicallstore/apicalls/abc", "/apicallstore/apicalls/discover-endpoints/x",
            "/mcpcallsstore/mcpcalls", "/mcpcallsstore/mcpcalls/discover-tools/x", "/ragstore/rags", "/ragstore/rags/kb1",
            "/ragstore/rags/kb1/ingest", "/ragstore/rags/kb1/reembed", "/ragstore/rags/kb1/search/x", "/ragstore/rags/search",
            "/ragstore/rags/kb1/sources/docs/run", "/ragstore/rags/kb1/sources/docs/files", "/ragstore/rags/kb1/sources/docs/preview/x",
            "/ragstore/rags/kb1/sources/preview", "/ragstore/rags/kb1/x/sources/docs/preview"})
    void writesNextToTheReadOnlyPostsAreStillAskedForANote(String path) {
        ContainerRequestContext request = request("POST", path, Map.of(), Map.of());

        filter("required").filter(request);

        verify(request).abortWith(any());
        assertTrue(ConfigChangeRequestFilter.isConfigWrite("POST", path));
    }

    @Test
    void theWritesANoteIsReadForAreExactlyTheOnesTheLedgerRecordLinks() {
        // One classification for both filters: a note accepted here is signed in the
        // ledger record of the same request (AdminActionAuditFilter).
        for (String path : List.of("/agentstore/agents/a1", "/descriptorstore/descriptors/d1/shares",
                "/descriptorstore/descriptors/d1/shares/grant-1", "/administration/agents/setup", "/administration/agents/setup-api",
                "/administration/agents/a1/setup-api/sync", "/groupstore/templates/t1/instantiate", "/backup/import",
                "/backup/import/sync")) {
            assertTrue(ConfigChangeRequestFilter.recordsChange("POST", path), path);
        }
        assertTrue(ConfigChangeRequestFilter.recordsChange("DELETE", "/descriptorstore/descriptors/d1/shares/grant-1"));
        for (String path : List.of("/apicallstore/apicalls/discover-endpoints", "/mcpcallsstore/mcpcalls/discover-tools",
                "/agentstore/agents/descriptors", "/ragstore/rags/kb1/search", "/groupstore/groups/g1/workspace",
                "/conversationstore/conversations/c1")) {
            assertFalse(ConfigChangeRequestFilter.recordsChange("POST", path), path);
        }
        assertFalse(ConfigChangeRequestFilter.recordsChange("GET", "/descriptorstore/descriptors/d1/shares"));
        assertFalse(ConfigChangeRequestFilter.recordsChange(null, "/agentstore/agents/a1"));
    }

    @Test
    void requiredModeDoesNotApplyOutsideTheConfigurationCollections() {
        filter("required").filter(request("POST", "/groupstore/groups/g1/workspace", Map.of(), Map.of()));
        filter("required").filter(request("DELETE", "/conversationstore/conversations/c1", Map.of(), Map.of()));

        verify(context, times(2)).attachToRequest(any());
    }

    @Test
    void importAndSyncEndpointsSetTheirOrigin() {
        filter("optional").filter(request("POST", "/backup/import", Map.of(), Map.of()));
        filter("optional").filter(request("POST", "/backup/import/sync", Map.of(), Map.of("sourceUrl", "https://staging.example.com:8443/x")));

        ArgumentCaptor<ChangeContext> captor = ArgumentCaptor.forClass(ChangeContext.class);
        verify(context, times(2)).attachToRequest(captor.capture());
        assertEquals(ChangeOrigin.IMPORT, captor.getAllValues().get(0).origin());
        assertEquals(ChangeOrigin.SYNC, captor.getAllValues().get(1).origin());
        assertEquals("sync from staging.example.com:8443", captor.getAllValues().get(1).via());
    }

    @Test
    void readsAreLeftAlone() {
        filter("required").filter(request("GET", "/agentstore/agents/abc", Map.of(), Map.of()));

        verify(context, never()).attachToRequest(any());
    }

    @Test
    void aMalformedChangesetIsReplacedByAGeneratedOne() {
        assertEquals("ok-1", ConfigChangeRequestFilter.changeset("ok-1"));
        String generated = ConfigChangeRequestFilter.changeset("not ok\n");
        assertNotNull(generated);
        assertEquals(36, generated.length());
        assertNull(ConfigChangeRequestFilter.restoredFrom("-1"));
        assertNull(ConfigChangeRequestFilter.restoredFrom("x"));
        assertEquals("manager", ConfigChangeRequestFilter.client("manager\r\n"));
    }

    @Test
    void anAnonymousCallerIsRecordedAsAnonymous() {
        when(identity.isAnonymous()).thenReturn(true);

        filter("optional").filter(request("DELETE", "/llmstore/llms/abc", Map.of(), Map.of()));

        assertEquals(ChangeContext.ANONYMOUS_ACTOR, attached().actor());
    }
}
