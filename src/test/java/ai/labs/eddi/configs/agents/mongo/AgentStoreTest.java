/* Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.mongo;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.ResourceUtilities;
import ai.labs.eddi.configs.descriptors.mongo.DocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.MockitoAnnotations.openMocks;

/**
 * Unit tests for {@link AgentStore}.
 */
class AgentStoreTest {

    @Mock
    private IResourceStorageFactory storageFactory;

    @Mock
    private IDocumentBuilder documentBuilder;

    @Mock
    private DocumentDescriptorStore documentDescriptorStore;

    @Mock
    private IWorkflowStore workflowStore;

    @Mock
    @SuppressWarnings("rawtypes")
    private IResourceStorage resourceStorage;

    private AgentStore agentStore;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        openMocks(this);
        doReturn(resourceStorage).when(storageFactory)
                .create(anyString(), any(IDocumentBuilder.class), any(Class.class), any(String[].class));
        agentStore = new AgentStore(storageFactory, documentBuilder, documentDescriptorStore, () -> workflowStore);
    }

    @Nested
    @DisplayName("create")
    class Create {

        @Test
        @DisplayName("should throw when workflows list contains null element")
        void throwsWhenWorkflowsContainNull() {
            var config = new AgentConfiguration();
            List<URI> workflows = new ArrayList<>();
            workflows.add(null);
            config.setWorkflows(workflows);

            assertThrows(RuntimeException.class, () -> agentStore.create(config));
        }

        @Test
        @DisplayName("should accept empty workflows list")
        void acceptsEmptyWorkflows() throws Exception {
            var config = new AgentConfiguration();
            config.setWorkflows(new ArrayList<>());

            @SuppressWarnings("unchecked")
            IResourceStorage.IResource<AgentConfiguration> mockResource = mock(IResourceStorage.IResource.class);
            when(mockResource.getId()).thenReturn("aabbccdd11223344eeff5566");
            when(mockResource.getVersion()).thenReturn(1);
            doReturn(mockResource).when(resourceStorage).newResource(any());

            agentStore.create(config);

            verify(resourceStorage).newResource(any());
        }
    }

    /**
     * create_sub_agent's provenance is recorded as the next version, guarded on the
     * created one still being current: an in-place stamp left that version current,
     * so a PUT that read it before the stamp passed its version check and erased
     * the marker.
     */
    @Nested
    @DisplayName("stampDynamicOrigin")
    class StampDynamicOrigin {

        private static final String ID = "aabbccdd11223344eeff5566";

        private IResourceStorage<AgentConfiguration> primary;

        @SuppressWarnings("unchecked")
        @BeforeEach
        void primaryView() {
            primary = mock(IResourceStorage.class);
            doReturn(primary).when(resourceStorage).primaryReads();
        }

        @SuppressWarnings("unchecked")
        private void storedVersion(AgentConfiguration config) throws Exception {
            IResourceStorage.IResource<AgentConfiguration> resource = mock(IResourceStorage.IResource.class);
            when(resource.getId()).thenReturn(ID);
            when(resource.getVersion()).thenReturn(1);
            when(resource.getData()).thenReturn(config);
            doReturn(resource).when(primary).read(ID, 1);
        }

        @Test
        @DisplayName("a version that is not current is not found rather than written")
        void missingVersionIsNotFound() throws Exception {
            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> agentStore.stampDynamicOrigin(ID, 1, new AgentConfiguration.DynamicOrigin("p", "c", null, "u")));
            verify(primary, never()).storeHistoryAndUpdate(any(), any(), anyInt());
            verify(primary, never()).storeIfCurrentVersion(any(), anyInt());
        }

        @SuppressWarnings("unchecked")
        @Test
        @DisplayName("writes the marked configuration as version + 1 on the primary, guarded on the created version")
        void stampsTheNextVersion() throws Exception {
            var config = new AgentConfiguration();
            config.setWorkflows(new ArrayList<>());
            config.setCompatibilityGeneration(1);
            storedVersion(config);
            IResourceStorage.IResource<AgentConfiguration> successor = mock(IResourceStorage.IResource.class);
            var written = ArgumentCaptor.forClass(AgentConfiguration.class);
            doReturn(successor).when(primary).newResource(eq(ID), eq(2), written.capture());
            var origin = new AgentConfiguration.DynamicOrigin("parent", "conv-1", null, "user-1");

            Integer marked = agentStore.stampDynamicOrigin(ID, 1, origin);

            assertEquals(2, marked);
            assertSame(origin, written.getValue().getDynamicOrigin());
            assertEquals(1, written.getValue().getCompatibilityGeneration(), "the stamp is not a breaking change");
            verify(primary).storeHistoryAndUpdate(any(), eq(successor), eq(1));
            verify(primary, never()).storeIfCurrentVersion(any(), eq(1));
            verify(resourceStorage, never()).storeHistoryAndUpdate(any(), any(), anyInt());
        }

        @Test
        @DisplayName("a version no longer current is refused, not overwritten")
        void refusesAReplacedVersion() throws Exception {
            var config = new AgentConfiguration();
            config.setWorkflows(new ArrayList<>());
            storedVersion(config);
            doThrow(new IResourceStore.ResourceModifiedException("replaced")).when(primary)
                    .storeHistoryAndUpdate(any(), any(), eq(1));

            assertThrows(IResourceStore.ResourceModifiedException.class,
                    () -> agentStore.stampDynamicOrigin(ID, 1, new AgentConfiguration.DynamicOrigin("p", "c", null, "u")));
        }
    }

    @Nested
    @DisplayName("update")
    class Update {

        @Test
        @DisplayName("should throw when workflows list contains null element")
        void throwsWhenWorkflowsContainNull() {
            var config = new AgentConfiguration();
            List<URI> workflows = new ArrayList<>();
            workflows.add(null);
            config.setWorkflows(workflows);

            assertThrows(RuntimeException.class,
                    () -> agentStore.update("aabbccdd11223344eeff5566", 1, config));
        }
    }

    /**
     * The compatibility generation is the store's to assign: it decides which
     * versions running conversations may move between, so a value in the body —
     * copied forward, exported, synced or forged — must never survive a write.
     */
    @Nested
    @DisplayName("compatibility generation")
    class CompatibilityGeneration {

        private static final String ID = "aabbccdd11223344eeff5566";

        private AgentConfiguration withGeneration(Integer generation) {
            var config = new AgentConfiguration();
            config.setWorkflows(new ArrayList<>());
            config.setCompatibilityGeneration(generation);
            return config;
        }

        /**
         * Version 2 is current and holds {@code previous}; returns what update writes.
         */
        @SuppressWarnings("unchecked")
        private AgentConfiguration update(AgentConfiguration previous, AgentConfiguration next, Boolean compatible) throws Exception {
            IResourceStorage.IResource<AgentConfiguration> stored = mock(IResourceStorage.IResource.class);
            when(stored.getId()).thenReturn(ID);
            when(stored.getVersion()).thenReturn(2);
            when(stored.getData()).thenReturn(previous);
            doReturn(stored).when(resourceStorage).read(ID, 2);
            doReturn(mock(IResourceStorage.IResource.class)).when(resourceStorage).newResource(eq(ID), eq(3), any());

            if (compatible == null) {
                agentStore.update(ID, 2, next);
            } else {
                agentStore.update(ID, 2, next, compatible);
            }
            var written = ArgumentCaptor.forClass(AgentConfiguration.class);
            verify(resourceStorage).newResource(eq(ID), eq(3), written.capture());
            return written.getValue();
        }

        @Test
        @DisplayName("a new agent starts at generation 1, whatever the body claims")
        @SuppressWarnings("unchecked")
        void createStartsAtOne() throws Exception {
            IResourceStorage.IResource<AgentConfiguration> created = mock(IResourceStorage.IResource.class);
            when(created.getId()).thenReturn(ID);
            when(created.getVersion()).thenReturn(1);
            doReturn(created).when(resourceStorage).newResource(any());
            var config = withGeneration(7);

            agentStore.create(config);

            var written = ArgumentCaptor.forClass(AgentConfiguration.class);
            verify(resourceStorage).newResource(written.capture());
            assertEquals(1, written.getValue().getCompatibilityGeneration());
        }

        /**
         * The in-use guard finds an agent's workflow by an exact match on the stored
         * string; the runtime reads only the id and the version. Stored as sent, an
         * extra query parameter hid the agent from the guard.
         */
        @Test
        @DisplayName("a workflow reference is stored in its canonical form, extra query parameters dropped")
        @SuppressWarnings("unchecked")
        void createStoresCanonicalWorkflowUris() throws Exception {
            IResourceStorage.IResource<AgentConfiguration> created = mock(IResourceStorage.IResource.class);
            when(created.getId()).thenReturn(ID);
            when(created.getVersion()).thenReturn(1);
            doReturn(created).when(resourceStorage).newResource(any());
            var config = new AgentConfiguration();
            String canonical = "eddi://ai.labs.workflow/workflowstore/workflows/aaaaaaaaaaaaaaaaaaaaaaaa?version=1";
            config.setWorkflows(new ArrayList<>(List.of(URI.create(canonical + "&extra=x"),
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/bbbbbbbbbbbbbbbbbbbbbbbb?version=2"))));

            agentStore.create(config);

            var written = ArgumentCaptor.forClass(AgentConfiguration.class);
            verify(resourceStorage).newResource(written.capture());
            assertEquals(
                    List.of(URI.create(canonical), URI.create("eddi://ai.labs.workflow/workflowstore/workflows/bbbbbbbbbbbbbbbbbbbbbbbb?version=2")),
                    written.getValue().getWorkflows());
        }

        @Test
        @DisplayName("a compatible update keeps the previous generation")
        void compatibleKeepsGeneration() throws Exception {
            assertEquals(3, update(withGeneration(3), withGeneration(null), true).getCompatibilityGeneration());
        }

        @Test
        @DisplayName("an update not declared compatible is breaking: the next generation")
        void breakingAdvancesGeneration() throws Exception {
            assertEquals(4, update(withGeneration(3), withGeneration(null), false).getCompatibilityGeneration());
        }

        @Test
        @DisplayName("the plain update is breaking")
        void plainUpdateIsBreaking() throws Exception {
            assertEquals(4, update(withGeneration(3), withGeneration(null), null).getCompatibilityGeneration());
        }

        /**
         * The Manager saves by sending back the configuration it read, so the body
         * routinely carries the previous version's generation. Honouring it would make
         * every save compatible; a forged higher one would split a chain.
         */
        @Test
        @DisplayName("a generation in the body is ignored in both directions")
        void bodyValueIgnored() throws Exception {
            assertEquals(4, update(withGeneration(3), withGeneration(3), false).getCompatibilityGeneration(),
                    "a copied-forward generation must not make a breaking save compatible");
        }

        @Test
        @DisplayName("a forged generation in the body cannot pull a compatible save onto another chain")
        void forgedBodyValueIgnored() throws Exception {
            assertEquals(3, update(withGeneration(3), withGeneration(99), true).getCompatibilityGeneration());
        }

        /**
         * A version stored before generations existed is compatible only with itself,
         * so its conversations stay pinned even when the next save is declared
         * compatible: there is no chain to continue, only one to start.
         */
        @Test
        @DisplayName("after a version without a generation, the next one starts a chain at 1 either way")
        void legacyPreviousStartsAChain() throws Exception {
            assertEquals(1, update(withGeneration(null), withGeneration(null), true).getCompatibilityGeneration());
        }

        @Test
        @DisplayName("nextCompatibilityGeneration covers the whole rule")
        void ruleTable() {
            assertEquals(1, AgentStore.nextCompatibilityGeneration(null, true));
            assertEquals(1, AgentStore.nextCompatibilityGeneration(null, false));
            assertEquals(1, AgentStore.nextCompatibilityGeneration(withGeneration(null), true));
            assertEquals(1, AgentStore.nextCompatibilityGeneration(withGeneration(null), false));
            assertEquals(5, AgentStore.nextCompatibilityGeneration(withGeneration(5), true));
            assertEquals(6, AgentStore.nextCompatibilityGeneration(withGeneration(5), false));
        }
    }

    @Nested
    @DisplayName("getAgentDescriptorsContainingWorkflow")
    class GetAgentDescriptorsContainingWorkflow {

        private static final String WORKFLOW_ID = "aabbccdd11223344eeff5566";
        private static final String AGENT_ID_1 = "112233445566778899aabbcc";
        private static final String AGENT_ID_2 = "ffeeddccbbaa998877665544";

        @Test
        @DisplayName("should return descriptors for matching current resources")
        @SuppressWarnings("unchecked")
        void returnsDescriptorsForCurrentResources() throws Exception {
            String workflowUri = "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1";
            var resourceId = createResourceId(AGENT_ID_1, 1);

            doReturn(List.of(resourceId)).when(resourceStorage)
                    .findResourceIdsContaining("workflows", workflowUri);
            doReturn(Collections.emptyList()).when(resourceStorage)
                    .findHistoryResourceIdsContaining("workflows", workflowUri);
            doReturn(1).when(resourceStorage).getCurrentVersion(AGENT_ID_1);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID_1 + "?version=1"));
            when(documentDescriptorStore.readDescriptor(AGENT_ID_1, 1)).thenReturn(descriptor);

            var result = agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 1, false);

            assertEquals(1, result.size());
            assertSame(descriptor, result.get(0));
        }

        @Test
        @DisplayName("should return empty when no matches found")
        @SuppressWarnings("unchecked")
        void returnsEmptyWhenNoMatches() throws Exception {
            String workflowUri = "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1";

            doReturn(Collections.emptyList()).when(resourceStorage)
                    .findResourceIdsContaining("workflows", workflowUri);
            doReturn(Collections.emptyList()).when(resourceStorage)
                    .findHistoryResourceIdsContaining("workflows", workflowUri);

            var result = agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 1, false);

            assertTrue(result.isEmpty());
        }

        @Test
        @DisplayName("a caller-supplied version far above the workflow's current one walks only the versions that exist")
        void clampsVersionWalkToCurrentWorkflowVersion() throws Exception {
            var current = createResourceId(WORKFLOW_ID, 3);
            when(workflowStore.getCurrentResourceId(WORKFLOW_ID)).thenReturn(current);

            agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 2_000_000_000, true);

            verify(resourceStorage, times(3)).findResourceIdsContaining(eq("workflows"), anyString());
            verify(resourceStorage).findResourceIdsContaining("workflows",
                    "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=3");
        }

        /**
         * Descriptors advance only on an HTTP PUT/PATCH, so an in-process update leaves
         * the workflow's descriptor at v1 while the workflow is at v2. The orphan purge
         * and the agent cascade ask at the live version; clamping to the descriptor's
         * v1 never queried v2 and missed every agent pinning it.
         */
        @Test
        @DisplayName("the walk starts at the workflow's live version, not at a stale descriptor's")
        @SuppressWarnings("unchecked")
        void clampUsesLiveWorkflowVersionNotStaleDescriptor() throws Exception {
            var staleDescriptor = createResourceId(WORKFLOW_ID, 1);
            var live = createResourceId(WORKFLOW_ID, 2);
            lenient().when(documentDescriptorStore.getCurrentResourceId(WORKFLOW_ID)).thenReturn(staleDescriptor);
            when(workflowStore.getCurrentResourceId(WORKFLOW_ID)).thenReturn(live);
            String v2 = "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=2";
            doReturn(Collections.emptyList()).when(resourceStorage).findResourceIdsContaining(eq("workflows"), anyString());
            doReturn(Collections.emptyList()).when(resourceStorage).findHistoryResourceIdsContaining(eq("workflows"), anyString());
            doReturn(List.of(createResourceId(AGENT_ID_1, 1))).when(resourceStorage).findResourceIdsContaining("workflows", v2);
            doReturn(1).when(resourceStorage).getCurrentVersion(AGENT_ID_1);
            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID_1 + "?version=1"));
            when(documentDescriptorStore.readDescriptor(AGENT_ID_1, 1)).thenReturn(descriptor);

            var result = agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 2, true);

            assertEquals(1, result.size(), "the agent pinning the live workflow version must be found");
        }

        @Test
        @DisplayName("an exact lookup queries the requested version, even above the workflow's current one")
        void exactLookupIsNotClamped() throws Exception {
            var current = createResourceId(WORKFLOW_ID, 2);
            lenient().when(workflowStore.getCurrentResourceId(WORKFLOW_ID)).thenReturn(current);
            lenient().when(documentDescriptorStore.getCurrentResourceId(WORKFLOW_ID)).thenReturn(current);

            agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 5, false);

            verify(resourceStorage).findResourceIdsContaining("workflows",
                    "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=5");
            verify(resourceStorage, times(1)).findResourceIdsContaining(eq("workflows"), anyString());
        }

        @Test
        @DisplayName("an unknown workflow refuses a walk above the ceiling rather than truncating it")
        void refusesWalkAboveCeilingWhenWorkflowUnknown() throws Exception {
            when(workflowStore.getCurrentResourceId(WORKFLOW_ID))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

            assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, Integer.MAX_VALUE, true));
            verify(resourceStorage, never()).findResourceIdsContaining(anyString(), anyString());
        }

        @Test
        @DisplayName("an unknown workflow still walks a version within the ceiling in full")
        void walksWithinCeilingWhenWorkflowUnknown() throws Exception {
            when(workflowStore.getCurrentResourceId(WORKFLOW_ID))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

            agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, ResourceUtilities.MAX_REVERSE_LOOKUP_VERSIONS, true);

            verify(resourceStorage, times(ResourceUtilities.MAX_REVERSE_LOOKUP_VERSIONS))
                    .findResourceIdsContaining(eq("workflows"), anyString());
        }

        @Test
        @DisplayName("should include history resources")
        @SuppressWarnings("unchecked")
        void includesHistoryResources() throws Exception {
            String workflowUri = "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1";
            var historyResourceId = createResourceId(AGENT_ID_1, 1);

            doReturn(Collections.emptyList()).when(resourceStorage)
                    .findResourceIdsContaining("workflows", workflowUri);
            doReturn(List.of(historyResourceId)).when(resourceStorage)
                    .findHistoryResourceIdsContaining("workflows", workflowUri);
            doReturn(1).when(resourceStorage).getCurrentVersion(AGENT_ID_1);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID_1 + "?version=1"));
            when(documentDescriptorStore.readDescriptor(AGENT_ID_1, 1)).thenReturn(descriptor);

            var result = agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 1, false);

            assertEquals(1, result.size());
        }

        @Test
        @DisplayName("should skip resources with version below current")
        @SuppressWarnings("unchecked")
        void skipsOldVersions() throws Exception {
            String workflowUri = "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1";
            // Resource found at version 1, but current version is 2
            var resourceId = createResourceId(AGENT_ID_1, 1);

            doReturn(List.of(resourceId)).when(resourceStorage)
                    .findResourceIdsContaining("workflows", workflowUri);
            doReturn(Collections.emptyList()).when(resourceStorage)
                    .findHistoryResourceIdsContaining("workflows", workflowUri);
            // Current version is 2, so version 1 result should be skipped
            doReturn(2).when(resourceStorage).getCurrentVersion(AGENT_ID_1);

            var result = agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 1, false);

            assertTrue(result.isEmpty());
            verify(documentDescriptorStore, never()).readDescriptor(anyString(), anyInt());
        }

        @Test
        @DisplayName("should deduplicate by resource ID")
        @SuppressWarnings("unchecked")
        void deduplicatesByResourceId() throws Exception {
            String workflowUri = "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1";
            // Same agent ID appears in both current and history
            var currentId = createResourceId(AGENT_ID_1, 1);
            var historyId = createResourceId(AGENT_ID_1, 1);

            doReturn(List.of(currentId)).when(resourceStorage)
                    .findResourceIdsContaining("workflows", workflowUri);
            doReturn(List.of(historyId)).when(resourceStorage)
                    .findHistoryResourceIdsContaining("workflows", workflowUri);
            doReturn(1).when(resourceStorage).getCurrentVersion(AGENT_ID_1);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID_1 + "?version=1"));
            when(documentDescriptorStore.readDescriptor(AGENT_ID_1, 1)).thenReturn(descriptor);

            var result = agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 1, false);

            // Should only have one entry despite two IDs matching
            assertEquals(1, result.size());
        }

        @Test
        @DisplayName("should handle ResourceNotFoundException gracefully by skipping deleted resources")
        @SuppressWarnings("unchecked")
        void skipsDeletedResources() throws Exception {
            String workflowUri = "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1";
            var resourceId = createResourceId(AGENT_ID_1, 1);

            doReturn(List.of(resourceId)).when(resourceStorage)
                    .findResourceIdsContaining("workflows", workflowUri);
            doReturn(Collections.emptyList()).when(resourceStorage)
                    .findHistoryResourceIdsContaining("workflows", workflowUri);
            doReturn(1).when(resourceStorage).getCurrentVersion(AGENT_ID_1);

            when(documentDescriptorStore.readDescriptor(AGENT_ID_1, 1))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("deleted"));

            var result = agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 1, false);

            assertTrue(result.isEmpty());
        }

        @Test
        @DisplayName("with includePreviousVersions should iterate through previous workflow versions")
        @SuppressWarnings("unchecked")
        void iteratesPreviousVersions() throws Exception {
            // Version 2 matches
            String workflowUriV2 = "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=2";
            var resourceIdV2 = createResourceId(AGENT_ID_1, 1);
            doReturn(List.of(resourceIdV2)).when(resourceStorage)
                    .findResourceIdsContaining("workflows", workflowUriV2);
            doReturn(Collections.emptyList()).when(resourceStorage)
                    .findHistoryResourceIdsContaining("workflows", workflowUriV2);

            // Version 1 matches a different agent
            String workflowUriV1 = "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1";
            var resourceIdV1 = createResourceId(AGENT_ID_2, 1);
            doReturn(List.of(resourceIdV1)).when(resourceStorage)
                    .findResourceIdsContaining("workflows", workflowUriV1);
            doReturn(Collections.emptyList()).when(resourceStorage)
                    .findHistoryResourceIdsContaining("workflows", workflowUriV1);

            doReturn(1).when(resourceStorage).getCurrentVersion(AGENT_ID_1);
            doReturn(1).when(resourceStorage).getCurrentVersion(AGENT_ID_2);

            var descriptor1 = new DocumentDescriptor();
            descriptor1.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID_1 + "?version=1"));
            when(documentDescriptorStore.readDescriptor(AGENT_ID_1, 1)).thenReturn(descriptor1);

            var descriptor2 = new DocumentDescriptor();
            descriptor2.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID_2 + "?version=1"));
            when(documentDescriptorStore.readDescriptor(AGENT_ID_2, 1)).thenReturn(descriptor2);

            var result = agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 2, true);

            assertEquals(2, result.size());
        }

        @Test
        @DisplayName("should return multiple descriptors for different agents")
        @SuppressWarnings("unchecked")
        void returnsMultipleDescriptors() throws Exception {
            String workflowUri = "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1";
            var resourceId1 = createResourceId(AGENT_ID_1, 1);
            var resourceId2 = createResourceId(AGENT_ID_2, 1);

            doReturn(List.of(resourceId1, resourceId2)).when(resourceStorage)
                    .findResourceIdsContaining("workflows", workflowUri);
            doReturn(Collections.emptyList()).when(resourceStorage)
                    .findHistoryResourceIdsContaining("workflows", workflowUri);
            doReturn(1).when(resourceStorage).getCurrentVersion(AGENT_ID_1);
            doReturn(1).when(resourceStorage).getCurrentVersion(AGENT_ID_2);

            var descriptor1 = new DocumentDescriptor();
            descriptor1.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID_1 + "?version=1"));
            when(documentDescriptorStore.readDescriptor(AGENT_ID_1, 1)).thenReturn(descriptor1);

            var descriptor2 = new DocumentDescriptor();
            descriptor2.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID_2 + "?version=1"));
            when(documentDescriptorStore.readDescriptor(AGENT_ID_2, 1)).thenReturn(descriptor2);

            var result = agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 1, false);

            assertEquals(2, result.size());
        }

        /**
         * A soft-deleted Agent keeps a history row that still contains the workflow
         * URI, so the history search returns it — but it has no current row, and
         * {@code getCurrentVersion} answers -1, which made {@code getCurrentResourceId}
         * throw. The throw was unguarded, so ONE soft-deleted Agent turned this whole
         * listing into a 404 and made {@code DELETE ?cascade=true} on any other Agent
         * stop cascading, silently (the caller swallows the exception and logs "Failed
         * to cascade-delete").
         */
        @Test
        @DisplayName("a soft-deleted Agent in the history hits is skipped, not fatal")
        @SuppressWarnings("unchecked")
        void skipsHistoryOnlyAgentsWithNoCurrentVersion() throws Exception {
            String workflowUri = "eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1";

            doReturn(List.of(createResourceId(AGENT_ID_2, 1))).when(resourceStorage)
                    .findResourceIdsContaining("workflows", workflowUri);
            // AGENT_ID_1 was soft-deleted: history still matches, no current row.
            doReturn(List.of(createResourceId(AGENT_ID_1, 1))).when(resourceStorage)
                    .findHistoryResourceIdsContaining("workflows", workflowUri);
            doReturn(-1).when(resourceStorage).getCurrentVersion(AGENT_ID_1);
            doReturn(1).when(resourceStorage).getCurrentVersion(AGENT_ID_2);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID_2 + "?version=1"));
            when(documentDescriptorStore.readDescriptor(AGENT_ID_2, 1)).thenReturn(descriptor);

            var result = agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 1, false);

            assertEquals(1, result.size());
            assertSame(descriptor, result.get(0));
            verify(documentDescriptorStore, never()).readDescriptor(eq(AGENT_ID_1), anyInt());
        }
    }

    @Nested
    @DisplayName("userMemoryConfig validation")
    class UserMemoryConfigValidation {

        /**
         * The {@code >= 1} rule used to live in the Jackson setter, which runs on every
         * READ — so an agent stored before the rule existed could no longer be loaded,
         * deployed, exported or even repaired by PUT. It belongs on the write path.
         *
         * <p>
         * The config is built OUTSIDE {@code assertThrows} deliberately. Built inside
         * the lambda, the old setter's own throw satisfied the assertion, so the test
         * passed whether or not {@code create} validated anything at all — it pinned
         * the defect rather than the fix. Out here, a setter that still throws fails
         * the test before {@code create} is ever reached.
         * </p>
         */
        @Test
        @DisplayName("create rejects summarizeTargetEntries < 1")
        void createRejectsZeroTargetEntries() {
            AgentConfiguration config = configWithTargetEntries(0);

            assertThrows(IllegalArgumentException.class, () -> agentStore.create(config));
        }

        @Test
        @DisplayName("update rejects summarizeTargetEntries < 1")
        void updateRejectsZeroTargetEntries() {
            AgentConfiguration config = configWithTargetEntries(0);

            assertThrows(IllegalArgumentException.class, () -> agentStore.update("aabbccdd11223344eeff5566", 1, config));
        }

        @Test
        @DisplayName("create accepts a value inside the bound")
        @SuppressWarnings("unchecked")
        void acceptsValidTargetEntries() throws Exception {
            AgentConfiguration config = configWithTargetEntries(1);
            IResourceStorage.IResource<AgentConfiguration> mockResource = mock(IResourceStorage.IResource.class);
            when(mockResource.getId()).thenReturn("aabbccdd11223344eeff5566");
            when(mockResource.getVersion()).thenReturn(1);
            doReturn(mockResource).when(resourceStorage).newResource(any());

            assertDoesNotThrow(() -> agentStore.create(config));
        }

        /**
         * The write-time check has to bound the update in BOTH directions, and one test
         * asserts both because either half alone is satisfied by code that does not
         * implement the rule.
         *
         * <p>
         * A legal config must reach the store: only the rejecting cases were pinned at
         * first, so a guard that refused every update — or one wired before the wrong
         * call — would have looked exactly as green while every agent edit in the
         * product failed with a 400.
         * </p>
         *
         * <p>
         * And an illegal one must be refused <em>before the store is touched at
         * all</em> — not read, not versioned, not written. That is what
         * {@code validateUserMemoryConfig(agentConfiguration)} sitting ahead of
         * {@code super.update} buys: drop that call and the out-of-bounds config below
         * is persisted as the next version like any other. Asserting only "a valid
         * value is stored" cannot see that, because a valid value is stored either way.
         * </p>
         */
        @Test
        @DisplayName("update stores a value inside the bound and refuses one outside it before writing")
        @SuppressWarnings("unchecked")
        void updateAcceptsValidTargetEntries() throws Exception {
            AgentConfiguration config = configWithTargetEntries(5);

            IResourceStorage.IResource<AgentConfiguration> stored = mock(IResourceStorage.IResource.class);
            when(stored.getId()).thenReturn("aabbccdd11223344eeff5566");
            when(stored.getVersion()).thenReturn(2);
            doReturn(stored).when(resourceStorage).read("aabbccdd11223344eeff5566", 2);

            IResourceStorage.IResource<AgentConfiguration> successor = mock(IResourceStorage.IResource.class);
            doReturn(successor).when(resourceStorage).newResource("aabbccdd11223344eeff5566", 3, config);

            Integer newVersion = agentStore.update("aabbccdd11223344eeff5566", 2, config);

            assertEquals(3, newVersion, "a valid update must be persisted as the next version");
            verify(resourceStorage).storeHistoryAndUpdate(any(), eq(successor), eq(2));

            // Same store, same id, same live version — only the value moves out of
            // bounds. Nothing about this second call may reach the storage layer.
            clearInvocations(resourceStorage);
            AgentConfiguration outOfBounds = configWithTargetEntries(0);

            assertThrows(IllegalArgumentException.class,
                    () -> agentStore.update("aabbccdd11223344eeff5566", 2, outOfBounds));

            verifyNoInteractions(resourceStorage);
        }

        /**
         * The Dream block is optional at both levels. An Agent that configures user
         * memory without configuring Dream consolidation must not be rejected by a rule
         * about a field it never set.
         */
        @Test
        @DisplayName("a userMemoryConfig without a dream block is accepted")
        @SuppressWarnings("unchecked")
        void userMemoryWithoutDreamIsAccepted() throws Exception {
            var config = new AgentConfiguration();
            config.setWorkflows(new ArrayList<>());
            var userMemory = new AgentConfiguration.UserMemoryConfig();
            // Explicitly absent, which is what `"dream": null` in stored JSON produces —
            // the field defaults to an instance, so only this reaches the null branch.
            userMemory.setDream(null);
            config.setUserMemoryConfig(userMemory);

            IResourceStorage.IResource<AgentConfiguration> mockResource = mock(IResourceStorage.IResource.class);
            when(mockResource.getId()).thenReturn("aabbccdd11223344eeff5566");
            when(mockResource.getVersion()).thenReturn(1);
            doReturn(mockResource).when(resourceStorage).newResource(any());

            assertDoesNotThrow(() -> agentStore.create(config));
        }

        @Test
        @DisplayName("a document already stored with 0 still deserializes")
        void storedZeroStillLoads() {
            // The setter must be a plain assignment: Jackson calls it on every MongoDB
            // read, ZIP import and instance sync.
            var dream = new AgentConfiguration.DreamConfig();
            assertDoesNotThrow(() -> dream.setSummarizeTargetEntries(0));
            assertEquals(0, dream.getSummarizeTargetEntries());
        }

        private AgentConfiguration configWithTargetEntries(int targetEntries) {
            var config = new AgentConfiguration();
            config.setWorkflows(new ArrayList<>());
            var userMemory = new AgentConfiguration.UserMemoryConfig();
            var dream = new AgentConfiguration.DreamConfig();
            dream.setSummarizeTargetEntries(targetEntries);
            userMemory.setDream(dream);
            config.setUserMemoryConfig(userMemory);
            return config;
        }
    }

    private IResourceStore.IResourceId createResourceId(String id, int version) {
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

    /**
     * The delete guard acts on this lookup, so it reads from the primary: on the
     * client default (nearest) a lagging secondary could miss the agent version
     * that lists the workflow being deleted.
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("findAgentVersionsListing reads from the primary, not the nearest member")
    void findAgentVersionsListing_readsFromThePrimary() {
        IResourceStorage<AgentConfiguration> primary = mock(IResourceStorage.class);
        doReturn(primary).when(resourceStorage).primaryReads();
        List<String> uris = List.of("eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=1");
        IResourceStore.IResourceId live = mock(IResourceStore.IResourceId.class);
        when(primary.findResourceIdsContainingAny(AgentStore.WORKFLOWS_FIELD, uris)).thenReturn(List.of(live));
        when(primary.findHistoryResourceIdsContainingAny(AgentStore.WORKFLOWS_FIELD, uris)).thenReturn(List.of());

        var found = agentStore.findAgentVersionsListing(uris);

        assertEquals(List.of(live), found.live());
        verify(resourceStorage, never()).findResourceIdsContainingAny(anyString(), anyCollection());
        verify(resourceStorage, never()).findHistoryResourceIdsContainingAny(anyString(), anyCollection());
    }
}
