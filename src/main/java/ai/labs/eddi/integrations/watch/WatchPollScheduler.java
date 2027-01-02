/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.runtime.internal.CronParser;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Keeps one poll schedule per watch integration, named
 * {@code watch-poll:<integrationId>}: a {@code CRON} schedule when the watch
 * has a {@code cron}, else a {@code HEARTBEAT} every {@code pollSeconds}. The
 * schedule claim makes one node poll a watch at a time, which the state rows
 * rely on.
 */
@ApplicationScoped
public class WatchPollScheduler {

    private static final Logger LOGGER = Logger.getLogger(WatchPollScheduler.class);

    /**
     * The user id recorded on poll schedules; a poll runs no conversation as it.
     */
    static final String SCHEDULE_USER_ID = "system:scheduler";

    /** The zone of a cron without its own {@code timeZone}. */
    @Inject
    @ConfigProperty(name = "eddi.schedule.default-timezone", defaultValue = "UTC")
    String defaultTimeZone = "UTC";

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
     * Creates the schedule, or changes it when its type, interval, cron or time
     * zone differ from {@code settings}. An unchanged one is left alone: a save
     * would restart the interval.
     * <p>
     * A schedule that still fires is changed in place. Deleting and creating it
     * would drop the claim of a running poll, and another node could poll the watch
     * beside it. The store keeps the claim, and the running poll takes its next
     * time from the new timing.
     *
     * @return whether a schedule was written
     */
    public boolean sync(String integrationId, WatchSettings settings) throws IResourceStore.ResourceStoreException {
        String name = WatchPollSchedules.scheduleName(integrationId);
        Optional<ScheduleConfiguration> existing = scheduleStore.readScheduleByName(name);
        // Built before anything is deleted: an unusable cron leaves the old schedule.
        ScheduleConfiguration wanted = build(integrationId, settings, defaultTimeZone);
        // A dead-lettered schedule never fires again, so it is made anew.
        boolean dead = existing.isPresent() && existing.get().getFireStatus() == ScheduleConfiguration.FireStatus.DEAD_LETTERED;
        if (existing.isPresent() && !dead && sameTiming(existing.get(), wanted)) {
            return false;
        }
        boolean live = existing.isPresent() && !dead && existing.get().isEnabled();
        if (!live || !update(existing.get().getId(), wanted)) {
            // Only a row that was seen not to fire is deleted. With none found, or one
            // gone meanwhile, another node may have created and claimed a new one.
            if (existing.isPresent() && !live) {
                scheduleStore.deleteSchedulesByName(name);
            }
            // Built again: an update that found no row can have stamped its argument.
            ScheduleConfiguration created = build(integrationId, settings, defaultTimeZone);
            // One id per watch, so that nodes syncing at once cannot make two schedules.
            created.setId(name);
            if (!scheduleStore.createScheduleIfAbsent(created)) {
                return false;
            }
        }
        if (settings.usesCron()) {
            LOGGER.infof("Watch %s: polling on cron '%s' (%s)", sanitize(integrationId), sanitize(wanted.getCronExpression()),
                    sanitize(wanted.getTimeZone()));
        } else {
            LOGGER.infof("Watch %s: polling every %d s", sanitize(integrationId), wanted.getHeartbeatIntervalSeconds());
        }
        return true;
    }

    /** @return false when the row is gone meanwhile */
    private boolean update(String scheduleId, ScheduleConfiguration wanted) throws IResourceStore.ResourceStoreException {
        wanted.setId(scheduleId);
        try {
            scheduleStore.updateSchedule(scheduleId, wanted);
            return true;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return false;
        }
    }

    private static boolean sameTiming(ScheduleConfiguration stored, ScheduleConfiguration wanted) {
        if (stored.getTriggerType() != wanted.getTriggerType()) {
            return false;
        }
        return wanted.getTriggerType() == ScheduleConfiguration.TriggerType.CRON
                ? Objects.equals(stored.getCronExpression(), wanted.getCronExpression())
                        && Objects.equals(stored.getTimeZone(), wanted.getTimeZone())
                : Objects.equals(stored.getHeartbeatIntervalSeconds(), wanted.getHeartbeatIntervalSeconds());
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
     * The poll schedule of a watch. With a cron its first fire is the cron's next
     * time; on an interval it is spread at random over the interval, so that a
     * restart or an import does not send every request at once.
     *
     * @throws IllegalArgumentException
     *             when the cron cannot make a schedule (an integration written
     *             around the REST store)
     */
    static ScheduleConfiguration build(String integrationId, WatchSettings settings, String defaultZone) {
        var schedule = new ScheduleConfiguration();
        schedule.setName(WatchPollSchedules.scheduleName(integrationId));
        schedule.setEnabled(true);
        schedule.setUserId(SCHEDULE_USER_ID);
        schedule.setMetadata(WatchPollSchedules.metadata(integrationId));
        // Armed: neither store computes a first fire, and an unarmed row never fires.
        if (settings.usesCron()) {
            List<String> errors = settings.cronErrors(defaultZone);
            if (!errors.isEmpty()) {
                throw new IllegalArgumentException(String.join(" ", errors));
            }
            ZoneId zone = settings.zone(defaultZone);
            String cron = settings.cron().strip();
            schedule.setTriggerType(ScheduleConfiguration.TriggerType.CRON);
            schedule.setCronExpression(cron);
            schedule.setTimeZone(zone.getId());
            schedule.setNextFire(CronParser.computeNextFire(cron, Instant.now(), zone));
        } else {
            schedule.setTriggerType(ScheduleConfiguration.TriggerType.HEARTBEAT);
            schedule.setHeartbeatIntervalSeconds((long) settings.effectivePollSeconds());
            schedule.setTimeZone("UTC");
            schedule.setNextFire(Instant.now().plusSeconds(ThreadLocalRandom.current().nextLong(1, settings.effectivePollSeconds() + 1L)));
        }
        return schedule;
    }
}
