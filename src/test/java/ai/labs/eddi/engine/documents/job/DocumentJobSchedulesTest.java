/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("document job sweeper schedule")
class DocumentJobSchedulesTest {

    static ScheduleConfiguration schedule(String name, String agentId, Map<String, Object> metadata) {
        ScheduleConfiguration schedule = new ScheduleConfiguration();
        schedule.setName(name);
        schedule.setAgentId(agentId);
        schedule.setMetadata(metadata);
        return schedule;
    }

    @Nested
    @DisplayName("DocumentJobSchedules")
    class Markers {

        @Test
        void isSweeper() {
            assertTrue(DocumentJobSchedules.isSweeper(DocumentJobSchedules.sweeperMetadata()));
            assertFalse(DocumentJobSchedules.isSweeper(null));
            assertFalse(DocumentJobSchedules.isSweeper(Map.of()));
            assertFalse(DocumentJobSchedules.isSweeper(Map.of(DocumentJobSchedules.METADATA_TYPE_KEY, "other")));
        }

        @Test
        @DisplayName("a client body claiming the name or the marker is recognised")
        void claims() {
            assertFalse(DocumentJobSchedules.claims(null));
            assertFalse(DocumentJobSchedules.claims(schedule("nightly", null, Map.of("x", "y"))));
            assertTrue(DocumentJobSchedules.claims(schedule("anything", null, Map.of(DocumentJobSchedules.METADATA_TYPE_KEY, "whatever"))));
            assertTrue(DocumentJobSchedules.claims(schedule("  Document-Job-Sweeper ", "agent-1", null)));
        }

        @Test
        void isSystem() {
            assertFalse(DocumentJobSchedules.isSystem(null));
            assertFalse(DocumentJobSchedules.isSystem(schedule("nightly", null, null)));
            assertTrue(DocumentJobSchedules.isSystem(schedule("nightly", null, DocumentJobSchedules.sweeperMetadata())));
            assertTrue(DocumentJobSchedules.isSystem(schedule(DocumentJobSchedules.SCHEDULE_NAME, null, null)));
            assertFalse(DocumentJobSchedules.isSystem(schedule(DocumentJobSchedules.SCHEDULE_NAME, "agent-1", null)));
        }
    }

    @Nested
    @DisplayName("DocumentJobSweeperSchedule")
    class Ensure {

        @Test
        @DisplayName("creates the marked heartbeat schedule when missing")
        void createsWhenMissing() throws Exception {
            IScheduleStore store = mock(IScheduleStore.class);
            when(store.readScheduleByName(DocumentJobSchedules.SCHEDULE_NAME)).thenReturn(Optional.empty());
            when(store.readAllSchedules(anyInt(), anyInt(), anyBoolean())).thenReturn(List.of());
            new DocumentJobSweeperSchedule(store).ensure();
            ArgumentCaptor<ScheduleConfiguration> created = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(store).createSchedule(created.capture());
            ScheduleConfiguration schedule = created.getValue();
            assertEquals(DocumentJobSchedules.SCHEDULE_NAME, schedule.getName());
            assertEquals(ScheduleConfiguration.TriggerType.HEARTBEAT, schedule.getTriggerType());
            assertEquals(DocumentJobSchedules.SWEEP_INTERVAL_SECONDS, schedule.getHeartbeatIntervalSeconds().longValue());
            assertTrue(schedule.isEnabled());
            assertTrue(DocumentJobSchedules.isSweeper(schedule.getMetadata()));
        }

        @Test
        @DisplayName("is idempotent: an existing marked schedule, by name or by scan, is kept")
        void keepsExisting() throws Exception {
            IScheduleStore store = mock(IScheduleStore.class);
            when(store.readScheduleByName(DocumentJobSchedules.SCHEDULE_NAME))
                    .thenReturn(Optional.of(schedule(DocumentJobSchedules.SCHEDULE_NAME, null, DocumentJobSchedules.sweeperMetadata())));
            new DocumentJobSweeperSchedule(store).ensure();
            verify(store, never()).createSchedule(any());

            IScheduleStore renamed = mock(IScheduleStore.class);
            when(renamed.readScheduleByName(DocumentJobSchedules.SCHEDULE_NAME))
                    .thenReturn(Optional.of(schedule(DocumentJobSchedules.SCHEDULE_NAME, "agent-1", null)));
            when(renamed.readAllSchedules(anyInt(), anyInt(), anyBoolean()))
                    .thenReturn(List.of(schedule("other name", null, DocumentJobSchedules.sweeperMetadata())));
            new DocumentJobSweeperSchedule(renamed).ensure();
            verify(renamed, never()).createSchedule(any());
        }

        @Test
        @DisplayName("never throws, and the throttled variant checks at most once a minute")
        void throttledAndSafe() throws Exception {
            IScheduleStore store = mock(IScheduleStore.class);
            when(store.readScheduleByName(any())).thenThrow(new RuntimeException("down"));
            DocumentJobSweeperSchedule ensure = new DocumentJobSweeperSchedule(store);
            assertDoesNotThrow(ensure::ensure);
            ensure.ensureThrottled();
            ensure.ensureThrottled();
            verify(store, times(2)).readScheduleByName(DocumentJobSchedules.SCHEDULE_NAME);
        }
    }
}
