/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;

import java.util.Map;

/**
 * The system schedule the personal library's maintenance runs on:
 * {@code document-library-reaper}, a heartbeat recognised by its metadata
 * marker, which {@code ScheduleFireExecutor} routes to
 * {@link DocumentLibraryReaper} instead of a conversation. The schedule store's
 * claim and lease make one node run a pass at a time.
 *
 * @since 6.8.0
 */
public final class DocumentLibrarySchedules {

    public static final String SCHEDULE_NAME = "document-library-reaper";
    public static final String METADATA_TYPE_KEY = "documentLibraryType";
    public static final String METADATA_TYPE_REAPER = "reaper";

    /**
     * How often the reaper runs: hourly. Retention and the grace period are counted
     * in days, so an hour late is never noticeable, and a pass that finds nothing
     * costs two indexed queries.
     */
    public static final long REAP_INTERVAL_SECONDS = 3_600;

    private DocumentLibrarySchedules() {
    }

    public static Map<String, Object> reaperMetadata() {
        return Map.of(METADATA_TYPE_KEY, METADATA_TYPE_REAPER);
    }

    /** Whether a schedule's metadata marks the reaper. */
    public static boolean isReaper(Map<String, Object> metadata) {
        return metadata != null && METADATA_TYPE_REAPER.equals(metadata.get(METADATA_TYPE_KEY));
    }

    /**
     * Whether a client-supplied schedule body claims the reserved name or marker —
     * refused over REST: only the server creates the reaper.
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
