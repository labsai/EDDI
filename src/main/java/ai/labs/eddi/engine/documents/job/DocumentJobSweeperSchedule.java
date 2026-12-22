/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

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
import java.util.concurrent.atomic.AtomicLong;

/**
 * Makes sure the {@value DocumentJobSchedules#SCHEDULE_NAME} system schedule
 * exists: at startup, and again when a job is requested (at most once a
 * minute), so a schedule an administrator deleted comes back as soon as
 * documents are processed. Two nodes starting together may both create one; a
 * duplicate only runs the same compare-and-set sweep twice.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentJobSweeperSchedule {

    private static final Logger LOGGER = Logger.getLogger(DocumentJobSweeperSchedule.class);
    static final int SCAN_PAGE = 200;
    static final int SCAN_LIMIT = 10_000;
    static final long RECHECK_MILLIS = 60_000L;

    private final IScheduleStore scheduleStore;
    private final AtomicLong nextCheckAtMillis = new AtomicLong();

    @Inject
    public DocumentJobSweeperSchedule(IScheduleStore scheduleStore) {
        this.scheduleStore = scheduleStore;
    }

    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:DocumentJobSweeperSchedule.onStart", () -> onStartBound(event));
    }

    private void onStartBound(StartupEvent event) {
        ensure();
    }

    /**
     * Whether the real schedule exists, judged by its marker: a same-named schedule
     * without it is not the sweeper.
     */
    boolean installed() throws Exception {
        Optional<ScheduleConfiguration> byName = scheduleStore.readScheduleByName(DocumentJobSchedules.SCHEDULE_NAME);
        if (byName.isPresent() && DocumentJobSchedules.isSweeper(byName.get().getMetadata())) {
            return true;
        }
        for (int offset = 0; offset < SCAN_LIMIT; offset += SCAN_PAGE) {
            List<ScheduleConfiguration> page = scheduleStore.readAllSchedules(SCAN_PAGE, offset, true);
            if (page.stream().anyMatch(s -> DocumentJobSchedules.isSweeper(s.getMetadata()))) {
                return true;
            }
            if (page.size() < SCAN_PAGE) {
                return false;
            }
        }
        return false;
    }

    /** Creates the schedule when missing; never throws. */
    public void ensure() {
        try {
            if (installed()) {
                return;
            }
            long seconds = DocumentJobSchedules.SWEEP_INTERVAL_SECONDS;
            ScheduleConfiguration schedule = new ScheduleConfiguration();
            schedule.setName(DocumentJobSchedules.SCHEDULE_NAME);
            schedule.setTriggerType(ScheduleConfiguration.TriggerType.HEARTBEAT);
            schedule.setHeartbeatIntervalSeconds(seconds);
            schedule.setEnabled(true);
            schedule.setNextFire(Instant.now().plusSeconds(seconds));
            schedule.setCreatedAt(Instant.now());
            schedule.setMetadata(DocumentJobSchedules.sweeperMetadata());
            scheduleStore.createSchedule(schedule);
            LOGGER.infof("Created the %s system schedule (every %ds)", DocumentJobSchedules.SCHEDULE_NAME, seconds);
        } catch (Exception e) {
            LOGGER.warnf("Could not ensure the %s schedule — queued document jobs wait until it exists: %s", DocumentJobSchedules.SCHEDULE_NAME,
                    e.getMessage());
        }
    }

    /** {@link #ensure()}, at most once per {@link #RECHECK_MILLIS} per node. */
    public void ensureThrottled() {
        long now = System.currentTimeMillis();
        long due = nextCheckAtMillis.get();
        if (now >= due && nextCheckAtMillis.compareAndSet(due, now + RECHECK_MILLIS)) {
            ensure();
        }
    }
}
