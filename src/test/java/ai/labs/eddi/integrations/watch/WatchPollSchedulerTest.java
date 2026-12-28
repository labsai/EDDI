/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.integrations.watch.ledger.InMemoryWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.InMemoryWatchStateStore;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.SourceState;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WatchPollSchedulerTest {

    private final IScheduleStore scheduleStore = mock(IScheduleStore.class);
    private final InMemoryWatchStateStore stateStore = new InMemoryWatchStateStore();
    private final WatchPollScheduler scheduler = new WatchPollScheduler(scheduleStore, stateStore, new InMemoryWatchItemLedger());

    private static WatchSettings settings(int pollSeconds) {
        return new WatchSettings(pollSeconds, List.of(), null, null, null, null, null, null);
    }

    @Test
    void createsAHeartbeatWithItsFirstFireSpreadOverTheInterval() throws Exception {
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.empty());
        Instant before = Instant.now();

        assertTrue(scheduler.sync("w1", settings(600)));

        var created = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createSchedule(created.capture());
        ScheduleConfiguration schedule = created.getValue();
        assertEquals("watch-poll:w1", schedule.getName());
        assertEquals(600L, schedule.getHeartbeatIntervalSeconds());
        assertTrue(WatchPollSchedules.isWatchPollSchedule(schedule.getMetadata()));
        assertTrue(schedule.getNextFire().isAfter(before));
        assertFalse(schedule.getNextFire().isAfter(Instant.now().plusSeconds(600)));
    }

    @Test
    void leavesAnUnchangedScheduleAlone() throws Exception {
        var existing = WatchPollScheduler.build("w1", settings(600));
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.of(existing));

        assertFalse(scheduler.sync("w1", settings(600)));

        verify(scheduleStore, never()).deleteSchedulesByName(anyString());
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void removeDropsScheduleAndState() throws Exception {
        stateStore.saveSource(SourceState.initial("w1", "a", "https://example.org/a"));

        scheduler.remove("w1");

        verify(scheduleStore).deleteSchedulesByName("watch-poll:w1");
        assertTrue(stateStore.listSources("w1").isEmpty());
    }

    @Test
    void recreatesADeadLetteredSchedule() throws Exception {
        var dead = WatchPollScheduler.build("w1", settings(600));
        dead.setFireStatus(ScheduleConfiguration.FireStatus.DEAD_LETTERED);
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.of(dead));

        assertTrue(scheduler.sync("w1", settings(600)));

        verify(scheduleStore).createSchedule(any());
    }
}
