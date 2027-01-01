/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The RAG side of the document-index separation: a flagged configuration must
 * be eligible, stays a document index once it is one, keeps its storage, is not
 * turned on while a workflow uses it, and shares its location with nobody.
 */
@DisplayName("KnowledgeBaseStorageGuard — document index")
class KnowledgeBaseStorageGuardDocumentIndexTest {

    private static final String SELF = "65f0aa11bb22cc33dd44ee55";
    private static final String OTHER = "65f0aa11bb22cc33dd44ee66";
    private static final String WORKFLOW = "65f0aa11bb22cc33dd44ee88";

    private IRagStore ragStore;
    private IDocumentDescriptorStore descriptorStore;
    private ResourceAccessGuard accessGuard;
    private IWorkflowStore workflowStore;
    private KnowledgeBaseStorageGuard guard;

    @BeforeEach
    void setUp() throws Exception {
        ragStore = mock(IRagStore.class);
        descriptorStore = mock(IDocumentDescriptorStore.class);
        accessGuard = mock(ResourceAccessGuard.class);
        workflowStore = mock(IWorkflowStore.class);
        when(descriptorStore.readDescriptors(eq("ai.labs.rag"), isNull(), anyInt(), anyInt(), anyBoolean())).thenReturn(List.of());
        when(accessGuard.hasAccess(anyString(), eq(AccessLevel.EDIT))).thenReturn(true);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(4);
        when(ragStore.getCurrentResourceId(SELF)).thenReturn(current);
        IResourceStore.IResourceId otherCurrent = mock(IResourceStore.IResourceId.class);
        when(otherCurrent.getVersion()).thenReturn(2);
        when(ragStore.getCurrentResourceId(OTHER)).thenReturn(otherCurrent);
        when(workflowStore.getWorkflowDescriptorsWithRagStep(anyString())).thenReturn(List.of());
        guard = new KnowledgeBaseStorageGuard(ragStore, descriptorStore, accessGuard);
        guard.useWorkflowStore(() -> workflowStore);
    }

    private static RagConfiguration kb(Boolean documentIndex, Map<String, String> storeParameters) {
        var config = new RagConfiguration();
        config.setName("documents");
        config.setStoreType("pgvector");
        config.setStoreNamespace("id");
        config.setStoreParameters(storeParameters == null ? null : new HashMap<>(storeParameters));
        config.setDocumentIndex(documentIndex);
        return config;
    }

    private void otherKnowledgeBaseUsesTable(String table, Boolean otherIsIndex) throws Exception {
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.rag/ragstore/rags/" + OTHER + "?version=2"));
        when(descriptorStore.readDescriptors(eq("ai.labs.rag"), isNull(), eq(0), anyInt(), anyBoolean())).thenReturn(List.of(descriptor));
        when(ragStore.read(OTHER, 2)).thenReturn(kb(otherIsIndex, Map.of("table", table)));
    }

    @Nested
    @DisplayName("created")
    class Created {

        @Test
        void eligibleIndexIsAccepted() {
            assertDoesNotThrow(() -> guard.prepareNew(kb(true, null), true));
        }

        @Test
        void ineligibleIndexIsRefused() {
            var withSources = kb(true, null);
            var source = new IngestionSource();
            source.setName("crawler");
            withSources.setSources(List.of(source));
            var refused = assertThrows(BadRequestException.class, () -> guard.prepareNew(withSources, true));
            assertTrue(refused.getMessage().contains("documentIndex"), refused.getMessage());

            var atlasDefault = kb(true, null);
            atlasDefault.setStoreType("mongodb-atlas");
            assertThrows(BadRequestException.class, () -> guard.prepareNew(atlasDefault, false));
        }

        @Test
        @DisplayName("an index may not take a location another knowledge base uses, even one the caller may edit")
        void indexDoesNotShareALocation() throws Exception {
            otherKnowledgeBaseUsesTable("shared_chunks", null);
            assertThrows(BadRequestException.class, () -> guard.prepareNew(kb(true, Map.of("table", "shared_chunks")), true));
            assertDoesNotThrow(() -> guard.prepareNew(kb(null, Map.of("table", "shared_chunks")), true));
        }

        @Test
        @DisplayName("no knowledge base may take a location a document index uses")
        void nobodySharesAnIndexLocation() throws Exception {
            otherKnowledgeBaseUsesTable("index_chunks", true);
            assertThrows(BadRequestException.class, () -> guard.prepareNew(kb(null, Map.of("table", "index_chunks")), true));
        }

        @Test
        @DisplayName("an index may not take a location an earlier, unfiltered version of another knowledge base still reads")
        void earlierUnfilteredVersionOfAnotherKnowledgeBaseCounts() throws Exception {
            // Version 2, the current one, has moved on; version 1 is in the 6.5.0 layout
            // at the table and stays searchable by its number.
            otherKnowledgeBaseUsesTable("moved_on", null);
            var nameLayout = kb(null, Map.of("table", "old_chunks"));
            nameLayout.setStoreNamespace("name");
            when(ragStore.read(OTHER, 1)).thenReturn(nameLayout);

            var refused = assertThrows(BadRequestException.class, () -> guard.prepareNew(kb(true, Map.of("table", "old_chunks")), true));
            assertTrue(refused.getMessage().contains("document index"), refused.getMessage());

            // An ordinary knowledge base is judged by current versions, as before.
            assertDoesNotThrow(() -> guard.prepareNew(kb(null, Map.of("table", "old_chunks")), true));
            // And an earlier version that filters (the per-id layout) is no occupant.
            when(ragStore.read(OTHER, 1)).thenReturn(kb(null, Map.of("table", "old_chunks")));
            assertDoesNotThrow(() -> guard.prepareNew(kb(true, Map.of("table", "old_chunks")), true));
        }

        @Test
        @DisplayName("an index's location is judged by its current version, not by a descriptor left at an older one")
        void staleDescriptorDoesNotHideAnIndex() throws Exception {
            // The descriptor still names version 1, an ordinary knowledge base; version
            // 2, the current one, is a document index at the same table.
            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.rag/ragstore/rags/" + OTHER + "?version=1"));
            when(descriptorStore.readDescriptors(eq("ai.labs.rag"), isNull(), eq(0), anyInt(), anyBoolean())).thenReturn(List.of(descriptor));
            when(ragStore.read(OTHER, 1)).thenReturn(kb(null, Map.of("table", "index_chunks")));
            when(ragStore.read(OTHER, 2)).thenReturn(kb(true, Map.of("table", "index_chunks")));

            assertThrows(BadRequestException.class, () -> guard.prepareNew(kb(null, Map.of("table", "index_chunks")), true));
        }

        @Test
        @DisplayName("an index's server parameters may not be ${vars:...} references, which an editor could repoint later")
        void serverParameterVariablesAreRefused() {
            var refused = assertThrows(BadRequestException.class,
                    () -> guard.prepareNew(kb(true, Map.of("host", "${vars:pg-host}")), true));
            assertTrue(refused.getMessage().contains("storeParameters.host"), refused.getMessage());

            var atlas = kb(true, Map.of("connectionString", "mongodb+srv://${vars:atlas-cluster}/", "collectionName", "doc_chunks"));
            atlas.setStoreType("mongodb-atlas");
            assertThrows(BadRequestException.class, () -> guard.prepareNew(atlas, true));
            // A variable hidden inside a vault reference's key is still a variable.
            assertThrows(BadRequestException.class, () -> guard.prepareNew(kb(true, Map.of("host", "${vault:${vars:key}}")), true));
        }

        @Test
        @DisplayName("an index may use vault references and literals for its server; an ordinary knowledge base may use variables")
        void vaultReferencesAndOrdinaryVariablesAreAccepted() {
            var atlas = kb(true, Map.of("connectionString", "${vault:atlas-uri}", "collectionName", "doc_chunks"));
            atlas.setStoreType("mongodb-atlas");
            assertDoesNotThrow(() -> guard.prepareNew(atlas, true));
            assertDoesNotThrow(() -> guard.prepareNew(kb(true, Map.of("host", "db.internal", "port", "5433")), true));
            assertDoesNotThrow(() -> guard.prepareNew(kb(null, Map.of("host", "${vars:pg-host}")), true));
        }
    }

    @Nested
    @DisplayName("updated")
    class Updated {

        @Test
        @DisplayName("documentIndex cannot be switched off")
        void cannotBeSwitchedOff() {
            assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, kb(true, null), kb(false, null)));
            assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, kb(true, null), kb(null, null)));
        }

        @Test
        @DisplayName("an index keeps its storage")
        void storageCannotMove() {
            var otherTable = kb(true, Map.of("table", "elsewhere"));
            assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, kb(true, null), otherTable));

            var otherType = kb(true, null);
            otherType.setStoreType("qdrant");
            assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, kb(true, null), otherType));

            var otherServer = kb(true, Map.of("host", "db2.internal"));
            assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, kb(true, null), otherServer));
        }

        @Test
        @DisplayName("an index keeps its embedding configuration; a rotated credential is not a change")
        void embeddingConfigurationCannotChange() {
            var before = kb(true, null);
            before.setEmbeddingProvider("openai");
            before.setEmbeddingParameters(Map.of("model", "text-embedding-3-small", "apiKey", "${vault:openai}"));

            var remodelled = kb(true, null);
            remodelled.setEmbeddingProvider("openai");
            remodelled.setEmbeddingParameters(Map.of("model", "text-embedding-3-large", "apiKey", "${vault:openai}"));
            var refused = assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, before, remodelled));
            assertTrue(refused.getMessage().contains("embedding configuration"), refused.getMessage());

            var otherProvider = kb(true, null);
            otherProvider.setEmbeddingProvider("ollama");
            otherProvider.setEmbeddingParameters(Map.of("model", "text-embedding-3-small"));
            assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, before, otherProvider));

            var rotated = kb(true, null);
            rotated.setEmbeddingProvider("openai");
            rotated.setEmbeddingParameters(Map.of("model", "text-embedding-3-small", "apiKey", "${vault:openai-2}"));
            assertDoesNotThrow(() -> guard.prepareUpdate(SELF, before, rotated));

            var ordinaryBefore = kb(null, null);
            ordinaryBefore.setEmbeddingParameters(Map.of("model", "text-embedding-3-small"));
            var ordinaryAfter = kb(null, null);
            ordinaryAfter.setEmbeddingParameters(Map.of("model", "text-embedding-3-large"));
            assertDoesNotThrow(() -> guard.prepareUpdate(SELF, ordinaryBefore, ordinaryAfter), "an ordinary knowledge base may change its model");
        }

        @Test
        @DisplayName("an unchanged index may be saved — renamed, retuned — and stays eligible")
        void unchangedIndexSaves() {
            var renamed = kb(true, null);
            renamed.setName("team documents");
            renamed.setMaxResults(8);
            assertDoesNotThrow(() -> guard.prepareUpdate(SELF, kb(true, null), renamed));
        }

        @Test
        @DisplayName("an index may not gain ingestion sources")
        void cannotBecomeIneligible() {
            var withSources = kb(true, null);
            var source = new IngestionSource();
            source.setName("crawler");
            withSources.setSources(List.of(source));
            assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, kb(true, null), withSources));
        }

        @Test
        @DisplayName("turned on while a workflow uses it as a RAG step: refused, naming the workflow")
        void cannotBeTurnedOnWhileAWorkflowUsesIt() throws Exception {
            var descriptor = new DocumentDescriptor();
            descriptor.setName("support workflow");
            descriptor.setResource(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW + "?version=1"));
            // Which URI forms count as a use is WorkflowStore's to decide (and
            // WorkflowStoreDocumentIndexTest's to show); the guard asks by id.
            when(workflowStore.getWorkflowDescriptorsWithRagStep(SELF)).thenReturn(List.of(descriptor));
            when(accessGuard.canAccess(descriptor, AccessLevel.VIEW)).thenReturn(true);

            var refused = assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, kb(null, null), kb(true, null)));
            assertTrue(refused.getMessage().contains("support workflow"), refused.getMessage());
        }

        @Test
        @DisplayName("a workflow the caller cannot view still refuses the flag, but is counted rather than named")
        void hiddenWorkflowIsCountedNotNamed() throws Exception {
            var descriptor = new DocumentDescriptor();
            descriptor.setName("someone else's workflow");
            descriptor.setResource(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW + "?version=1"));
            // Listed twice (two steps): counted once.
            when(workflowStore.getWorkflowDescriptorsWithRagStep(anyString())).thenReturn(List.of(descriptor, descriptor));

            var refused = assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, kb(null, null), kb(true, null)));
            assertFalse(refused.getMessage().contains("someone else's workflow"), refused.getMessage());
            assertFalse(refused.getMessage().contains(WORKFLOW), refused.getMessage());
            // Found by both lookups, counted once.
            assertTrue(refused.getMessage().contains("1 workflow you cannot view"), refused.getMessage());
        }

        @Test
        @DisplayName("turned on with a ${vars:...} server parameter: refused")
        void turningOnRefusesServerVariables() {
            var withVariable = Map.of("host", "${vars:pg-host}");
            assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, kb(null, withVariable), kb(true, withVariable)));
            // An ordinary knowledge base keeps its variable.
            assertDoesNotThrow(() -> guard.prepareUpdate(SELF, kb(null, withVariable), kb(null, withVariable)));
        }

        @Test
        @DisplayName("turned on while an earlier 6.5.0 name-layout version reads the same table unfiltered: refused")
        void cannotBeTurnedOnOverAnUnfilteredPredecessor() throws Exception {
            var legacy = kb(null, Map.of("table", "user_docs"));
            legacy.setStoreNamespace("name");
            when(ragStore.read(SELF, 1)).thenReturn(legacy);
            when(ragStore.read(SELF, 4)).thenReturn(kb(null, Map.of("table", "user_docs")));

            var refused = assertThrows(BadRequestException.class,
                    () -> guard.prepareUpdate(SELF, kb(null, Map.of("table", "user_docs")), kb(true, Map.of("table", "user_docs"))));
            assertTrue(refused.getMessage().contains("version 1"), refused.getMessage());

            // Elsewhere, or filtered, an earlier version is no window onto the index.
            assertDoesNotThrow(
                    () -> guard.prepareUpdate(SELF, kb(null, Map.of("table", "doc_chunks")), kb(true, Map.of("table", "doc_chunks"))));
        }

        @Test
        @DisplayName("turned on while an earlier name-layout version reads the same table under another spelling: refused")
        void cannotBeTurnedOnOverAnUnfilteredPredecessorSpelledDifferently() throws Exception {
            // An earlier version names the table bare, the index with its schema.
            var legacy = kb(null, Map.of("table", "user_docs"));
            legacy.setStoreNamespace("name");
            when(ragStore.read(SELF, 1)).thenReturn(legacy);
            when(ragStore.read(SELF, 4)).thenReturn(kb(null, Map.of("table", "public.user_docs")));
            var refused = assertThrows(BadRequestException.class, () -> guard.prepareUpdate(SELF, kb(null, Map.of("table", "public.user_docs")),
                    kb(true, Map.of("table", "public.user_docs"))));
            assertTrue(refused.getMessage().contains("version 1"), refused.getMessage());

            // And the other way round, in another case.
            var qualified = kb(null, Map.of("table", "Public.User_Docs"));
            qualified.setStoreNamespace("name");
            when(ragStore.read(SELF, 1)).thenReturn(qualified);
            when(ragStore.read(SELF, 4)).thenReturn(kb(null, Map.of("table", "user_docs")));
            assertThrows(BadRequestException.class,
                    () -> guard.prepareUpdate(SELF, kb(null, Map.of("table", "user_docs")), kb(true, Map.of("table", "user_docs"))));

            // Another schema is another table.
            var elsewhere = kb(null, Map.of("table", "archive.user_docs"));
            elsewhere.setStoreNamespace("name");
            when(ragStore.read(SELF, 1)).thenReturn(elsewhere);
            assertDoesNotThrow(
                    () -> guard.prepareUpdate(SELF, kb(null, Map.of("table", "user_docs")), kb(true, Map.of("table", "user_docs"))));
        }

        @Test
        void canBeTurnedOnWhenNoWorkflowUsesIt() {
            assertDoesNotThrow(() -> guard.prepareUpdate(SELF, kb(null, null), kb(true, null)));
        }

        @Test
        @DisplayName("turned on where the workflows cannot be checked: refused, not passed unchecked")
        void cannotBeTurnedOnWithoutTheWorkflowLookup() throws Exception {
            var unchecked = new KnowledgeBaseStorageGuard(ragStore, descriptorStore, accessGuard);
            assertThrows(BadRequestException.class, () -> unchecked.prepareUpdate(SELF, kb(null, null), kb(true, null)));

            when(workflowStore.getWorkflowDescriptorsWithRagStep(anyString())).thenThrow(new IResourceStore.ResourceStoreException("down"));
            assertThrows(IllegalStateException.class, () -> guard.prepareUpdate(SELF, kb(null, null), kb(true, null)));
        }

        @Test
        @DisplayName("turned on with an unchanged explicit location another knowledge base shares: refused")
        void turningOnRechecksASharedLocation() throws Exception {
            otherKnowledgeBaseUsesTable("shared_chunks", null);
            assertThrows(BadRequestException.class,
                    () -> guard.prepareUpdate(SELF, kb(null, Map.of("table", "shared_chunks")), kb(true, Map.of("table", "shared_chunks"))));
        }

        @Test
        @DisplayName("an ordinary knowledge base's update is untouched by the index rules")
        void ordinaryUpdateIsUnaffected() {
            var moved = kb(null, Map.of("table", "elsewhere"));
            assertDoesNotThrow(() -> guard.prepareUpdate(SELF, kb(null, null), moved));
        }
    }
}
