/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the poller does around the life of its instance: nothing is claimed
 * before the startup deployment has finished or after the shutdown signal, and
 * a fire the shutdown cut off uses up no retry.
 */
@DisplayName("SchedulePollerService — shutdown")
class SchedulePollerStartupShutdownTest {

    private IScheduleStore store;
    private ScheduleFireExecutor executor;
    private GracefulShutdownService shutdown;
    private SchedulePollerService poller;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IScheduleStore.class);
        executor = mock(ScheduleFireExecutor.class);
        shutdown = mock(GracefulShutdownService.class);
        poller = newPoller();
    }

    private SchedulePollerService newPoller() {
        var created = new SchedulePollerService(store, executor, new SimpleMeterRegistry(), true, Duration.ofMinutes(5), 5, 15, 4,
                Optional.of("node"), "UTC", Duration.ofDays(90));
        created.gracefulShutdownService = shutdown;
        created.init();
        return created;
    }

    @AfterEach
    void tearDown() {
        poller.shutdownFires();
    }

    private ScheduleConfiguration due() throws Exception {
        var schedule = new ScheduleConfiguration();
        schedule.setId("s1");
        schedule.setName("heartbeat");
        schedule.setTriggerType(TriggerType.HEARTBEAT);
        schedule.setHeartbeatIntervalSeconds(60L);
        schedule.setNextFire(Instant.now().minusSeconds(1));
        when(store.findDueSchedules(any(), any(), anyInt())).thenReturn(List.of(schedule));
        when(store.tryClaim(anyString(), anyString(), any(), any(), any())).thenReturn(Optional.of(schedule));
        return schedule;
    }

    @Test
    @DisplayName("nothing is claimed once the shutdown signal has arrived")
    void claimsNothingAfterTheShutdownSignal() throws Exception {
        due();
        when(shutdown.isReadinessDown()).thenReturn(true);

        poller.pollAndAwait();

        verify(store, never()).tryClaim(anyString(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("a fire that fails while the node refuses turns is released, not counted")
    void shutdownFailureUsesNoRetry() throws Exception {
        var schedule = due();
        when(executor.fire(any(), anyString(), anyInt())).thenAnswer(inv -> {
            when(shutdown.isShuttingDown()).thenReturn(true);
            return null;
        });

        poller.pollAndAwait();

        verify(store).releaseClaim(eq(schedule.getId()), anyString(), any());
        verify(store, never()).markFailed(anyString(), anyString(), any());
        verify(store, never()).markDeadLettered(anyString(), anyString());
    }

    @Test
    @DisplayName("a failure on a running node is still counted")
    void ordinaryFailureIsCounted() throws Exception {
        var schedule = due();

        poller.pollAndAwait();

        verify(store).markFailed(eq(schedule.getId()), anyString(), any());
        verify(store, never()).releaseClaim(anyString(), anyString(), any());
    }
}
