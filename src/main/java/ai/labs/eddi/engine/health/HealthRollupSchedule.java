/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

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
 * Makes sure the {@value HealthSchedules#SCHEDULE_NAME} system schedule exists,
 * at startup. Two nodes starting together may both create it; a duplicate only
 * runs the same idempotent rollup twice (each day is recomputed and replaced,
 * and its dirty entry cleared only by token).
 * <p>
 * Created whether or not {@code eddi.health.enabled} is set: with collection
 * off nothing is marked dirty, so the job has nothing to do, and switching
 * collection back on needs no restart of the job.
 * <p>
 * When the lookup or the creation fails at startup (the store is not reachable
 * yet), {@link #reconcile} tries again every minute until one attempt has
 * succeeded — each attempt looks for an installed schedule first — so a node
 * that started during an outage does not leave the daily rows waiting for its
 * next restart.
 */
@ApplicationScoped
public class HealthRollupSchedule {

    private static final Logger LOGGER = Logger.getLogger(HealthRollupSchedule.class);
    static final int SCAN_PAGE = 200;
    static final int SCAN_LIMIT = 10_000;

    private final IScheduleStore scheduleStore;
    private final HealthSettings settings;
    /** Whether an attempt has found or created the schedule. */
    private volatile boolean ensured;

    @Inject
    public HealthRollupSchedule(IScheduleStore scheduleStore, HealthSettings settings) {
        this.scheduleStore = scheduleStore;
        this.settings = settings;
    }

    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:HealthRollupSchedule.onStart", () -> onStartBound(event));
    }

    private void onStartBound(StartupEvent event) {
        ensure();
    }

    /** Retries {@link #ensure} until one attempt has succeeded; then a no-op. */
    @Scheduled(every = "1m", delayed = "1m", identity = "health-rollup-schedule-reconcile", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void reconcile() {
        OrgJobs.run("job:HealthRollupSchedule.reconcile", () -> reconcileBound());
    }

    private void reconcileBound() {
        if (!ensured) {
            ensure();
        }
    }

    /** Whether an attempt has found or created the schedule — for tests. */
    boolean ensured() {
        return ensured;
    }

    /** The installed rollup schedule, if any. */
    Optional<ScheduleConfiguration> installed() throws Exception {
        Optional<ScheduleConfiguration> byName = scheduleStore.readScheduleByName(HealthSchedules.SCHEDULE_NAME);
        if (byName.isPresent() && HealthSchedules.isRollup(byName.get().getMetadata())) {
            return byName;
        }
        for (int offset = 0; offset < SCAN_LIMIT; offset += SCAN_PAGE) {
            List<ScheduleConfiguration> page = scheduleStore.readAllSchedules(SCAN_PAGE, offset, true);
            Optional<ScheduleConfiguration> found = page.stream().filter(s -> HealthSchedules.isRollup(s.getMetadata())).findFirst();
            if (found.isPresent()) {
                return found;
            }
            if (page.size() < SCAN_PAGE) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /** Creates the schedule when missing; never throws. */
    public void ensure() {
        try {
            long seconds = settings.rollupInterval().toSeconds();
            Optional<ScheduleConfiguration> existing = installed();
            if (existing.isPresent()) {
                ScheduleConfiguration schedule = existing.get();
                if (schedule.getHeartbeatIntervalSeconds() == null || schedule.getHeartbeatIntervalSeconds() != seconds) {
                    // eddi.health.rollup-interval changed since the schedule was created.
                    schedule.setHeartbeatIntervalSeconds(seconds);
                    scheduleStore.updateSchedule(schedule.getId(), schedule);
                    LOGGER.infof("Updated the %s system schedule to every %ds", HealthSchedules.SCHEDULE_NAME, seconds);
                }
                if (!schedule.isEnabled() || schedule.getFireStatus() == ScheduleConfiguration.FireStatus.DEAD_LETTERED) {
                    // Dead-lettered by an earlier version's retry ladder, or switched off:
                    // nothing would roll up daily rows again until someone retried it by hand.
                    scheduleStore.setScheduleEnabled(schedule.getId(), true, Instant.now().plusSeconds(Math.min(seconds, 60)));
                    LOGGER.warnf("Re-armed the %s system schedule, which was %s", HealthSchedules.SCHEDULE_NAME,
                            schedule.isEnabled() ? "dead-lettered" : "disabled");
                }
                ensured = true;
                return;
            }
            ScheduleConfiguration schedule = new ScheduleConfiguration();
            schedule.setName(HealthSchedules.SCHEDULE_NAME);
            schedule.setTriggerType(ScheduleConfiguration.TriggerType.HEARTBEAT);
            schedule.setHeartbeatIntervalSeconds(seconds);
            schedule.setEnabled(true);
            schedule.setNextFire(Instant.now().plusSeconds(Math.min(seconds, 60)));
            schedule.setCreatedAt(Instant.now());
            schedule.setMetadata(HealthSchedules.rollupMetadata());
            scheduleStore.createSchedule(schedule);
            ensured = true;
            LOGGER.infof("Created the %s system schedule (every %ds)", HealthSchedules.SCHEDULE_NAME, seconds);
        } catch (Exception e) {
            LOGGER.warnf("Could not ensure the %s schedule — Agent Health daily rows wait until it exists; retrying every minute: %s",
                    HealthSchedules.SCHEDULE_NAME, e.getMessage());
        }
    }
}
