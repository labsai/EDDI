/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Makes sure the {@value DocumentLibrarySchedules#SCHEDULE_NAME} system
 * schedule exists, at every startup. REST refuses to change or delete a system
 * schedule, so a startup check, repeated every 15 minutes, is enough to bring
 * back one lost otherwise. Two nodes starting together may both create one; a
 * duplicate only runs the same idempotent pass twice.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentLibraryReaperSchedule {

    private static final Logger LOGGER = Logger.getLogger(DocumentLibraryReaperSchedule.class);
    static final int SCAN_PAGE = 200;
    static final int SCAN_LIMIT = 10_000;

    private final IScheduleStore scheduleStore;

    @Inject
    public DocumentLibraryReaperSchedule(IScheduleStore scheduleStore) {
        this.scheduleStore = scheduleStore;
    }

    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:DocumentLibraryReaperSchedule.onStart", this::ensure);
    }

    /**
     * Tries again when the startup attempt failed (a transient store error): the
     * reaper must not stay absent until the next restart. A no-op once the schedule
     * exists.
     */
    @Scheduled(every = "15m", delayed = "15m", identity = "document-library-reaper-install", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void recheck() {
        OrgJobs.run("job:DocumentLibraryReaperSchedule.recheck", this::ensure);
    }

    /**
     * Whether the real schedule exists, judged by its marker: a same-named schedule
     * without it is not the reaper.
     */
    boolean installed() throws Exception {
        Optional<ScheduleConfiguration> byName = scheduleStore.readScheduleByName(DocumentLibrarySchedules.SCHEDULE_NAME);
        if (byName.isPresent() && DocumentLibrarySchedules.isReaper(byName.get().getMetadata())) {
            return true;
        }
        for (int offset = 0; offset < SCAN_LIMIT; offset += SCAN_PAGE) {
            List<ScheduleConfiguration> page = scheduleStore.readAllSchedules(SCAN_PAGE, offset, true);
            if (page.stream().anyMatch(s -> DocumentLibrarySchedules.isReaper(s.getMetadata()))) {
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
            long seconds = DocumentLibrarySchedules.REAP_INTERVAL_SECONDS;
            ScheduleConfiguration schedule = new ScheduleConfiguration();
            schedule.setName(DocumentLibrarySchedules.SCHEDULE_NAME);
            schedule.setTriggerType(ScheduleConfiguration.TriggerType.HEARTBEAT);
            schedule.setHeartbeatIntervalSeconds(seconds);
            schedule.setEnabled(true);
            schedule.setNextFire(Instant.now().plusSeconds(seconds));
            schedule.setCreatedAt(Instant.now());
            schedule.setMetadata(DocumentLibrarySchedules.reaperMetadata());
            scheduleStore.createSchedule(schedule);
            LOGGER.infof("Created the %s system schedule (every %ds)", DocumentLibrarySchedules.SCHEDULE_NAME, seconds);
        } catch (Exception e) {
            LOGGER.warnf("Could not ensure the %s schedule — expired and removed library documents are kept until it exists: %s",
                    DocumentLibrarySchedules.SCHEDULE_NAME, e.getMessage());
        }
    }
}
