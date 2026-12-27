/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.grants.ConnectionGrant;
import ai.labs.eddi.connections.grants.IConnectionGrantStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.Erasure;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.ingestion.SourceConnectionAccess;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.ServiceUnavailableException;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.workflows.rest.RestWorkflowStore;
import ai.labs.eddi.configs.rest.ResourceInUseGuard;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.security.Principal;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Who may own, change, copy and delete a knowledge base with audience
 * {@code OWNER}: the guard, and the REST resource that calls it.
 */
class KnowledgeBaseOwnerGuardTest {

    private static final String KB = "aabbccddee1122334455";

    private final ConnectionResolver resolver = mock(ConnectionResolver.class);
    private final IConnectionGrantStore grants = mock(IConnectionGrantStore.class);
    private final ConnectionGrant grant = new ConnectionGrant();
    private final IRagStore ragStore = mock(IRagStore.class);
    private final EmbeddingStoreFactory stores = mock(EmbeddingStoreFactory.class);
    private final RagSourceIngestionService sources = mock(RagSourceIngestionService.class);
    private KnowledgeBaseOwnerGuard guard;
    private RestRagStore rest;

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> instance(T bean) {
        Instance<T> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(bean);
        return instance;
    }

    @BeforeEach
    void setUp() throws Exception {
        guard = new KnowledgeBaseOwnerGuard();
        guard.connectionResolver = instance(resolver);
        guard.grantStore = instance(grants);
        signIn("alice");
        when(resolver.bindingOf(anyString())).thenReturn(Optional.of(Binding.PER_USER));
        when(resolver.authTypeOf(anyString())).thenReturn(Optional.of(AuthType.OAUTH2_AUTHORIZATION_CODE));
        grant.setStatus(ConnectionGrant.Status.ACTIVE);
        when(grants.find("default", PersonalKnowledgeBases.CONNECTION, "alice")).thenReturn(Optional.of(grant));

        rest = new RestRagStore(ragStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class), mock(ResourceAccessGuard.class),
                sources, stores);
        rest.useOwnerGuard(guard);
        IResourceStore.IResourceId created = mock(IResourceStore.IResourceId.class);
        when(created.getId()).thenReturn(KB);
        when(created.getVersion()).thenReturn(1);
        when(ragStore.create(any())).thenReturn(created);
        when(ragStore.update(anyString(), anyInt(), any())).thenReturn(2);
        when(ragStore.read(KB, 1)).thenAnswer(invocation -> PersonalKnowledgeBases.ownedBy("alice"));
    }

    private void signIn(String name) {
        SecurityIdentity identity = mock(SecurityIdentity.class);
        Principal principal = mock(Principal.class);
        when(principal.getName()).thenReturn(name);
        when(identity.getPrincipal()).thenReturn(principal);
        when(identity.isAnonymous()).thenReturn(name == null);
        guard.securityIdentity = identity;
    }

    @Test
    @DisplayName("creating records the caller, and a body naming an owner is refused")
    void createRecordsTheCaller() throws Exception {
        RagConfiguration mine = PersonalKnowledgeBases.ownedBy(null);
        rest.createRag(mine);
        assertEquals("alice", mine.getOwner());

        assertThrows(BadRequestException.class, () -> rest.createRag(PersonalKnowledgeBases.ownedBy("alice")));
        var ordinary = new RagConfiguration();
        ordinary.setName("kb");
        ordinary.setOwner("bob");
        assertThrows(BadRequestException.class, () -> rest.createRag(ordinary));
    }

    @Test
    @DisplayName("nobody unverified can own one: anonymous, the service principal, no container")
    void unverifiedCallers() {
        for (String name : new String[]{null, "", ConnectionResolver.SERVICE_PRINCIPAL}) {
            signIn(name);
            assertThrows(ForbiddenException.class, () -> guard.prepareCreate(PersonalKnowledgeBases.ownedBy(null)));
        }
        assertThrows(ForbiddenException.class, () -> new KnowledgeBaseOwnerGuard().prepareCreate(PersonalKnowledgeBases.ownedBy(null)));
        assertThrows(ForbiddenException.class, () -> new KnowledgeBaseOwnerGuard().requireOwner(PersonalKnowledgeBases.ownedBy("alice")));
        assertDoesNotThrow(() -> new KnowledgeBaseOwnerGuard().prepareCreate(new RagConfiguration()));
    }

    @Test
    @DisplayName("an enabled personal source needs a PER_USER connection the caller has linked")
    void needsAUsableGrant() {
        grant.setStatus(ConnectionGrant.Status.REVOKED);
        assertThrows(BadRequestException.class, () -> guard.prepareCreate(PersonalKnowledgeBases.ownedBy(null)));
        when(grants.find(any(), any(), any())).thenReturn(Optional.empty());
        assertThrows(BadRequestException.class, () -> guard.prepareCreate(PersonalKnowledgeBases.ownedBy(null)));

        RagConfiguration off = PersonalKnowledgeBases.ownedBy(null);
        off.getSources().getFirst().setEnabled(false);
        assertDoesNotThrow(() -> guard.prepareCreate(off));

        when(grants.find(any(), any(), any())).thenReturn(Optional.of(grant));
        grant.setStatus(ConnectionGrant.Status.ACTIVE);
        when(resolver.bindingOf(anyString())).thenReturn(Optional.of(Binding.SERVICE));
        assertThrows(BadRequestException.class, () -> guard.prepareCreate(PersonalKnowledgeBases.ownedBy(null)));
    }

    @Test
    @DisplayName("the owner saves what they read, with or without the owner field")
    void ownerRoundTrip() throws Exception {
        rest.updateRag(KB, 1, PersonalKnowledgeBases.ownedBy("alice"));
        RagConfiguration bare = PersonalKnowledgeBases.ownedBy(null);
        bare.setAudience(null);
        rest.updateRag(KB, 1, bare);
        assertEquals("alice", bare.getOwner());
        assertEquals(KnowledgeBaseAudience.OWNER, bare.getAudience());
    }

    @Test
    @DisplayName("nobody else saves it, whatever their access")
    void othersCannotSave() throws Exception {
        signIn("bob");
        assertThrows(ForbiddenException.class, () -> rest.updateRag(KB, 1, PersonalKnowledgeBases.ownedBy("alice")));
        assertThrows(ForbiddenException.class, () -> rest.updateRag(KB, 1, PersonalKnowledgeBases.ownedBy("bob")));
        verify(ragStore, never()).update(anyString(), anyInt(), any());
    }

    @ParameterizedTest(name = "owner \"{0}\"")
    @NullSource
    @ValueSource(strings = {"", "erasure-pending:alice"})
    @DisplayName("an erased knowledge base takes no new settings from anybody, and the answer says to create a new one")
    void erasedIsNeverSavedAgain(String owner) throws Exception {
        when(ragStore.read(KB, 1)).thenAnswer(invocation -> PersonalKnowledgeBases.ownedBy(owner));
        var saved = PersonalKnowledgeBases.ownedBy(null);

        var refused = assertThrows(ForbiddenException.class, () -> rest.updateRag(KB, 1, saved));
        assertTrue(refused.getMessage().contains("Create a new knowledge base"), refused.getMessage());
        assertThrows(ForbiddenException.class, () -> RestRagStore.updateOlderConfig(rest, KB, 1, saved), "the lenient save as well");
        verify(ragStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("audience and owner cannot be changed, in either direction")
    void audienceIsFixed() throws Exception {
        RagConfiguration opened = PersonalKnowledgeBases.ownedBy("alice");
        opened.setAudience(KnowledgeBaseAudience.AGENT_USERS);
        opened.setSources(null);
        assertThrows(BadRequestException.class, () -> rest.updateRag(KB, 1, opened));
        assertThrows(BadRequestException.class, () -> rest.updateRag(KB, 1, PersonalKnowledgeBases.ownedBy("bob")));

        var ordinary = new RagConfiguration();
        ordinary.setName("kb");
        when(ragStore.read(KB, 1)).thenReturn(ordinary);
        assertThrows(BadRequestException.class, () -> rest.updateRag(KB, 1, PersonalKnowledgeBases.ownedBy(null)));
        verify(ragStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("a copy belongs to whoever makes it, with the personal sources off")
    void copyIsTheCallers() throws Exception {
        signIn("bob");
        RagConfiguration copy = PersonalKnowledgeBases.ownedBy("alice");
        copy.getSources().getFirst().setCron("0 3 * * *");
        guard.adopt(copy);
        assertEquals("bob", copy.getOwner());
        assertFalse(copy.getSources().getFirst().isEnabled());
        assertNull(copy.getSources().getFirst().getCron());

        signIn(null);
        RagConfiguration nobodys = PersonalKnowledgeBases.ownedBy("alice");
        guard.adopt(nobodys);
        assertNull(nobodys.getOwner());
        assertThrows(ForbiddenException.class, () -> guard.requireOwner(nobodys));
    }

    @Test
    @DisplayName("an import saves a source whose connection is not linked yet; a person saving is told")
    void importNeedsNoGrant() {
        when(grants.find(any(), any(), any())).thenReturn(Optional.empty());
        RagConfiguration stored = PersonalKnowledgeBases.ownedBy("alice");
        assertDoesNotThrow(() -> guard.prepareUpdate(stored, PersonalKnowledgeBases.ownedBy(null), false));
        assertThrows(BadRequestException.class, () -> guard.prepareUpdate(stored, PersonalKnowledgeBases.ownedBy(null), true));
    }

    private RagConfiguration storedIn(String type) {
        RagConfiguration config = PersonalKnowledgeBases.ownedBy("alice");
        config.setStoreNamespace("id");
        config.setStoreType(type);
        return config;
    }

    @Test
    @DisplayName("another vector store is refused, and nothing is written or removed")
    void moveIsRefused() throws Exception {
        for (String from : new String[]{"qdrant", "chroma"}) {
            when(ragStore.read(KB, 1)).thenAnswer(invocation -> storedIn(from));
            var refused = assertThrows(BadRequestException.class, () -> rest.updateRag(KB, 1, storedIn("pgvector")), from);
            assertTrue(refused.getMessage().contains("Create a new knowledge base"), refused.getMessage());
        }
        when(ragStore.read(KB, 1)).thenAnswer(invocation -> storedIn("pgvector"));
        RagConfiguration otherServer = storedIn("pgvector");
        otherServer.setStoreParameters(Map.of("host", "elsewhere"));
        assertThrows(BadRequestException.class, () -> rest.updateRag(KB, 1, otherServer));

        verify(ragStore, never()).update(anyString(), anyInt(), any());
        verify(stores, never()).removeKnowledgeBaseVectors(any(), any());
    }

    @Test
    @DisplayName("the in-memory store a new one starts with can be left: nothing there outlives the node")
    void leavesTheInMemoryStore() throws Exception {
        when(ragStore.read(KB, 1)).thenAnswer(invocation -> storedIn("in-memory"));
        RagConfiguration moved = storedIn("pgvector");

        rest.updateRag(KB, 1, moved);

        verify(ragStore).update(KB, 1, moved);
        assertThrows(BadRequestException.class, () -> {
            when(ragStore.read(KB, 1)).thenAnswer(invocation -> storedIn("pgvector"));
            rest.updateRag(KB, 1, storedIn("in-memory"));
        });
    }

    @Test
    @DisplayName("a parameter that does not say where the vectors are is saved, as is a spelled-out default")
    void sameLocationIsSaved() throws Exception {
        when(ragStore.read(KB, 1)).thenAnswer(invocation -> storedIn("pgvector"));
        RagConfiguration same = storedIn("pgvector");
        same.setStoreParameters(Map.of("host", "localhost", "password", "${vault:rotated}"));
        rest.updateRag(KB, 1, same);
        verify(ragStore).update(KB, 1, same);
    }

    @Test
    @DisplayName("an ordinary knowledge base still moves")
    void ordinaryOneMoves() throws Exception {
        RagConfiguration stored = storedIn("qdrant");
        stored.setAudience(null);
        stored.setOwner(null);
        stored.setSources(null);
        when(ragStore.read(KB, 1)).thenReturn(stored);
        RagConfiguration moved = storedIn("pgvector");
        moved.setAudience(null);
        moved.setOwner(null);
        moved.setSources(null);
        rest.updateRag(KB, 1, moved);
        verify(ragStore).update(KB, 1, moved);
        verify(stores, never()).removeKnowledgeBaseVectors(any(), any());
    }

    @Test
    @DisplayName("an import from an instance with another vector store keeps this one's, and is saved")
    void importKeepsTheStore() throws Exception {
        RagConfiguration stored = storedIn("qdrant");
        stored.setStoreParameters(Map.of("host", "qdrant.production"));
        when(ragStore.read(KB, 1)).thenReturn(stored);
        RagConfiguration incoming = storedIn("pgvector");
        incoming.setOwner(null);
        incoming.setStoreParameters(Map.of("host", "db.staging"));

        rest.keepPersonalSettings(KB, 1, incoming);
        RestRagStore.updateOlderConfig(rest, KB, 1, incoming);

        assertEquals("qdrant", incoming.getStoreType());
        assertEquals(Map.of("host", "qdrant.production"), incoming.getStoreParameters());
        verify(ragStore).update(KB, 1, incoming);
        verify(stores, never()).removeKnowledgeBaseVectors(any(), any());
    }

    @Test
    @DisplayName("an import that names another vector store is refused and removes nothing")
    void importDoesNotMove() throws Exception {
        when(ragStore.read(KB, 1)).thenAnswer(invocation -> storedIn("qdrant"));
        assertThrows(BadRequestException.class, () -> RestRagStore.updateOlderConfig(rest, KB, 1, storedIn("pgvector")));
        verify(stores, never()).removeKnowledgeBaseVectors(any(), any());
        verify(ragStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("an import without sources keeps the stored ones; a person's save removes them")
    void importWithoutSourcesKeepsThem() {
        RagConfiguration incoming = PersonalKnowledgeBases.ownedBy(null);
        incoming.setSources(null);
        signIn("bob");
        rest.keepPersonalSettings(KB, 1, incoming);
        assertTrue(incoming.getSources().isEmpty(), "somebody else's import must not be given the owner's sources");

        signIn("alice");
        rest.keepPersonalSettings(KB, 1, incoming);
        assertEquals(PersonalKnowledgeBases.SOURCE_ID, incoming.getSources().getFirst().getId());

        RagConfiguration saved = PersonalKnowledgeBases.ownedBy(null);
        saved.setSources(null);
        rest.updateRag(KB, 1, saved);
        assertTrue(saved.getSources().isEmpty());
    }

    @Test
    @DisplayName("stored sources that read images keep the settings they need, so the import is saved")
    void importWithoutSourcesKeepsTheImageSettings() throws Exception {
        when(ragStore.read(KB, 1)).thenAnswer(invocation -> PersonalKnowledgeBases.withImages(PersonalKnowledgeBases.ownedBy("alice")));
        RagConfiguration incoming = PersonalKnowledgeBases.ownedBy(null);
        incoming.setSources(null);

        rest.keepPersonalSettings(KB, 1, incoming);
        RestRagStore.updateOlderConfig(rest, KB, 1, incoming);

        assertEquals("openai", incoming.getMultimodal().getCompanionText().getProvider());
        verify(ragStore).update(KB, 1, incoming);
    }

    @Test
    @DisplayName("whoever imports or copies a knowledge base is recorded as having agreed to send images to a provider")
    void acknowledgerIsTheImporter() {
        signIn("bob");
        RagConfiguration personal = PersonalKnowledgeBases.withImages(PersonalKnowledgeBases.ownedBy("alice"));
        guard.adopt(personal);
        assertEquals("bob", PersonalKnowledgeBases.mediaOf(personal).getAcknowledgedBy());
        assertNotEquals("2026-12-23T00:00:00Z", PersonalKnowledgeBases.mediaOf(personal).getAcknowledgedAt());

        RagConfiguration ordinary = PersonalKnowledgeBases.withImages(PersonalKnowledgeBases.ownedBy(null));
        ordinary.setAudience(null);
        ordinary.getSources().removeFirst();
        guard.adopt(ordinary);
        assertEquals("bob", PersonalKnowledgeBases.mediaOf(ordinary).getAcknowledgedBy());

        PersonalKnowledgeBases.mediaOf(ordinary).setEnabled(false);
        guard.adopt(ordinary);
        assertNull(PersonalKnowledgeBases.mediaOf(ordinary).getAcknowledgedBy(), "nothing is sent, so nobody agreed to anything");
    }

    @Test
    @DisplayName("an ordinary knowledge base still loses the sources an import no longer has")
    void ordinaryImportRemovesSources() throws Exception {
        RagConfiguration ordinary = PersonalKnowledgeBases.ownedBy(null);
        ordinary.setAudience(null);
        when(ragStore.read(KB, 1)).thenReturn(ordinary);
        RagConfiguration incoming = new RagConfiguration();
        rest.keepPersonalSettings(KB, 1, incoming);
        assertTrue(incoming.getSources() == null || incoming.getSources().isEmpty());
    }

    @Test
    @DisplayName("an import with redacted source ids is accepted: a known source keeps its id, a new one gets its own")
    void redactedIdsOnMerge() {
        RagConfiguration incoming = PersonalKnowledgeBases.ownedBy(null);
        var second = PersonalKnowledgeBases.oneDrive();
        second.setName("more files");
        incoming.getSources().add(second);
        incoming.getSources().forEach(source -> source.setId(SecretScrubber.REDACTED));
        RestRagStore.updateOlderConfig(rest, KB, 1, incoming);
        assertEquals(PersonalKnowledgeBases.SOURCE_ID, incoming.getSources().get(0).getId());
        assertFalse(incoming.getSources().get(1).getId().contains(SecretScrubber.REDACTED));
    }

    @Test
    @DisplayName("a single redacted id: the stored source with the placeholder is the same one under a new name, otherwise it gets its own")
    void singleRedactedId() throws Exception {
        RagConfiguration stored = PersonalKnowledgeBases.ownedBy("alice");
        stored.getSources().getFirst().setId(SecretScrubber.REDACTED);
        when(ragStore.read(KB, 1)).thenReturn(stored);
        RagConfiguration renamed = PersonalKnowledgeBases.ownedBy(null);
        renamed.getSources().getFirst().setId(SecretScrubber.REDACTED);
        renamed.getSources().getFirst().setName("renamed");
        RestRagStore.updateOlderConfig(rest, KB, 1, renamed);
        assertEquals(SecretScrubber.REDACTED, renamed.getSources().getFirst().getId());

        when(ragStore.read(KB, 1)).thenReturn(PersonalKnowledgeBases.ownedBy("alice"));
        RestRagStore.updateOlderConfig(rest, KB, 1, renamed);
        assertFalse(renamed.getSources().getFirst().getId().contains(SecretScrubber.REDACTED));
    }

    @Test
    @DisplayName("somebody else's copy is not refused over, or told about, the owner's connection")
    void copyDoesNotNameTheConnection() throws Exception {
        SourceConnectionAccess access = mock(SourceConnectionAccess.class);
        when(access.refusalFor(any(RagConfiguration.class))).thenAnswer(invocation -> {
            RagConfiguration copied = invocation.getArgument(0);
            return copied.getSources() == null || copied.getSources().isEmpty() ? Optional.empty() : Optional.of(PersonalKnowledgeBases.CONNECTION);
        });
        rest.useSourceConnectionAccess(access);
        signIn("bob");
        rest.duplicateRag(KB, 1);
        verify(ragStore).create(any());
    }

    @Test
    @DisplayName("a delete that cannot read the configuration deletes nothing")
    void unreadableConfigurationIsNotDeleted() throws Exception {
        when(ragStore.read(KB, 1)).thenThrow(new IResourceStore.ResourceStoreException("down"));
        assertThrows(IResourceStore.ResourceStoreException.class, () -> rest.deleteRag(KB, 1, false, false));
        verify(ragStore, never()).delete(anyString(), anyInt());
    }

    @Test
    @DisplayName("a save that keeps the store removes nothing")
    void ordinarySaveKeepsVectors() {
        rest.updateRag(KB, 1, PersonalKnowledgeBases.ownedBy("alice"));
        verify(stores, never()).removeKnowledgeBaseVectors(any(), any());
    }

    @Test
    @DisplayName("what the Manager sends: only the audience to create, then the whole document with the owner in it")
    void managerFlow() throws Exception {
        RagConfiguration created = new RagConfiguration();
        created.setAudience("OWNER");
        rest.createRag(created);
        assertEquals("alice", created.getOwner());

        when(ragStore.read(KB, 1)).thenReturn(created);
        RagConfiguration edited = storedIn(created.getStoreType());
        edited.setSources(null);
        rest.updateRag(KB, 1, edited);
        verify(ragStore).update(KB, 1, edited);
    }

    @Test
    @DisplayName("a copy made by somebody else does not carry the owner's sources; the owner's own copy does")
    void copyHidesSources() throws Exception {
        rest.duplicateRag(KB, 1);
        signIn("bob");
        rest.duplicateRag(KB, 1);
        var copies = ArgumentCaptor.forClass(RagConfiguration.class);
        verify(ragStore, times(2)).create(copies.capture());
        assertEquals("alice", copies.getAllValues().get(0).getOwner());
        assertEquals(1, copies.getAllValues().get(0).getSources().size());
        assertEquals("bob", copies.getAllValues().get(1).getOwner());
        assertTrue(copies.getAllValues().get(1).getSources() == null || copies.getAllValues().get(1).getSources().isEmpty());
    }

    @Test
    @DisplayName("a permanent delete of a live one that could not remove its content can be repeated")
    void permanentDeleteOfALiveOne() throws Exception {
        IResourceStore.IResourceId live = mock(IResourceStore.IResourceId.class);
        when(live.getId()).thenReturn(KB);
        when(live.getVersion()).thenReturn(1);
        var deleted = new AtomicBoolean();
        when(ragStore.getCurrentResourceId(KB)).thenAnswer(invocation -> {
            if (deleted.get()) {
                throw new IResourceStore.ResourceNotFoundException("gone");
            }
            return live;
        });
        when(ragStore.read(KB, 1)).thenAnswer(invocation -> {
            if (deleted.get()) {
                throw new IResourceStore.ResourceNotFoundException("gone");
            }
            return PersonalKnowledgeBases.ownedBy("alice");
        });
        doAnswer(invocation -> {
            deleted.set(true);
            return null;
        }).when(ragStore).delete(KB, 1);
        when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(PersonalKnowledgeBases.ownedBy("alice"));
        doThrow(new IllegalStateException("down")).doReturn(Erasure.COMPLETE).when(sources).eraseContent(any(), any(), any());

        assertThrows(ServiceUnavailableException.class, () -> rest.deleteRag(KB, 1, true, true));
        assertTrue(deleted.get());
        verify(ragStore, never()).deleteAllPermanently(any());
        rest.deleteRag(KB, 1, true, true);
        verify(ragStore).deleteAllPermanently(KB);
    }

    @Test
    @DisplayName("only its owner adds it to a workflow; a reference already there stays, and an ownerless one binds")
    void onlyTheOwnerBinds() throws Exception {
        guard.ragStore = instance(ragStore);
        RagConfiguration mine = PersonalKnowledgeBases.ownedBy("alice");
        when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(mine);
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.rag"));
        step.setConfig(Map.of("uri", "eddi://ai.labs.rag/ragstore/rags/" + KB + "?version=1"));
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(step));

        assertDoesNotThrow(() -> guard.requireMayBind(workflow, Set.of()));
        signIn("bob");
        assertThrows(ForbiddenException.class, () -> guard.requireMayBind(workflow, Set.of()));
        assertDoesNotThrow(() -> guard.requireMayBind(workflow, RestWorkflowStore.referencedResources(workflow).keySet()));
        mine.setOwner(null);
        assertDoesNotThrow(() -> guard.requireMayBind(workflow, Set.of()));
    }

    @Test
    @DisplayName("others who may view it see neither whose it is nor what it reads")
    void redactedForOthers() {
        assertEquals("alice", rest.readRag(KB, 1).getOwner());
        signIn("bob");
        RagConfiguration seen = rest.readRag(KB, 1);
        assertNull(seen.getOwner());
        assertTrue(seen.getSources() == null || seen.getSources().isEmpty());
    }

    @Test
    @DisplayName("a permanent delete waits until the documents are gone")
    void permanentDeleteRemovesContentFirst() throws Exception {
        when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(PersonalKnowledgeBases.ownedBy("alice"));
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        doThrow(new IllegalStateException("down")).when(sources).eraseContent(any(), any(), any());
        assertThrows(ServiceUnavailableException.class, () -> rest.deleteRag(KB, 1, true, true));
        verify(ragStore, never()).deleteAllPermanently(any());

        doReturn(Erasure.COMPLETE).when(sources).eraseContent(any(), any(), any());
        rest.deleteRag(KB, 1, true, true);
        verify(ragStore).deleteAllPermanently(KB);
    }

    @Test
    @DisplayName("a permanent delete of one that is in use, at any version, removes nothing")
    void permanentDeleteInUseRemovesNothing() throws Exception {
        IResourceStore.IResourceId live = mock(IResourceStore.IResourceId.class);
        when(live.getId()).thenReturn(KB);
        when(live.getVersion()).thenReturn(1);
        when(ragStore.getCurrentResourceId(KB)).thenReturn(live);
        when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(PersonalKnowledgeBases.ownedBy("alice"));
        try (var inUse = mockStatic(ResourceInUseGuard.class, CALLS_REAL_METHODS)) {
            // Only the permanent delete sees the workflow that names an older version.
            inUse.when(() -> ResourceInUseGuard.requireUnusedOrForced(any(), any(), any(), anyBoolean(), anyBoolean()))
                    .thenAnswer(invocation -> {
                        if (invocation.getArgument(3, Boolean.class) && !invocation.getArgument(4, Boolean.class)) {
                            throw new WebApplicationException(409);
                        }
                        return null;
                    });
            assertThrows(WebApplicationException.class, () -> rest.deleteRag(KB, 1, true, false));
        }
        verify(sources, never()).eraseContent(any(), any(), any());
        verify(ragStore, never()).delete(anyString(), anyInt());
    }

    @Test
    @DisplayName("deleting one removes its vectors")
    void deleteRemovesTheVectors() throws Exception {
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        rest.deleteRag(KB, 1, false, false);
        verify(stores).removeKnowledgeBaseVectors(any(), any());
    }
}
