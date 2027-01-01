/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.configs.IRestVersionInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceGrant;
import ai.labs.eddi.configs.descriptors.model.ResourceVisibility;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceContext;
import ai.labs.eddi.engine.security.spaces.Subjects;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.DefaultValue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.security.Principal;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Who may read a resource's change history, and how much of it — through a real
 * {@link ResourceAccessGuard}, so a check that is no longer called fails here.
 */
@DisplayName("ConfigChangeHistory")
class ConfigChangeHistoryTest {

    private static final String LLM_URI = "eddi://ai.labs.llm/llmstore/llms/";
    private static final String ID = "aaaaaaaaaaaaaaaaaaaaaaaa";

    private IConfigChangeStore changes;
    private IDocumentDescriptorStore descriptors;
    private UserDirectory directory;

    @BeforeEach
    void setUp() {
        changes = mock(IConfigChangeStore.class);
        descriptors = mock(IDocumentDescriptorStore.class);
        directory = mock(UserDirectory.class);
    }

    private static ConfigChange row(String type, String actor) {
        return new ConfigChange("row", type, ID, 4, ChangeKind.UPDATE, Instant.parse("2026-12-20T10:00:00Z"), actor, ChangeOrigin.API, "manager",
                "detail", "Lower the temperature", "set-1", 3, 2, true);
    }

    private ConfigChangeHistory historyFor(String principal, boolean enforcing, String... roles) {
        var settings = new WorkspaceSettings(enforcing, true, "groups", WorkspaceSettings.LEGACY_SHARED, Optional.empty());
        SecurityIdentity identity = mock(SecurityIdentity.class);
        Principal p = mock(Principal.class);
        lenient().when(p.getName()).thenReturn(principal);
        lenient().when(identity.getPrincipal()).thenReturn(p);
        for (String role : roles) {
            lenient().when(identity.hasRole(role)).thenReturn(true);
        }
        return new ConfigChangeHistory(changes, new ResourceAccessGuard(identity, new OwnershipValidator(true),
                new SpaceContext(identity, settings), settings, descriptors, directory));
    }

    /** Alice's configuration; bob holds {@code bobsLevel} on it. */
    private void ownedByAlice(AccessLevel bobsLevel) throws Exception {
        var d = new DocumentDescriptor();
        d.setResource(URI.create(LLM_URI + ID + "?version=4"));
        d.setOwnerId("alice");
        d.setSpaceId(Subjects.personalSpace("alice"));
        d.setVisibility(ResourceVisibility.privateAccess.wireName());
        d.setGrants(List.of(new ResourceGrant(Subjects.user("bob"), bobsLevel.name(), "alice", new Date(0))));
        when(descriptors.readCurrentDescriptor(ID)).thenReturn(DescriptorAccess.rebuildIndex(d));
    }

    private void aliceIsKnown() {
        DirectoryUser alice = mock(DirectoryUser.class);
        when(alice.label()).thenReturn("Alice Example");
        when(directory.lookup(any())).thenReturn(Map.of("alice", alice));
    }

    @Test
    @DisplayName("without VIEW access nothing is read")
    void noAccessNoHistory() throws Exception {
        ownedByAlice(AccessLevel.VIEW);

        assertThrows(ForbiddenException.class, () -> historyFor("mallory", true, "eddi-editor").read(LLM_URI, ID, 0, 20));
        verify(changes, never()).history(anyString(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("USE is not enough: talking to an agent is not reading how it was built")
    void useIsNotEnough() throws Exception {
        ownedByAlice(AccessLevel.USE);

        assertThrows(ForbiddenException.class, () -> historyFor("bob", true, "eddi-editor").read(LLM_URI, ID, 0, 20));
    }

    @Test
    @DisplayName("VIEW reads what happened and the author's name, not the note or the principal")
    void viewIsRedacted() throws Exception {
        ownedByAlice(AccessLevel.VIEW);
        aliceIsKnown();
        when(changes.history(ID, 0, 20)).thenReturn(List.of(row("ai.labs.llm", "alice")));

        var view = historyFor("bob", true, "eddi-editor").read(LLM_URI, ID, 0, 20).getFirst();

        assertEquals(new ConfigChangeView(4, ChangeKind.UPDATE, Instant.parse("2026-12-20T10:00:00Z"), ChangeOrigin.API, "Alice Example", null,
                null, null, null, null, null, null, null, true, null), view);
    }

    @Test
    @DisplayName("EDIT also reads the note and the details, still not the principal")
    void editReadsTheNote() throws Exception {
        ownedByAlice(AccessLevel.EDIT);
        aliceIsKnown();
        when(changes.history(ID, 0, 20)).thenReturn(List.of(row("ai.labs.llm", "alice")));

        var view = historyFor("bob", true, "eddi-editor").read(LLM_URI, ID, 0, 20).getFirst();

        assertEquals(new ConfigChangeView(4, ChangeKind.UPDATE, Instant.parse("2026-12-20T10:00:00Z"), ChangeOrigin.API, "Alice Example", null,
                "Lower the temperature", "manager", "detail", "set-1", 3, 2, true, false, null), view);
    }

    @Test
    @DisplayName("an administrator reads the raw principal too")
    void adminReadsThePrincipal() {
        when(changes.history(ID, 0, 20)).thenReturn(List.of(row("ai.labs.llm", "alice")));

        var view = historyFor("root", true, "eddi-admin").read(LLM_URI, ID, 0, 20).getFirst();

        assertEquals("alice", view.actor());
        assertFalse(view.redacted());
    }

    @Test
    @DisplayName("a person the directory does not know stays unnamed for an editor")
    void unknownPersonIsNotNamed() {
        when(changes.history(ID, 0, 20)).thenReturn(List.of(row("ai.labs.llm", "3f1c-opaque-sub")));

        var view = historyFor("bob", false, "eddi-editor").read(LLM_URI, ID, 0, 20).getFirst();

        assertNull(view.actorLabel());
        assertNull(view.actor());
    }

    @Test
    @DisplayName("an email-shaped principal the directory has no name for stays unnamed below administrator")
    void emailPrincipalIsNotALabel() {
        String email = "carol@example.com";
        var carol = new DirectoryUser(email, "sub-1", email, email, true, null, List.of(), Instant.EPOCH, Instant.EPOCH);
        when(directory.lookup(any())).thenReturn(Map.of(email, carol));
        when(changes.history(ID, 0, 20)).thenReturn(List.of(row("ai.labs.llm", email)));

        var view = historyFor("bob", false, "eddi-editor").read(LLM_URI, ID, 0, 20).getFirst();

        assertNull(view.actorLabel());
        assertNull(view.actor());
        assertEquals(email, historyFor("root", false, "eddi-admin").read(LLM_URI, ID, 0, 20).getFirst().actor());
    }

    @Test
    @DisplayName("system and anonymous are named: neither is a person")
    void systemAndAnonymousAreNamed() {
        when(changes.history(ID, 0, 20)).thenReturn(List.of(row("ai.labs.llm", "system"), row("ai.labs.llm", "anonymous")));

        var views = historyFor("bob", false, "eddi-editor").read(LLM_URI, ID, 0, 20);

        assertEquals(List.of("system", "anonymous"), views.stream().map(ConfigChangeView::actorLabel).toList());
        assertEquals(List.of("system", "anonymous"), views.stream().map(ConfigChangeView::syntheticActor).toList());
    }

    @Test
    @DisplayName("a person whose directory name reads \"system\" is not marked as EDDI itself")
    void aPersonNamedSystemIsNotSynthetic() {
        DirectoryUser someone = mock(DirectoryUser.class);
        when(someone.label()).thenReturn("system");
        when(directory.lookup(any())).thenReturn(Map.of("alice", someone));
        when(changes.history(ID, 0, 20)).thenReturn(List.of(row("ai.labs.llm", "alice")));

        var view = historyFor("bob", false, "eddi-editor").read(LLM_URI, ID, 0, 20).getFirst();

        assertEquals("system", view.actorLabel());
        assertNull(view.syntheticActor());
    }

    @Test
    @DisplayName("an address set as a display name is not shown below administrator either")
    void addressShapedDisplayNameIsNotALabel() {
        var carol = new DirectoryUser("carol-sub", "sub-1", "carol", "carol@example.com", true, "Carol <carol@example.com>", List.of(),
                Instant.EPOCH, Instant.EPOCH);
        when(directory.lookup(any())).thenReturn(Map.of("carol-sub", carol));
        when(changes.history(ID, 0, 20)).thenReturn(List.of(row("ai.labs.llm", "carol-sub")));

        assertNull(historyFor("bob", false, "eddi-editor").read(LLM_URI, ID, 0, 20).getFirst().actorLabel());
    }

    @Test
    @DisplayName("once the descriptor is purged nobody can tell whose it was: only an administrator reads the rows")
    void purgedResource() throws Exception {
        when(descriptors.readCurrentDescriptor(ID)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        when(changes.history(ID, 0, 20)).thenReturn(List.of(row("ai.labs.llm", "alice")));

        assertTrue(historyFor("bob", true, "eddi-editor").read(LLM_URI, ID, 0, 20).isEmpty());
        assertEquals(1, historyFor("root", true, "eddi-admin").read(LLM_URI, ID, 0, 20).size());
    }

    @Test
    @DisplayName("a store answers only for its own type of resource")
    void otherTypesAreLeftOut() {
        when(changes.history(ID, 0, 20)).thenReturn(List.of(row("ai.labs.connection", "alice")));

        assertTrue(historyFor("bob", false, "eddi-editor").read(LLM_URI, ID, 0, 20).isEmpty());
    }

    @Test
    @DisplayName("the page is bounded, and index counts pages")
    void paging() {
        var history = historyFor("bob", false, "eddi-editor");

        history.read(LLM_URI, ID, 3, 10);
        verify(changes).history(ID, 30, 10);
        history.read(LLM_URI, ID, null, 0);
        verify(changes).history(ID, 0, ConfigChangeHistory.DEFAULT_LIMIT);
        assertTrue(history.read(LLM_URI, ID, Integer.MAX_VALUE, 1000).isEmpty());
        assertThrows(BadRequestException.class, () -> history.read(LLM_URI, ID, 0, Integer.MAX_VALUE));
        assertThrows(BadRequestException.class, () -> history.read(LLM_URI, ID, -1, 10));
    }

    @Test
    @DisplayName("absent fields are left out of the JSON")
    void wireFormat() throws Exception {
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        var json = mapper.readTree(mapper.writeValueAsString(new ConfigChangeView(1, ChangeKind.CREATE, Instant.EPOCH, ChangeOrigin.API, null,
                null, null, null, null, null, null, null, null, true, null)));

        assertFalse(json.has("note"));
        assertFalse(json.has("actorLabel"));
        assertTrue(json.get("redacted").booleanValue());
    }

    @Test
    @DisplayName("the endpoint names the authoring roles itself: a mixin method inherits none")
    void endpointRoles() throws Exception {
        var method = IRestVersionInfo.class.getMethod("readChanges", String.class, Integer.class, Integer.class);

        assertArrayEquals(new String[]{"eddi-admin", "eddi-editor"}, method.getAnnotation(RolesAllowed.class).value());
        // A JAX-RS default for the limit would be refused where the ceiling is set
        // below it.
        assertNull(method.getParameters()[2].getAnnotation(DefaultValue.class));
    }
}
