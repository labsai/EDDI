/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;

import java.util.Map;

/**
 * The reserved schedule that writes audit checkpoints: {@value #SCHEDULE_NAME},
 * a heartbeat recognised by its metadata, which {@code ScheduleFireExecutor}
 * routes to {@link AuditCheckpointService} instead of a conversation. The
 * schedule store's claim and lease run it on one node at a time; the checkpoint
 * store's unique number is what guarantees one writer.
 * <p>
 * <strong>A failed run is never reported to the poller as a failed
 * fire.</strong> It is written to the fire log as FAILED and counted, but the
 * fire is returned as completed. Reported as failed, the schedule would go onto
 * the retry path, and after {@code eddi.schedule.max-retries} failures in a row
 * (a vault outage of a few minutes) it would be dead-lettered: checkpoints
 * would stop for good, silently, and a period without checkpoints cannot be
 * made up later. The heartbeat runs again at its next interval, and that run
 * covers what was missed.
 *
 * @since 6.8.0
 */
public final class AuditCheckpointSchedules {

    public static final String SCHEDULE_NAME = "audit-checkpoints";
    public static final String METADATA_TYPE_KEY = "auditCheckpointType";
    public static final String METADATA_TYPE_CHECKPOINT = "checkpoint";

    private AuditCheckpointSchedules() {
    }

    public static Map<String, Object> checkpointMetadata() {
        return Map.of(METADATA_TYPE_KEY, METADATA_TYPE_CHECKPOINT);
    }

    /** Whether a schedule's metadata marks the checkpoint schedule. */
    public static boolean isCheckpoint(Map<String, Object> metadata) {
        return metadata != null && METADATA_TYPE_CHECKPOINT.equals(metadata.get(METADATA_TYPE_KEY));
    }

    /**
     * Whether a stored schedule has the shape the server gives its own heartbeat:
     * the marker, the exact reserved name, no agent and a heartbeat trigger. The
     * marker alone is not provenance: before this feature, any schedule editor
     * could save a schedule with any metadata, so a stored row that carries the
     * marker was not necessarily written by EDDI. Execution (which skips the
     * creator's access check) and startup adoption therefore require this shape; a
     * row that has the marker but not the shape is an ordinary schedule and takes
     * the ordinary path.
     */
    public static boolean isServerOwned(ScheduleConfiguration schedule) {
        return schedule != null && isCheckpoint(schedule.getMetadata()) && SCHEDULE_NAME.equals(schedule.getName()) && schedule.getAgentId() == null
                && schedule.getTriggerType() == ScheduleConfiguration.TriggerType.HEARTBEAT;
    }

    /**
     * Whether a client-supplied schedule body claims the reserved name or marker —
     * refused over REST: only the server creates it.
     */
    public static boolean claims(ScheduleConfiguration schedule) {
        return schedule != null && (schedule.getMetadata() != null && schedule.getMetadata().containsKey(METADATA_TYPE_KEY)
                || schedule.getName() != null && SCHEDULE_NAME.equalsIgnoreCase(schedule.getName().trim()));
    }

    /** Whether a stored schedule is the server's own. */
    public static boolean isSystem(ScheduleConfiguration schedule) {
        return schedule != null && (schedule.getMetadata() != null && schedule.getMetadata().containsKey(METADATA_TYPE_KEY)
                || SCHEDULE_NAME.equals(schedule.getName()) && schedule.getAgentId() == null);
    }
}
