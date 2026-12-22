/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Makes sure the {@value AuditCheckpointSchedules#SCHEDULE_NAME} system
 * schedule exists and has the configured interval, at startup, when
 * {@code eddi.audit.checkpoints.enabled} is set.
 * <p>
 * Switched off, nothing is created, and a schedule left from when it was on
 * keeps firing into a service that does nothing. Two nodes starting together
 * may both create it; the duplicate fires the same job, and of two runs that
 * meet, one writes the checkpoint and the other finds nothing left to cover or
 * loses the commit.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class AuditCheckpointSchedule {

    private static final Logger LOGGER = Logger.getLogger(AuditCheckpointSchedule.class);
    static final int SCAN_PAGE = 200;
    static final int SCAN_LIMIT = 10_000;

    private final IScheduleStore scheduleStore;
    private final AuditCheckpointSettings settings;

    @Inject
    public AuditCheckpointSchedule(IScheduleStore scheduleStore, AuditCheckpointSettings settings) {
        this.scheduleStore = scheduleStore;
        this.settings = settings;
    }

    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:AuditCheckpointSchedule.onStart", () -> onStartBound(event));
    }

    private void onStartBound(StartupEvent event) {
        ensure();
    }

    /**
     * The stored schedule, judged by its marker and not by its name alone: before
     * the name was reserved, a user could have created a schedule called the same.
     */
    Optional<ScheduleConfiguration> installed() throws Exception {
        Optional<ScheduleConfiguration> byName = scheduleStore.readScheduleByName(AuditCheckpointSchedules.SCHEDULE_NAME);
        if (byName.isPresent() && AuditCheckpointSchedules.isServerOwned(byName.get())) {
            return byName;
        }
        for (int offset = 0; offset < SCAN_LIMIT; offset += SCAN_PAGE) {
            List<ScheduleConfiguration> page = scheduleStore.readAllSchedules(SCAN_PAGE, offset, true);
            Optional<ScheduleConfiguration> marked = page.stream().filter(AuditCheckpointSchedules::isServerOwned).findFirst();
            if (marked.isPresent() || page.size() < SCAN_PAGE) {
                return marked;
            }
        }
        return Optional.empty();
    }

    /** Creates the schedule, or brings its interval up to date; never throws. */
    public void ensure() {
        if (!settings.enabled()) {
            return;
        }
        try {
            long seconds = settings.interval().toSeconds();
            Optional<ScheduleConfiguration> existing = installed();
            if (existing.isPresent()) {
                ScheduleConfiguration schedule = existing.get();
                if (schedule.getFireStatus() == ScheduleConfiguration.FireStatus.DEAD_LETTERED) {
                    // An older node that shared the store claimed the agentless heartbeat and
                    // failed it down the conversation path until it was dead-lettered. Nothing
                    // else would ever fire it again: the server owns this row, so it requeues it.
                    scheduleStore.requeueDeadLetter(schedule.getId());
                    LOGGER.warnf("The %s system schedule had been dead-lettered; requeued it", AuditCheckpointSchedules.SCHEDULE_NAME);
                    schedule = scheduleStore.readSchedule(schedule.getId());
                }
                if (!Long.valueOf(seconds).equals(schedule.getHeartbeatIntervalSeconds())) {
                    schedule.setHeartbeatIntervalSeconds(seconds);
                    scheduleStore.updateSchedule(schedule.getId(), schedule);
                    LOGGER.infof("The %s system schedule now runs every %ds", AuditCheckpointSchedules.SCHEDULE_NAME, seconds);
                }
                return;
            }
            if (scheduleStore.readScheduleByName(AuditCheckpointSchedules.SCHEDULE_NAME).isPresent()) {
                LOGGER.warnf("A schedule named %s exists that the server did not create (it has an agent, another trigger or no marker); "
                        + "no audit checkpoints are written until it is renamed or deleted", AuditCheckpointSchedules.SCHEDULE_NAME);
                return;
            }
            ScheduleConfiguration schedule = new ScheduleConfiguration();
            schedule.setName(AuditCheckpointSchedules.SCHEDULE_NAME);
            schedule.setTriggerType(ScheduleConfiguration.TriggerType.HEARTBEAT);
            schedule.setHeartbeatIntervalSeconds(seconds);
            schedule.setEnabled(true);
            schedule.setNextFire(Instant.now().plusSeconds(Math.min(seconds, 300)));
            schedule.setCreatedAt(Instant.now());
            schedule.setMetadata(AuditCheckpointSchedules.checkpointMetadata());
            scheduleStore.createSchedule(schedule);
            LOGGER.infof("Created the %s system schedule (every %ds)", AuditCheckpointSchedules.SCHEDULE_NAME, seconds);
        } catch (Exception e) {
            LOGGER.warnf("Could not ensure the %s schedule — no audit checkpoints are written until it exists: %s",
                    AuditCheckpointSchedules.SCHEDULE_NAME, e.getMessage());
        }
    }
}
