/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.documents.job.DocumentJobSchedules;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("document library reaper schedule")
class DocumentLibrarySchedulesTest {

    static ScheduleConfiguration schedule(String name, String agentId, Map<String, Object> metadata) {
        ScheduleConfiguration schedule = new ScheduleConfiguration();
        schedule.setName(name);
        schedule.setAgentId(agentId);
        schedule.setMetadata(metadata);
        return schedule;
    }

    @Nested
    @DisplayName("DocumentLibrarySchedules")
    class Markers {

        @Test
        void isReaper() {
            assertTrue(DocumentLibrarySchedules.isReaper(DocumentLibrarySchedules.reaperMetadata()));
            assertFalse(DocumentLibrarySchedules.isReaper(null));
            assertFalse(DocumentLibrarySchedules.isReaper(Map.of(DocumentLibrarySchedules.METADATA_TYPE_KEY, "other")));
            assertFalse(DocumentLibrarySchedules.isReaper(DocumentJobSchedules.sweeperMetadata()), "not the job sweeper");
            assertFalse(DocumentJobSchedules.isSweeper(DocumentLibrarySchedules.reaperMetadata()), "and the other way round");
        }

        @Test
        @DisplayName("a client body claiming the name or the marker is recognised")
        void claims() {
            assertFalse(DocumentLibrarySchedules.claims(null));
            assertFalse(DocumentLibrarySchedules.claims(schedule("nightly", null, Map.of("x", "y"))));
            assertTrue(DocumentLibrarySchedules.claims(schedule("anything", null, Map.of(DocumentLibrarySchedules.METADATA_TYPE_KEY, "x"))));
            assertTrue(DocumentLibrarySchedules.claims(schedule("  Document-Library-Reaper ", "agent-1", null)));
        }

        @Test
        void isSystem() {
            assertFalse(DocumentLibrarySchedules.isSystem(null));
            assertFalse(DocumentLibrarySchedules.isSystem(schedule("nightly", null, null)));
            assertTrue(DocumentLibrarySchedules.isSystem(schedule("nightly", null, DocumentLibrarySchedules.reaperMetadata())));
            assertTrue(DocumentLibrarySchedules.isSystem(schedule(DocumentLibrarySchedules.SCHEDULE_NAME, null, null)));
            assertFalse(DocumentLibrarySchedules.isSystem(schedule(DocumentLibrarySchedules.SCHEDULE_NAME, "agent-1", null)));
        }
    }

    @Nested
    @DisplayName("DocumentLibraryReaperSchedule")
    class Ensure {

        @Test
        @DisplayName("creates the marked hourly heartbeat schedule when missing")
        void createsWhenMissing() throws Exception {
            IScheduleStore store = mock(IScheduleStore.class);
            when(store.readScheduleByName(DocumentLibrarySchedules.SCHEDULE_NAME)).thenReturn(Optional.empty());
            when(store.readAllSchedules(anyInt(), anyInt(), anyBoolean())).thenReturn(List.of());
            new DocumentLibraryReaperSchedule(store).ensure();
            ArgumentCaptor<ScheduleConfiguration> created = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(store).createSchedule(created.capture());
            ScheduleConfiguration schedule = created.getValue();
            assertEquals(DocumentLibrarySchedules.SCHEDULE_NAME, schedule.getName());
            assertEquals(ScheduleConfiguration.TriggerType.HEARTBEAT, schedule.getTriggerType());
            assertEquals(3_600L, schedule.getHeartbeatIntervalSeconds().longValue());
            assertTrue(schedule.isEnabled());
            assertTrue(DocumentLibrarySchedules.isReaper(schedule.getMetadata()));
        }

        @Test
        @DisplayName("is idempotent: an existing marked schedule, by name or by scan, is kept")
        void keepsExisting() throws Exception {
            IScheduleStore store = mock(IScheduleStore.class);
            when(store.readScheduleByName(DocumentLibrarySchedules.SCHEDULE_NAME))
                    .thenReturn(Optional.of(schedule(DocumentLibrarySchedules.SCHEDULE_NAME, null, DocumentLibrarySchedules.reaperMetadata())));
            new DocumentLibraryReaperSchedule(store).ensure();
            verify(store, never()).createSchedule(any());

            IScheduleStore renamed = mock(IScheduleStore.class);
            when(renamed.readScheduleByName(DocumentLibrarySchedules.SCHEDULE_NAME)).thenReturn(Optional.empty());
            when(renamed.readAllSchedules(anyInt(), anyInt(), anyBoolean()))
                    .thenReturn(List.of(schedule("other name", null, DocumentLibrarySchedules.reaperMetadata())));
            new DocumentLibraryReaperSchedule(renamed).ensure();
            verify(renamed, never()).createSchedule(any());
        }

        @Test
        @DisplayName("never throws")
        void safe() throws Exception {
            IScheduleStore store = mock(IScheduleStore.class);
            when(store.readScheduleByName(any())).thenThrow(new RuntimeException("down"));
            assertDoesNotThrow(() -> new DocumentLibraryReaperSchedule(store).ensure());
        }
    }
}
