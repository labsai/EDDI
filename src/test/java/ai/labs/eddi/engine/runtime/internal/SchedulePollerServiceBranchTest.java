/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import org.mockito.stubbing.Answer;
import java.util.Map;
import java.util.HashMap;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("SchedulePollerService — Extended Branch Coverage Tests")
class SchedulePollerServiceBranchTest {

    private IScheduleStore scheduleStore;
    private ScheduleFireExecutor fireExecutor;
    private SchedulePollerService poller;

    /** The due rows each poll of this test reads, by id — what a claim returns. */
    private final Map<String, ScheduleConfiguration> dueRows = new HashMap<>();

    /** The poll's result, registered as the rows its claims return. */
    private List<ScheduleConfiguration> due(ScheduleConfiguration... rows) {
        for (ScheduleConfiguration row : rows) {
            dueRows.put(row.getId(), row);
        }
        return List.of(rows);
    }

    /**
     * A claim that succeeds and returns the row as it was read (the store returns
     * the claimed row as it stood before the claim, see IScheduleStore#tryClaim).
     */
    private Answer<Optional<ScheduleConfiguration>> claimedAsRead() {
        return inv -> Optional.ofNullable(dueRows.get((String) inv.getArgument(0)));
    }

    @BeforeEach
    void setUp() throws Exception {
        scheduleStore = mock(IScheduleStore.class);
        fireExecutor = mock(ScheduleFireExecutor.class);
        poller = new SchedulePollerService(scheduleStore, fireExecutor, new SimpleMeterRegistry(),
                true, Duration.ofMinutes(5), 3, 15, 4,
                Optional.of("test-instance"), "UTC", Duration.ofDays(90));
        poller.init();
        // The resolution of a fire reads its row back: the row still holds the claim.
        when(scheduleStore.readSchedule(anyString())).thenAnswer(inv -> {
            ScheduleConfiguration row = dueRows.get((String) inv.getArgument(0));
            return row == null ? null : claimedCopy(row);
        });
        // The completion is conditional on the timing it was computed from; the
        // stored timing here is the one it read, so it matches.
        when(scheduleStore.completeIfTimingUnchanged(any(), any(), any(), any(), any())).thenReturn(true);
    }

    /** The row as the store holds it while the dispatched fire holds its claim. */
    private static ScheduleConfiguration claimedCopy(ScheduleConfiguration dispatched) {
        var stored = new ScheduleConfiguration();
        stored.setId(dispatched.getId());
        stored.setName(dispatched.getName());
        stored.setTriggerType(dispatched.getTriggerType());
        stored.setCronExpression(dispatched.getCronExpression());
        stored.setHeartbeatIntervalSeconds(dispatched.getHeartbeatIntervalSeconds());
        stored.setOneTimeAt(dispatched.getOneTimeAt());
        stored.setTimeZone(dispatched.getTimeZone());
        stored.setMetadata(dispatched.getMetadata());
        stored.setFailCount(dispatched.getFailCount());
        stored.setNextFire(dispatched.getNextFire());
        stored.setFireId(dispatched.getFireId());
        stored.setFireStatus(FireStatus.CLAIMED);
        return stored;
    }

    @Nested
    @DisplayName("init — instanceId resolution")
    class InitInstanceId {

        @Test
        @DisplayName("blank configured instanceId falls back to hostname")
        void blankConfiguredId() {
            var p = new SchedulePollerService(scheduleStore, fireExecutor, new SimpleMeterRegistry(),
                    true, Duration.ofMinutes(5), 3, 15, 4,
                    Optional.of("   "), "UTC", Duration.ofDays(90));
            p.init();
            assertNotNull(p.getInstanceId());
            assertFalse(p.getInstanceId().isBlank());
        }

        @Test
        @DisplayName("empty Optional falls back to hostname")
        void emptyOptional() {
            var p = new SchedulePollerService(scheduleStore, fireExecutor, new SimpleMeterRegistry(),
                    true, Duration.ofMinutes(5), 3, 15, 4,
                    Optional.empty(), "UTC", Duration.ofDays(90));
            p.init();
            assertNotNull(p.getInstanceId());
        }
    }

    @Nested
    @DisplayName("pollAndAwait — error handling")
    class PollErrors {

        @Test
        @DisplayName("exception during findDueSchedules is caught")
        void findDueSchedulesException() throws Exception {
            when(scheduleStore.findDueSchedules(any(), any(), anyInt()))
                    .thenThrow(new RuntimeException("db error"));

            assertDoesNotThrow(() -> poller.pollAndAwait());
        }
    }

    @Nested
    @DisplayName("processSchedule — exception paths")
    class ProcessScheduleExceptions {

        @Test
        @DisplayName("exception during fire triggers onFireFailed")
        void fireException() throws Exception {
            var schedule = makeCronSchedule("sched-1", "0 9 * * *");
            schedule.setFailCount(0);
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt())).thenThrow(new RuntimeException("fire exploded"));

            poller.pollAndAwait();

            verify(scheduleStore).markFailed(eq("sched-1"), any(), any());
        }

        @Test
        @DisplayName("exception during fire + onFireFailed exception — logs both")
        void fireAndFailHandlerException() throws Exception {
            var schedule = makeCronSchedule("sched-1", "0 9 * * *");
            schedule.setFailCount(0);
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt())).thenThrow(new RuntimeException("fire error"));
            doThrow(new RuntimeException("mark failed error")).when(scheduleStore).markFailed(any(), any(), any());

            assertDoesNotThrow(() -> poller.pollAndAwait());
        }
    }

    @Nested
    @DisplayName("onFireCompleted — markCompleted exception")
    class OnFireCompletedErrors {

        @Test
        @DisplayName("exception during markCompleted is caught")
        void markCompletedException() throws Exception {
            var schedule = makeCronSchedule("sched-1", "0 9 * * *");
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("sched-1", FireStatus.COMPLETED.name()));
            when(scheduleStore.completeIfTimingUnchanged(any(), any(), any(), any(), any())).thenThrow(new RuntimeException("mark error"))
                    .thenReturn(true);

            assertDoesNotThrow(() -> poller.pollAndAwait());

            // The failed write is retried, not given up on.
            verify(scheduleStore, times(2)).completeIfTimingUnchanged(eq("sched-1"), any(), any(), any(), any());
        }
    }

    @Nested
    @DisplayName("computeNextFire")
    class ComputeNextFire {

        @Test
        @DisplayName("null triggerType defaults to CRON")
        void nullTriggerType() throws Exception {
            var schedule = makeCronSchedule("sched-1", "0 9 * * *");
            schedule.setTriggerType(null);
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("sched-1", FireStatus.COMPLETED.name()));

            poller.pollAndAwait();

            verify(scheduleStore).completeIfTimingUnchanged(eq("sched-1"), any(), argThat(next -> next != null), any(), any());
        }

        @Test
        @DisplayName("CRON with null cronExpression yields null nextFire")
        void cronNullExpression() throws Exception {
            var schedule = makeCronSchedule("sched-1", null);
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("sched-1", FireStatus.COMPLETED.name()));

            poller.pollAndAwait();

            verify(scheduleStore).completeIfTimingUnchanged(eq("sched-1"), any(), isNull(), any(), any());
        }

        @Test
        @DisplayName("CRON with blank cronExpression yields null nextFire")
        void cronBlankExpression() throws Exception {
            var schedule = makeCronSchedule("sched-1", "   ");
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("sched-1", FireStatus.COMPLETED.name()));

            poller.pollAndAwait();

            verify(scheduleStore).completeIfTimingUnchanged(eq("sched-1"), any(), isNull(), any(), any());
        }

        @Test
        @DisplayName("HEARTBEAT with null interval and no cron yields null")
        void heartbeatNullInterval() throws Exception {
            var schedule = makeHeartbeatSchedule("hb-1", null);
            schedule.setCronExpression(null);
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("hb-1", FireStatus.COMPLETED.name()));

            poller.pollAndAwait();

            verify(scheduleStore).completeIfTimingUnchanged(eq("hb-1"), any(), isNull(), any(), any());
        }

        @Test
        @DisplayName("HEARTBEAT with zero interval and cron set — uses cron")
        void heartbeatZeroIntervalWithCron() throws Exception {
            var schedule = makeHeartbeatSchedule("hb-1", 0L);
            schedule.setCronExpression("0 9 * * *");
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("hb-1", FireStatus.COMPLETED.name()));

            poller.pollAndAwait();

            // nextFire should be non-null (from cron parser)
            verify(scheduleStore).completeIfTimingUnchanged(eq("hb-1"), any(), argThat(next -> next != null), any(), any());
        }

        @Test
        @DisplayName("HEARTBEAT with negative interval and blank cron yields null")
        void heartbeatNegativeInterval() throws Exception {
            var schedule = makeHeartbeatSchedule("hb-1", -5L);
            schedule.setCronExpression("  ");
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("hb-1", FireStatus.COMPLETED.name()));

            poller.pollAndAwait();

            verify(scheduleStore).completeIfTimingUnchanged(eq("hb-1"), any(), isNull(), any(), any());
        }
    }

    @Nested
    @DisplayName("resolveTimeZone")
    class ResolveTimeZone {

        @Test
        @DisplayName("invalid time zone falls back to default")
        void invalidTimezone() throws Exception {
            var schedule = makeCronSchedule("sched-1", "0 9 * * *");
            schedule.setTimeZone("Invalid/Zone");
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("sched-1", FireStatus.COMPLETED.name()));

            assertDoesNotThrow(() -> poller.pollAndAwait());
        }

        @Test
        @DisplayName("null time zone uses default")
        void nullTimezone() throws Exception {
            var schedule = makeCronSchedule("sched-1", "0 9 * * *");
            schedule.setTimeZone(null);
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("sched-1", FireStatus.COMPLETED.name()));

            assertDoesNotThrow(() -> poller.pollAndAwait());
        }

        @Test
        @DisplayName("blank time zone uses default")
        void blankTimezone() throws Exception {
            var schedule = makeCronSchedule("sched-1", "0 9 * * *");
            schedule.setTimeZone("   ");
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("sched-1", FireStatus.COMPLETED.name()));

            assertDoesNotThrow(() -> poller.pollAndAwait());
        }
    }

    @Nested
    @DisplayName("onFireFailed — backoff and dead-letter")
    class OnFireFailed {

        @Test
        @DisplayName("exception during onFireFailed handling is caught")
        void failHandlerException() throws Exception {
            var schedule = makeCronSchedule("sched-1", "0 9 * * *");
            schedule.setFailCount(0);
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("sched-1", FireStatus.FAILED.name()));
            doThrow(new RuntimeException("mark error")).when(scheduleStore).markFailed(any(), any(), any());

            assertDoesNotThrow(() -> poller.pollAndAwait());
        }

        @Test
        @DisplayName("failCount >= maxRetries dead-letters the schedule")
        void deadLetter() throws Exception {
            var schedule = makeCronSchedule("sched-1", "0 9 * * *");
            schedule.setFailCount(2); // maxRetries=3, newFailCount=3 → dead-letter
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("sched-1", FireStatus.FAILED.name()));

            poller.pollAndAwait();

            verify(scheduleStore).markDeadLettered(eq("sched-1"), any());
            verify(scheduleStore, never()).markFailed(any(), any(), any());
        }

        @Test
        @DisplayName("failCount < maxRetries marks failed with backoff")
        void exponentialBackoff() throws Exception {
            var schedule = makeCronSchedule("sched-1", "0 9 * * *");
            schedule.setFailCount(1); // newFailCount=2 < 3
            when(scheduleStore.findDueSchedules(any(), any(), anyInt())).thenReturn(due(schedule));
            when(scheduleStore.tryClaim(any(), any(), any(), any(), any())).thenAnswer(claimedAsRead());
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenReturn(makeFireLog("sched-1", FireStatus.FAILED.name()));

            poller.pollAndAwait();

            verify(scheduleStore).markFailed(eq("sched-1"), any(), any());
            verify(scheduleStore, never()).markDeadLettered(any(), any());
        }
    }

    // --- Helpers ---

    private static ScheduleConfiguration makeCronSchedule(String id, String cron) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName("Test Schedule");
        s.setTriggerType(TriggerType.CRON);
        s.setAgentId("agent-1");
        s.setCronExpression(cron);
        s.setMessage("test");
        s.setEnvironment("production");
        s.setTimeZone("UTC");
        s.setFireStatus(FireStatus.PENDING);
        s.setNextFire(Instant.now().minusSeconds(60));
        return s;
    }

    private static ScheduleConfiguration makeHeartbeatSchedule(String id, Long intervalSec) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName("Test Heartbeat");
        s.setTriggerType(TriggerType.HEARTBEAT);
        s.setAgentId("agent-1");
        s.setHeartbeatIntervalSeconds(intervalSec);
        s.setMessage("test");
        s.setEnvironment("production");
        s.setTimeZone("UTC");
        s.setFireStatus(FireStatus.PENDING);
        s.setNextFire(Instant.now().minusSeconds(60));
        return s;
    }

    private static ScheduleFireLog makeFireLog(String scheduleId, String status) {
        return new ScheduleFireLog("log-1", scheduleId, "fire-1", Instant.now(), Instant.now(), Instant.now(),
                status, "test-instance", "conv-1", null, 1, 0.0);
    }
}
