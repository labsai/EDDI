/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.workflows.mongo;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The workflow side of the document-index separation: a workflow may not use a
 * document index as a RAG step, whichever way it is written.
 */
@DisplayName("WorkflowStore — no document index as a RAG step")
@SuppressWarnings("unchecked")
class WorkflowStoreDocumentIndexTest {

    private static final String INDEX = "65f0aa11bb22cc33dd44ee77";
    private static final String ORDINARY = "65f0aa11bb22cc33dd44ee55";
    private static final String MISSING = "65f0aa11bb22cc33dd44ee99";
    private static final String WORKFLOW = "65f0aa11bb22cc33dd44ee10";

    private IResourceStorage<WorkflowConfiguration> resourceStorage;
    private IRagStore ragStore;
    private IDocumentDescriptorStore descriptorStore;
    private WorkflowStore store;

    @BeforeEach
    void setUp() throws Exception {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        IDocumentBuilder documentBuilder = mock(IDocumentBuilder.class);
        resourceStorage = mock(IResourceStorage.class);
        when(storageFactory.create(eq("workflows"), eq(documentBuilder), eq(WorkflowConfiguration.class), any(String[].class)))
                .thenReturn(resourceStorage);
        IResourceClientLibrary resourceClientLibrary = mock(IResourceClientLibrary.class);
        descriptorStore = mock(IDocumentDescriptorStore.class);
        store = new WorkflowStore(storageFactory, documentBuilder, descriptorStore, () -> resourceClientLibrary);

        ragStore = mock(IRagStore.class);
        store.useRagStore(() -> ragStore);
        when(ragStore.read(INDEX, 1)).thenReturn(rag(true));
        when(ragStore.read(ORDINARY, 1)).thenReturn(rag(null));
        when(ragStore.read(MISSING, 1)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(ragStore.getCurrentResourceId(INDEX)).thenReturn(current);
    }

    private static RagConfiguration rag(Boolean documentIndex) {
        var config = new RagConfiguration();
        config.setName("kb");
        config.setStoreType("pgvector");
        config.setStoreNamespace("id");
        config.setDocumentIndex(documentIndex);
        return config;
    }

    private static WorkflowConfiguration workflowWithRagStep(String uri) {
        var parser = new WorkflowConfiguration.WorkflowStep();
        parser.setType(URI.create("eddi://ai.labs.parser"));
        parser.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.parser/parserstore/parsers/" + ORDINARY + "?version=1")));
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.rag"));
        step.setConfig(new HashMap<>(Map.of("uri", uri)));
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(new ArrayList<>(List.of(parser, step)));
        return workflow;
    }

    @Test
    @DisplayName("create refuses a RAG step that names a document index, before anything is stored")
    void createRefusesADocumentIndexStep() throws Exception {
        var workflow = workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + INDEX + "?version=1");

        var refused = assertThrows(IllegalArgumentException.class, () -> store.create(workflow));
        assertTrue(refused.getMessage().contains("workflowSteps[1]") && refused.getMessage().contains("document index"), refused.getMessage());
        verify(resourceStorage, never()).newResource(any());
    }

    @Test
    @DisplayName("update refuses it too")
    void updateRefusesADocumentIndexStep() throws Exception {
        var workflow = workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + INDEX + "?version=1");

        assertThrows(IllegalArgumentException.class, () -> store.update("65f0aa11bb22cc33dd44ee10", 1, workflow));
        verify(resourceStorage, never()).store(any());
    }

    @Test
    @DisplayName("an unversioned step URI is judged on the current version")
    void unversionedReferenceUsesTheCurrentVersion() {
        var workflow = workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + INDEX);

        assertThrows(IllegalArgumentException.class, () -> store.refuseDocumentIndexSteps(workflow));
    }

    @Test
    @DisplayName("a step pinned to an earlier, ordinary version of a configuration that is now a document index is refused")
    void earlierVersionOfAPromotedIndexIsRefused() throws Exception {
        String promoted = "65f0aa11bb22cc33dd44ee88";
        var legacy = rag(null);
        legacy.setStoreNamespace(null);
        when(ragStore.read(promoted, 1)).thenReturn(legacy);
        when(ragStore.read(promoted, 2)).thenReturn(rag(true));
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(2);
        when(ragStore.getCurrentResourceId(promoted)).thenReturn(current);

        var refused = assertThrows(IllegalArgumentException.class,
                () -> store.refuseDocumentIndexSteps(workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + promoted + "?version=1")));
        assertTrue(refused.getMessage().contains("document index"), refused.getMessage());
    }

    @Test
    @DisplayName("an ordinary knowledge base, or one that does not exist, is not refused here")
    void ordinaryOrMissingKnowledgeBaseIsAccepted() {
        assertDoesNotThrow(() -> store.refuseDocumentIndexSteps(workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + ORDINARY + "?version=1")));
        assertDoesNotThrow(() -> store.refuseDocumentIndexSteps(workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + MISSING + "?version=1")));
    }

    // ==================== one parser, both sides ====================

    /**
     * Every form a RAG step's config.uri can name the index in. Each must be
     * refused when a workflow is saved AND found by the reverse lookup the RAG side
     * asks before turning documentIndex on: both decide with
     * DocumentIndexEligibility.ragStepReference.
     */
    static Stream<String> formsThatNameTheIndex() {
        String base = "eddi://ai.labs.rag/ragstore/rags/" + INDEX;
        return Stream.of(base + "?version=1", base, base + "?version=0", base + "?version=-1", base + "?version=1&other=2",
                base + "?other=2&version=1");
    }

    /** Forms that do not name the index: another configuration, another host. */
    static Stream<String> formsThatDoNotNameTheIndex() {
        return Stream.of("eddi://ai.labs.rag/ragstore/rags/" + ORDINARY + "?version=1",
                "eddi://ai.labs.parser/parserstore/parsers/" + INDEX + "?version=1");
    }

    @ParameterizedTest
    @MethodSource("formsThatNameTheIndex")
    @DisplayName("every form that names a document index is refused when the workflow is saved")
    void everyFormIsRefusedOnSave(String uri) {
        assertThrows(IllegalArgumentException.class, () -> store.refuseDocumentIndexSteps(workflowWithRagStep(uri)));
    }

    @ParameterizedTest
    @MethodSource("formsThatNameTheIndex")
    @DisplayName("every form that names the configuration is found by the reverse lookup")
    void everyFormIsFoundByTheLookup(String uri) throws Exception {
        storedWorkflows(Map.of(WORKFLOW, workflowWithRagStep(uri)));

        List<DocumentDescriptor> users = store.getWorkflowDescriptorsWithRagStep(INDEX);

        assertEquals(1, users.size(), uri);
    }

    @ParameterizedTest
    @MethodSource("formsThatDoNotNameTheIndex")
    @DisplayName("another configuration or another host is neither refused nor found")
    void otherReferencesAreNeitherRefusedNorFound(String uri) throws Exception {
        assertDoesNotThrow(() -> store.refuseDocumentIndexSteps(workflowWithRagStep(uri)));
        storedWorkflows(Map.of(WORKFLOW, workflowWithRagStep(uri)));
        assertEquals(List.of(), store.getWorkflowDescriptorsWithRagStep(INDEX));
    }

    @Test
    @DisplayName("the lookup fails closed: a full listing or an unreadable workflow is an error, never 'unused'")
    void lookupFailsClosed() throws Exception {
        IResourceStore.IResourceId listed = workflowId(WORKFLOW, 1);
        List<IResourceStore.IResourceId> tooMany = new ArrayList<>();
        for (int i = 0; i < IResourceStorage.MAX_RESULT_LIMIT; i++) {
            tooMany.add(listed);
        }
        when(resourceStorage.findResources(any(), any(), anyInt(), anyInt())).thenReturn(tooMany);
        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.getWorkflowDescriptorsWithRagStep(INDEX));

        storedWorkflows(Map.of(WORKFLOW, workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + ORDINARY)));
        when(resourceStorage.read(WORKFLOW, 1)).thenThrow(new IllegalStateException("cannot deserialize"));
        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.getWorkflowDescriptorsWithRagStep(INDEX));
    }

    @Test
    @DisplayName("a workflow without a descriptor still counts")
    void workflowWithoutADescriptorCounts() throws Exception {
        storedWorkflows(Map.of(WORKFLOW, workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + INDEX)));
        when(descriptorStore.readDescriptor(WORKFLOW, 1)).thenThrow(new IResourceStore.ResourceNotFoundException("no descriptor"));

        List<DocumentDescriptor> users = store.getWorkflowDescriptorsWithRagStep(INDEX);

        assertEquals(1, users.size());
        assertTrue(users.get(0).getResource().toString().contains(WORKFLOW));
    }

    @Test
    @DisplayName("an id is matched whatever its case, as both stores read it")
    void idCaseDoesNotMatter() throws Exception {
        storedWorkflows(Map.of(WORKFLOW, workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + INDEX.toUpperCase() + "?version=1")));
        assertEquals(1, store.getWorkflowDescriptorsWithRagStep(INDEX).size());

        storedWorkflows(Map.of(WORKFLOW, workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + INDEX + "?version=1")));
        assertEquals(1, store.getWorkflowDescriptorsWithRagStep(INDEX.toUpperCase()).size());
    }

    @Test
    @DisplayName("a workflow updated after it was listed is read at its new version, not skipped")
    void workflowUpdatedDuringTheScanIsReadAgain() throws Exception {
        storedWorkflows(Map.of(WORKFLOW, workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + ORDINARY)));
        // Listed at version 1; by the time it is read, version 2 is current and uses
        // the index.
        when(resourceStorage.read(WORKFLOW, 1)).thenReturn(null);
        when(resourceStorage.getCurrentVersion(WORKFLOW)).thenReturn(2);
        IResourceStorage.IResource<WorkflowConfiguration> v2 = mock(IResourceStorage.IResource.class);
        when(v2.getData()).thenReturn(workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + INDEX));
        when(resourceStorage.read(WORKFLOW, 2)).thenReturn(v2);

        List<DocumentDescriptor> users = store.getWorkflowDescriptorsWithRagStep(INDEX);

        assertEquals(1, users.size());
        assertTrue(users.get(0).getResource().toString().endsWith(WORKFLOW + "?version=2"), users.get(0).getResource().toString());
    }

    @Test
    @DisplayName("a workflow deleted after it was listed is left out, not an error")
    void workflowDeletedDuringTheScanIsLeftOut() throws Exception {
        storedWorkflows(Map.of(WORKFLOW, workflowWithRagStep("eddi://ai.labs.rag/ragstore/rags/" + INDEX)));
        when(resourceStorage.read(WORKFLOW, 1)).thenReturn(null);
        when(resourceStorage.getCurrentVersion(WORKFLOW)).thenReturn(-1);

        assertEquals(List.of(), store.getWorkflowDescriptorsWithRagStep(INDEX));
    }
    private static IResourceStore.IResourceId workflowId(String id, int version) {
        IResourceStore.IResourceId resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getId()).thenReturn(id);
        when(resourceId.getVersion()).thenReturn(version);
        return resourceId;
    }

    /** These workflows exist, each at version 1, each with a descriptor. */
    private void storedWorkflows(Map<String, WorkflowConfiguration> workflows) throws Exception {
        List<IResourceStore.IResourceId> ids = new ArrayList<>();
        for (Map.Entry<String, WorkflowConfiguration> entry : workflows.entrySet()) {
            ids.add(workflowId(entry.getKey(), 1));
            IResourceStorage.IResource<WorkflowConfiguration> resource = mock(IResourceStorage.IResource.class);
            when(resource.getData()).thenReturn(entry.getValue());
            when(resourceStorage.read(entry.getKey(), 1)).thenReturn(resource);
            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + entry.getKey() + "?version=1"));
            when(descriptorStore.readDescriptor(entry.getKey(), 1)).thenReturn(descriptor);
        }
        when(resourceStorage.findResources(any(), any(), anyInt(), anyInt())).thenReturn(ids);
    }
}
