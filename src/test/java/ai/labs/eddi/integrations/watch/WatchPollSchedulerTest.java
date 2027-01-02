/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.engine.runtime.internal.CronParser;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.integrations.watch.ledger.InMemoryWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.InMemoryWatchStateStore;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.SourceState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @BeforeEach
    void theStoreTakesNewRows() throws Exception {
        when(scheduleStore.createScheduleIfAbsent(any())).thenReturn(true);
    }

    private static WatchSettings settings(int pollSeconds) {
        return new WatchSettings(pollSeconds, List.of(), null, null, null, null, null, null);
    }

    @Test
    void createsAHeartbeatWithItsFirstFireSpreadOverTheInterval() throws Exception {
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.empty());
        Instant before = Instant.now();

        assertTrue(scheduler.sync("w1", settings(600)));

        var created = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createScheduleIfAbsent(created.capture());
        ScheduleConfiguration schedule = created.getValue();
        assertEquals("watch-poll:w1", schedule.getName());
        assertEquals(600L, schedule.getHeartbeatIntervalSeconds());
        assertTrue(WatchPollSchedules.isWatchPollSchedule(schedule.getMetadata()));
        assertTrue(schedule.getNextFire().isAfter(before));
        assertFalse(schedule.getNextFire().isAfter(Instant.now().plusSeconds(600)));
    }

    private static WatchSettings cron(String cron, String timeZone) {
        return new WatchSettings(null, List.of(), null, null, null, null, null, null, cron, timeZone);
    }

    @Test
    void createsACronScheduleArmedForItsNextTime() throws Exception {
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.empty());
        Instant before = Instant.now();

        assertTrue(scheduler.sync("w1", cron("0 7 * * *", "Europe/Vienna")));

        var created = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createScheduleIfAbsent(created.capture());
        ScheduleConfiguration schedule = created.getValue();
        assertEquals(ScheduleConfiguration.TriggerType.CRON, schedule.getTriggerType());
        assertEquals("0 7 * * *", schedule.getCronExpression());
        assertEquals("Europe/Vienna", schedule.getTimeZone());
        // Either side of the call, in case seven o'clock passed during it.
        ZoneId vienna = ZoneId.of("Europe/Vienna");
        Instant after = CronParser.computeNextFire("0 7 * * *", Instant.now(), vienna);
        assertTrue(List.of(CronParser.computeNextFire("0 7 * * *", before, vienna), after).contains(schedule.getNextFire()));
    }

    @Test
    void usesTheDeploymentTimeZoneWithoutOne() throws Exception {
        scheduler.defaultTimeZone = "Asia/Tokyo";
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.empty());

        scheduler.sync("w1", cron("0 7 * * *", null));

        var created = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createScheduleIfAbsent(created.capture());
        assertEquals("Asia/Tokyo", created.getValue().getTimeZone());
    }

    @Test
    void replacesTheScheduleWhenCronZoneOrTypeChangeAndOnlyThen() throws Exception {
        var existing = WatchPollScheduler.build("w1", cron("0 7 * * *", "UTC"), "UTC");
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.of(existing));

        assertFalse(scheduler.sync("w1", cron("0 7 * * *", "UTC")));
        assertTrue(scheduler.sync("w1", cron("0 8 * * *", "UTC")));
        assertTrue(scheduler.sync("w1", cron("0 7 * * *", "Europe/Vienna")));
        assertTrue(scheduler.sync("w1", settings(600)));

        when(scheduleStore.readScheduleByName("watch-poll:w1"))
                .thenReturn(Optional.of(WatchPollScheduler.build("w1", settings(900), "UTC")));
        assertTrue(scheduler.sync("w1", cron("0 7 * * *", "UTC")));
        verify(scheduleStore, never()).deleteSchedulesByName(anyString());
    }

    @Test
    void anUnusableCronLeavesTheOldScheduleInPlace() throws Exception {
        when(scheduleStore.readScheduleByName("watch-poll:w1"))
                .thenReturn(Optional.of(WatchPollScheduler.build("w1", settings(900), "UTC")));

        assertThrows(IllegalArgumentException.class, () -> scheduler.sync("w1", cron("* * * * *", "UTC")));

        verify(scheduleStore, never()).deleteSchedulesByName(anyString());
    }

    @Test
    void aChangeNeverDropsTheRowARunningPollHolds() throws Exception {
        var running = WatchPollScheduler.build("w1", settings(900), "UTC");
        running.setId("watch-poll:w1");
        running.setFireStatus(ScheduleConfiguration.FireStatus.CLAIMED);
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.of(running));

        assertTrue(scheduler.sync("w1", settings(600)));

        var changed = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("watch-poll:w1"), changed.capture());
        assertEquals(600L, changed.getValue().getHeartbeatIntervalSeconds());
        verify(scheduleStore, never()).deleteSchedulesByName(anyString());
        verify(scheduleStore, never()).createScheduleIfAbsent(any());
    }

    @Test
    void aRowDeletedMeanwhileIsCreated() throws Exception {
        var existing = WatchPollScheduler.build("w1", settings(900), "UTC");
        existing.setId("watch-poll:w1");
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.of(existing));
        // As the MongoDB store does: it marks its argument before it finds no row.
        doAnswer(a -> {
            a.getArgument(1, ScheduleConfiguration.class).setMetadata(Map.of("turnOrigin", "email"));
            throw new IResourceStore.ResourceNotFoundException("gone");
        }).when(scheduleStore).updateSchedule(anyString(), any());

        assertTrue(scheduler.sync("w1", settings(600)));

        var created = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createScheduleIfAbsent(created.capture());
        assertEquals(WatchPollSchedules.metadata("w1"), created.getValue().getMetadata());
        verify(scheduleStore, never()).deleteSchedulesByName(anyString());
    }

    @Test
    void aScheduleAnotherNodeCreatedMeanwhileIsNotDeleted() throws Exception {
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.empty());
        when(scheduleStore.createScheduleIfAbsent(any())).thenReturn(false);

        assertFalse(scheduler.sync("w1", settings(600)));

        verify(scheduleStore, never()).deleteSchedulesByName(anyString());
    }

    @Test
    void leavesAnUnchangedScheduleAlone() throws Exception {
        var existing = WatchPollScheduler.build("w1", settings(600), "UTC");
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.of(existing));

        assertFalse(scheduler.sync("w1", settings(600)));

        verify(scheduleStore, never()).deleteSchedulesByName(anyString());
        verify(scheduleStore, never()).createScheduleIfAbsent(any());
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
        var dead = WatchPollScheduler.build("w1", settings(600), "UTC");
        dead.setFireStatus(ScheduleConfiguration.FireStatus.DEAD_LETTERED);
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.of(dead));

        assertTrue(scheduler.sync("w1", settings(600)));

        verify(scheduleStore).createScheduleIfAbsent(any());
    }

    @Test
    void everyNodeWritesTheSameRowSoTwoSyncsCannotMakeTwoSchedules() throws Exception {
        when(scheduleStore.readScheduleByName("watch-poll:w1")).thenReturn(Optional.empty());

        scheduler.sync("w1", settings(600));
        scheduler.sync("w1", settings(600));

        var created = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore, times(2)).createScheduleIfAbsent(created.capture());
        assertEquals("watch-poll:w1", created.getAllValues().get(0).getId());
        assertEquals("watch-poll:w1", created.getAllValues().get(1).getId());
    }
}
