/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointSchedules;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.Outcome;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.RunResult;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The {@code audit-checkpoints} system schedule's fire: routed to the
 * checkpoint service, never to a conversation, and never reported to the poller
 * as failed.
 */
class ScheduleFireExecutorAuditCheckpointTest {

    private IScheduleStore scheduleStore;
    private IConversationService conversationService;
    private AuditCheckpointService checkpoints;
    private ScheduleFireExecutor executor;
    private ScheduleConfiguration schedule;

    @BeforeEach
    void setUp() {
        scheduleStore = mock(IScheduleStore.class);
        conversationService = mock(IConversationService.class);
        checkpoints = mock(AuditCheckpointService.class);
        executor = new ScheduleFireExecutor();
        executor.scheduleStore = scheduleStore;
        executor.conversationService = conversationService;
        executor.auditCheckpointService = checkpoints;
        schedule = new ScheduleConfiguration();
        schedule.setId("checkpoints");
        schedule.setName(AuditCheckpointSchedules.SCHEDULE_NAME);
        schedule.setTriggerType(ScheduleConfiguration.TriggerType.HEARTBEAT);
        schedule.setMetadata(AuditCheckpointSchedules.checkpointMetadata());
    }

    /**
     * Before the marker was reserved, any schedule editor could save a schedule
     * with any metadata. Such a row is not the server's heartbeat: it must not run
     * as a deployment-wide checkpoint job before the creator's access check.
     */
    @Test
    void aStoredRowThatOnlyCarriesTheMarker_isNotRunAsTheCheckpointJob() throws Exception {
        schedule.setName("my-job");
        schedule.setAgentId("agent-1");
        schedule.setTriggerType(ScheduleConfiguration.TriggerType.CRON);

        try {
            executor.fire(schedule, "node-1", 1);
        } catch (RuntimeException ordinaryPathNeedsMoreWiringThanThisTestGives) {
            // the point is only that it left the checkpoint fast-path
        }

        verifyNoInteractions(checkpoints);
    }

    @Test
    void aRunThatWroteACheckpoint_isLoggedAsACompletedFire() throws Exception {
        when(checkpoints.run(null)).thenReturn(new RunResult(Outcome.CREATED, 2, 40, 7));

        ScheduleFireLog log = executor.fire(schedule, "node-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), log.status());
        ArgumentCaptor<ScheduleFireLog> written = ArgumentCaptor.forClass(ScheduleFireLog.class);
        verify(scheduleStore).logFire(written.capture());
        assertEquals(FireStatus.COMPLETED.name(), written.getValue().status());
        assertEquals("node-1", written.getValue().instanceId());
        verifyNoInteractions(conversationService);
    }

    @Test
    void aRunWithNothingToDo_leavesNoFireLog() throws Exception {
        for (Outcome outcome : new Outcome[]{Outcome.IDLE, Outcome.LOST_RACE, Outcome.BUSY, Outcome.DISABLED}) {
            when(checkpoints.run(null)).thenReturn(new RunResult(outcome, 0, 0, 3));

            assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "node-1", 1).status(), outcome.name());
        }
        verify(scheduleStore, never()).logFire(any());
    }

    /**
     * A failed fire reported to the poller as FAILED counts towards
     * {@code eddi.schedule.max-retries}, after which the schedule is dead-lettered
     * and checkpoints stop until someone notices. The failure is in the fire log;
     * the poller sees a completed heartbeat and fires again at the next interval.
     */
    @Test
    void aFailedRun_isLoggedAsFailed_butDoesNotPutTheScheduleOnTheRetryPath() throws Exception {
        when(checkpoints.run(null)).thenThrow(new IllegalStateException("the secrets vault is not available"));

        ScheduleFireLog returned = executor.fire(schedule, "node-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), returned.status(), "the poller must not count this towards dead-lettering");
        ArgumentCaptor<ScheduleFireLog> written = ArgumentCaptor.forClass(ScheduleFireLog.class);
        verify(scheduleStore).logFire(written.capture());
        assertEquals(FireStatus.FAILED.name(), written.getValue().status());
        assertTrue(written.getValue().errorMessage().contains("vault"), written.getValue().errorMessage());
    }
}
