/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import java.util.Map;

/**
 * How a watch poll is marked on a {@code ScheduleConfiguration}, the same
 * convention as the mailbox polls: {@code ScheduleFireExecutor} recognises the
 * metadata and hands the fire to {@link WatchPoller}. The name is deterministic
 * ({@code watch-poll:<integrationId>}), and a row whose name does not match its
 * metadata is refused.
 */
public final class WatchPollSchedules {

    /** Present on every schedule that drives a watch poll. */
    public static final String METADATA_TYPE_KEY = "watchPoll";

    public static final String METADATA_INTEGRATION_ID = "integrationId";

    private static final String NAME_PREFIX = "watch-poll:";

    private WatchPollSchedules() {
    }

    public static boolean isWatchPollSchedule(Map<String, Object> metadata) {
        return metadata != null && Boolean.TRUE.equals(metadata.get(METADATA_TYPE_KEY));
    }

    /** Whether a schedule body claims to be one (any value of the marker). */
    public static boolean declaresWatchPoll(Map<String, Object> metadata) {
        return metadata != null && metadata.containsKey(METADATA_TYPE_KEY);
    }

    public static String scheduleName(String integrationId) {
        return NAME_PREFIX + integrationId;
    }

    public static Map<String, Object> metadata(String integrationId) {
        return Map.of(METADATA_TYPE_KEY, Boolean.TRUE, METADATA_INTEGRATION_ID, integrationId);
    }

    public static String integrationId(Map<String, Object> metadata) {
        return metadata == null || !(metadata.get(METADATA_INTEGRATION_ID) instanceof String id) ? null : id;
    }
}
