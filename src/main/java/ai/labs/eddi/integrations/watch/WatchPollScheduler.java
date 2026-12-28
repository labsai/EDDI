/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Keeps one poll schedule per watch integration: a {@code HEARTBEAT} every
 * {@code pollSeconds}, named {@code watch-poll:<integrationId>}. The schedule
 * claim makes one node poll a watch at a time, which the state rows rely on.
 */
@ApplicationScoped
public class WatchPollScheduler {

    private static final Logger LOGGER = Logger.getLogger(WatchPollScheduler.class);

    /**
     * The user id recorded on poll schedules; a poll runs no conversation as it.
     */
    static final String SCHEDULE_USER_ID = "system:scheduler";

    private final IScheduleStore scheduleStore;
    private final IWatchStateStore stateStore;
    private final IWatchItemLedger ledger;

    @Inject
    public WatchPollScheduler(IScheduleStore scheduleStore, IWatchStateStore stateStore, IWatchItemLedger ledger) {
        this.scheduleStore = scheduleStore;
        this.stateStore = stateStore;
        this.ledger = ledger;
    }

    /**
     * Creates the schedule, or replaces it when its interval differs from
     * {@code settings}. An unchanged one is left alone: a new row could be claimed
     * while the running poll still writes, and a save would restart the interval.
     *
     * @return whether a schedule was written
     */
    public boolean sync(String integrationId, WatchSettings settings) throws IResourceStore.ResourceStoreException {
        String name = WatchPollSchedules.scheduleName(integrationId);
        Optional<ScheduleConfiguration> existing = scheduleStore.readScheduleByName(name);
        long interval = settings.effectivePollSeconds();
        // A dead-lettered schedule never fires again, so it is made anew.
        if (existing.isPresent() && Long.valueOf(interval).equals(existing.get().getHeartbeatIntervalSeconds())
                && existing.get().getFireStatus() != ScheduleConfiguration.FireStatus.DEAD_LETTERED) {
            return false;
        }
        scheduleStore.deleteSchedulesByName(name);
        scheduleStore.createSchedule(build(integrationId, settings));
        LOGGER.infof("Watch %s: polling every %d s", sanitize(integrationId), interval);
        return true;
    }

    /**
     * Removes the schedule, the source state and the item history of a watch that
     * was deleted or is no longer one. Best effort: a poll fire that finds no watch
     * removes what is left.
     */
    public void remove(String integrationId) {
        try {
            scheduleStore.deleteSchedulesByName(WatchPollSchedules.scheduleName(integrationId));
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.errorf(e, "Watch %s: its poll schedule could not be removed; it removes itself on its next fire", sanitize(integrationId));
        }
        try {
            ledger.delete(integrationId);
            stateStore.delete(integrationId);
        } catch (RuntimeException e) {
            LOGGER.warnf("Watch %s: its state could not be removed: %s", sanitize(integrationId), sanitize(e.getMessage()));
        }
    }

    /**
     * A schedule whose first fire is spread at random over the interval, so that a
     * restart or an import does not send every request at once.
     */
    static ScheduleConfiguration build(String integrationId, WatchSettings settings) {
        var schedule = new ScheduleConfiguration();
        schedule.setName(WatchPollSchedules.scheduleName(integrationId));
        schedule.setTriggerType(ScheduleConfiguration.TriggerType.HEARTBEAT);
        schedule.setHeartbeatIntervalSeconds((long) settings.effectivePollSeconds());
        schedule.setTimeZone("UTC");
        schedule.setEnabled(true);
        schedule.setUserId(SCHEDULE_USER_ID);
        // Armed: neither store computes a first fire, and an unarmed row never fires.
        schedule.setNextFire(Instant.now().plusSeconds(ThreadLocalRandom.current().nextLong(1, settings.effectivePollSeconds() + 1L)));
        schedule.setMetadata(WatchPollSchedules.metadata(integrationId));
        return schedule;
    }
}
