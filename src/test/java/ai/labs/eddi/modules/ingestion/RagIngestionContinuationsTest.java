/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("RagIngestionContinuations")
class RagIngestionContinuationsTest {

    private static final String NAME = RagIngestionSchedules.continuationName("kb", "src");

    private IScheduleStore scheduleStore;
    private RagIngestionContinuations continuations;
    private ScheduleConfiguration old;

    @BeforeEach
    void setUp() throws Exception {
        scheduleStore = mock(IScheduleStore.class);
        continuations = new RagIngestionContinuations(scheduleStore);
        old = new ScheduleConfiguration();
        old.setId("old-1");
        when(scheduleStore.readSchedulesByName(NAME, 20)).thenReturn(List.of(old));
    }

    @Test
    @DisplayName("a failed replacement leaves the old wake-up in place")
    void failedReplacementKeepsTheOldOne() throws Exception {
        when(scheduleStore.createSchedule(any())).thenThrow(new IResourceStore.ResourceStoreException("down"));

        continuations.arm("kb", "src", Instant.now().plusSeconds(60));

        verify(scheduleStore, never()).deleteSchedule(anyString());
        verify(scheduleStore, never()).deleteSchedulesByName(anyString());
    }

    @Test
    @DisplayName("the old wake-up is retired once the new one is written")
    void oldOneIsRetiredAfterTheNewOneExists() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("new-1");

        continuations.arm("kb", "src", Instant.now().plusSeconds(60));

        verify(scheduleStore).deleteSchedule("old-1");
        verify(scheduleStore, never()).deleteSchedule("new-1");
    }

    @Test
    @DisplayName("an unreadable previous state still arms the new wake-up")
    void unreadablePreviousStateStillArms() throws Exception {
        when(scheduleStore.readSchedulesByName(anyString(), anyInt()))
                .thenThrow(new IResourceStore.ResourceStoreException("down"));
        when(scheduleStore.createSchedule(any())).thenReturn("new-1");

        continuations.arm("kb", "src", Instant.now().plusSeconds(60));

        verify(scheduleStore).createSchedule(any());
        verify(scheduleStore, never()).deleteSchedule(anyString());
    }
}
