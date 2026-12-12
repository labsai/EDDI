/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.schedule.model;

import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;

/**
 * The fields of a schedule that its next due time is computed from: the trigger
 * type, the cron expression, the heartbeat interval, the time zone and the
 * one-shot instant.
 * <p>
 * A write that resolves a run and sets the next due time from the stored
 * configuration is made conditional on these fields still holding the values
 * the deadline was computed from
 * ({@code IScheduleStore#completeIfTimingUnchanged} and its siblings). A
 * {@code PUT} that changes them while the run is unresolved keeps the run's due
 * time and stores the new timing; if it lands between the resolver's read and
 * its write, the write matches nothing, and the resolver reads the row again
 * and computes from the edit instead of re-arming the schedule from the timing
 * it replaced.
 *
 * @param triggerType
 *            the trigger type, as stored (a row read back without one carries
 *            the model's default)
 * @param cronExpression
 *            the cron expression, or {@code null}
 * @param heartbeatIntervalSeconds
 *            the heartbeat interval, or {@code null}
 * @param timeZone
 *            the time zone, or {@code null}
 * @param oneTimeAt
 *            the one-shot instant as stored, or {@code null}
 */
public record ScheduleTiming(TriggerType triggerType, String cronExpression, Long heartbeatIntervalSeconds, String timeZone,
        String oneTimeAt) {

    /** The timing {@code schedule} holds. */
    public static ScheduleTiming of(ScheduleConfiguration schedule) {
        return new ScheduleTiming(schedule.getTriggerType(), schedule.getCronExpression(), schedule.getHeartbeatIntervalSeconds(),
                schedule.getTimeZone(), schedule.getOneTimeAt());
    }
}
