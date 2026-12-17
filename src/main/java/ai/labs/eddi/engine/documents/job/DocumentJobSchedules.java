/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;

import java.util.Map;

/**
 * The one system schedule document jobs run on: {@code document-job-sweeper}, a
 * heartbeat recognised by its metadata marker, which
 * {@code ScheduleFireExecutor} routes to {@link DocumentJobSweeper} instead of
 * a conversation. The schedule store's claim and lease make one node run a
 * sweep at a time; the job records themselves are the queue.
 *
 * @since 6.8.0
 */
public final class DocumentJobSchedules {

    public static final String SCHEDULE_NAME = "document-job-sweeper";
    public static final String METADATA_TYPE_KEY = "documentJobType";
    public static final String METADATA_TYPE_SWEEPER = "sweeper";

    /** How often the sweeper runs. */
    public static final long SWEEP_INTERVAL_SECONDS = 60;

    private DocumentJobSchedules() {
    }

    public static Map<String, Object> sweeperMetadata() {
        return Map.of(METADATA_TYPE_KEY, METADATA_TYPE_SWEEPER);
    }

    /** Whether a schedule's metadata marks the sweeper. */
    public static boolean isSweeper(Map<String, Object> metadata) {
        return metadata != null && METADATA_TYPE_SWEEPER.equals(metadata.get(METADATA_TYPE_KEY));
    }

    /**
     * Whether a client-supplied schedule body claims the reserved name or marker —
     * refused over REST: only the server creates the sweeper.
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
