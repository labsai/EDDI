/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.rest;

import ai.labs.eddi.engine.groups.lessons.ILessonHistoryStore;
import ai.labs.eddi.engine.groups.outcomes.OutcomeEventService;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStore;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestAgentGroupStore}.
 */
class RestAgentGroupStoreTest {

    private IAgentGroupStore groupStore;
    private IDocumentDescriptorStore documentDescriptorStore;
    private IJsonSchemaCreator jsonSchemaCreator;
    private IGroupWorkspaceStore workspaceStore;
    private IScheduleStore scheduleStore;
    private RestAgentGroupStore restStore;

    @BeforeEach
    void setUp() {
        groupStore = mock(IAgentGroupStore.class);
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        jsonSchemaCreator = mock(IJsonSchemaCreator.class);
        workspaceStore = mock(IGroupWorkspaceStore.class);
        scheduleStore = mock(IScheduleStore.class);
        restStore = new RestAgentGroupStore(groupStore, documentDescriptorStore, jsonSchemaCreator, workspaceStore, scheduleStore,
                mock(ResourceAccessGuard.class));
    }

    @Test
    @DisplayName("updateGroup refuses a caller without EDIT before it reads the stored version for its checks")
    void updateChecksEditAccessBeforeReading() throws Exception {
        var guard = mock(ResourceAccessGuard.class);
        doThrow(new ForbiddenException("no access")).when(guard).requireAccess(eq("g1"), eq(AccessLevel.EDIT), anyString());
        var store = new RestAgentGroupStore(groupStore, documentDescriptorStore, jsonSchemaCreator, workspaceStore, scheduleStore, guard);

        assertThrows(ForbiddenException.class, () -> store.updateGroup("g1", 1, new AgentGroupConfiguration()));
        verify(groupStore, never()).read(anyString(), anyInt());
        verify(groupStore, never()).update(anyString(), anyInt(), any());
    }

    @Nested
    @DisplayName("readJsonSchema")
    class ReadJsonSchema {

        @Test
        @DisplayName("should return 200 with schema")
        void returnsSchema() throws Exception {
            when(jsonSchemaCreator.generateSchema(AgentGroupConfiguration.class)).thenReturn("{}");

            Response response = restStore.readJsonSchema();

            assertEquals(200, response.getStatus());
            assertEquals("{}", response.getEntity());
        }
    }

    @Nested
    @DisplayName("readDiscussionStyles")
    class ReadDiscussionStyles {

        @Test
        @DisplayName("should return all discussion styles")
        void returnsAllStyles() {
            Response response = restStore.readDiscussionStyles();

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> styles = (List<Map<String, Object>>) response.getEntity();
            assertEquals(DiscussionStyle.values().length, styles.size());
        }

        @Test
        @DisplayName("should include ROUND_TABLE style")
        void includesRoundTable() {
            Response response = restStore.readDiscussionStyles();

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> styles = (List<Map<String, Object>>) response.getEntity();
            boolean found = styles.stream().anyMatch(s -> "ROUND_TABLE".equals(s.get("style")));
            assertTrue(found, "Should include ROUND_TABLE style");
        }

        @Test
        @DisplayName("each style should have description and phases")
        void stylesHaveMetadata() {
            Response response = restStore.readDiscussionStyles();

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> styles = (List<Map<String, Object>>) response.getEntity();
            for (var style : styles) {
                assertNotNull(style.get("description"), "Each style should have a description");
                assertNotNull(style.get("phases"), "Each style should have phases");
            }
        }
    }

    @Nested
    @DisplayName("readGroup")
    class ReadGroup {

        @Test
        @DisplayName("should delegate to restVersionInfo")
        void delegatesToVersionInfo() throws Exception {
            var config = new AgentGroupConfiguration();
            config.setName("Test Group");
            when(groupStore.read(eq("group-1"), eq(1))).thenReturn(config);

            AgentGroupConfiguration result = restStore.readGroup("group-1", 1);

            assertEquals("Test Group", result.getName());
        }
    }

    @Nested
    @DisplayName("deleteGroup")
    class DeleteGroup {

        @Test
        @DisplayName("should delegate to restVersionInfo")
        void delegatesToVersionInfo() throws Exception {
            when(groupStore.getCurrentResourceId("group-1"))
                    .thenReturn(createResourceId("group-1", 1));

            restStore.deleteGroup("group-1", 1, false);

            verify(groupStore).delete("group-1", 1);
        }

        @Test
        @DisplayName("I13: a PERMANENT delete cascades to the standing workspace")
        void permanentDelete_cascadesToWorkspace() throws Exception {
            when(groupStore.getCurrentResourceId("group-1"))
                    .thenReturn(createResourceId("group-1", 1));

            restStore.deleteGroup("group-1", 1, true);

            verify(groupStore).deleteAllPermanently("group-1");
            verify(workspaceStore).deleteByGroupId("group-1");
        }

        @Test
        @DisplayName("a PERMANENT delete retires the cadence schedules BEFORE the workspace — no orphan fires")
        void permanentDelete_retiresCadenceSchedulesFirst() throws Exception {
            when(groupStore.getCurrentResourceId("group-1"))
                    .thenReturn(createResourceId("group-1", 1));
            var workspace = new GroupWorkspace();
            workspace.setGroupId("group-1");
            workspace.addCadence(new GroupWorkspace.Cadence(
                    "c-1", "sched-1", null, 5, null, "pm"));
            workspace.addCadence(new GroupWorkspace.Cadence(
                    "c-2", "sched-2", null, 5, null, "pm"));
            when(workspaceStore.find("group-1")).thenReturn(workspace);

            restStore.deleteGroup("group-1", 1, true);

            // Review finding: enabled ScheduleConfigurations outlived the deleted
            // workspace and fired "No workspace exists" forever. InOrder pins the
            // crash-recoverable ORDER, not just the calls — deleting the workspace
            // first would leave unreachable schedules on a crash in between.
            var inOrder = inOrder(scheduleStore, workspaceStore);
            inOrder.verify(scheduleStore).deleteSchedule("sched-1");
            inOrder.verify(scheduleStore).deleteSchedule("sched-2");
            inOrder.verify(workspaceStore).deleteByGroupId("group-1");
        }

        @Test
        @DisplayName("a PERMANENT delete also drops the team's outcome events; a soft delete keeps them")
        void permanentDelete_dropsOutcomes() throws Exception {
            when(groupStore.getCurrentResourceId("group-1")).thenReturn(createResourceId("group-1", 1));
            var outcomes = mock(OutcomeEventService.class);
            restStore.outcomeEventService = outcomes;

            restStore.deleteGroup("group-1", 1, false);
            verify(outcomes, never()).deleteForGroup(anyString());

            restStore.deleteGroup("group-1", 1, true);
            verify(outcomes).deleteForGroup("group-1");
        }

        @Test
        @DisplayName("a PERMANENT delete also drops the team's lesson history; a soft delete keeps it")
        void permanentDelete_dropsLessonHistory() throws Exception {
            when(groupStore.getCurrentResourceId("group-1")).thenReturn(createResourceId("group-1", 1));
            var history = mock(ILessonHistoryStore.class);
            restStore.lessonHistoryStore = history;

            restStore.deleteGroup("group-1", 1, false);
            verify(history, never()).deleteByGroup(anyString());

            restStore.deleteGroup("group-1", 1, true);
            verify(history).deleteByGroup("group-1");
        }

        @Test
        @DisplayName("a PERMANENT delete also removes the lesson-consolidation schedule; a soft delete keeps it")
        void permanentDelete_removesLessonConsolidationSchedule() throws Exception {
            when(groupStore.getCurrentResourceId("group-1")).thenReturn(createResourceId("group-1", 1));

            restStore.deleteGroup("group-1", 1, false);
            verify(scheduleStore, never()).deleteSchedulesByName(anyString());

            restStore.deleteGroup("group-1", 1, true);
            verify(scheduleStore).deleteSchedulesByName("lesson-consolidation-group-1");
        }

        @Test
        @DisplayName("I13: a soft (versioned) delete keeps the workspace — the group can come back")
        void softDelete_keepsWorkspace() throws Exception {
            when(groupStore.getCurrentResourceId("group-1"))
                    .thenReturn(createResourceId("group-1", 1));

            restStore.deleteGroup("group-1", 1, false);

            verify(workspaceStore, never()).deleteByGroupId(anyString());
        }
    }

    @Nested
    @DisplayName("getCurrentResourceId")
    class GetCurrentResourceId {

        @Test
        @DisplayName("should delegate to group store")
        void delegatesToStore() throws Exception {
            var resourceId = createResourceId("group-1", 3);
            when(groupStore.getCurrentResourceId("group-1")).thenReturn(resourceId);

            var result = restStore.getCurrentResourceId("group-1");

            assertEquals("group-1", result.getId());
            assertEquals(3, result.getVersion());
        }

        @Test
        @DisplayName("should propagate ResourceNotFoundException")
        void propagatesNotFound() throws Exception {
            when(groupStore.getCurrentResourceId("missing"))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("not found"));

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> restStore.getCurrentResourceId("missing"));
        }
    }

    @Nested
    @DisplayName("getResourceURI")
    class GetResourceURI {

        @Test
        @DisplayName("should return non-null URI")
        void returnsUri() {
            String uri = restStore.getResourceURI();
            assertNotNull(uri);
        }
    }

    @Nested
    @DisplayName("syncDescriptor — resource URI construction")
    class SyncDescriptorResourceUri {

        /**
         * Regression test for the bug where syncDescriptor used the bare string
         * "version" instead of versionQueryParam ("?version="), causing the resource
         * URI to be stored as: eddi://ai.labs.group/groupstore/groups/IDversion1
         * instead of the correct: eddi://ai.labs.group/groupstore/groups/ID?version=1
         */
        @Test
        @DisplayName("createGroup should produce descriptor with ?version= query param, not concatenated 'version'")
        void createGroup_descriptorResourceUri_containsQueryParam() throws Exception {
            var config = new AgentGroupConfiguration();
            config.setName("URI Test Group");
            config.setDescription("Regression test");

            String newId = "6a1f2a825e0172b6b7d9219f";
            int newVersion = 1;
            var resourceId = createResourceId(newId, newVersion);

            when(groupStore.create(any(AgentGroupConfiguration.class))).thenReturn(resourceId);
            when(groupStore.getCurrentResourceId(newId)).thenReturn(resourceId);
            // Descriptor does not exist yet (create path)
            when(documentDescriptorStore.readDescriptor(eq(newId), eq(newVersion)))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("not found"));

            restStore.createGroup(config);

            // Capture the descriptor that was created
            var descriptorCaptor = org.mockito.ArgumentCaptor.forClass(
                    DocumentDescriptor.class);
            verify(documentDescriptorStore).createDescriptor(eq(newId), eq(newVersion), descriptorCaptor.capture(), any());

            var descriptor = descriptorCaptor.getValue();
            assertNotNull(descriptor.getResource(), "Descriptor resource URI must not be null");

            String resourceUri = descriptor.getResource().toString();
            // Must contain ?version= as a query param separator
            assertTrue(resourceUri.contains("?version="),
                    "Resource URI must use '?version=' query param, got: " + resourceUri);
            // Must NOT have 'version' concatenated into the path (the old bug)
            assertFalse(resourceUri.contains(newId + "version"),
                    "Resource URI must not concatenate 'version' into the ID, got: " + resourceUri);
            // The full URI should end with the expected pattern
            assertTrue(resourceUri.endsWith(newId + "?version=" + newVersion),
                    "Resource URI should end with ID?version=N, got: " + resourceUri);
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
}
