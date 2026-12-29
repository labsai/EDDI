/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.alerts;

import ai.labs.eddi.engine.alerts.model.WatchAlertEvent;

import java.time.LocalDate;

/**
 * Something that happened to a source watch. Every text comes from the watch's
 * configuration, never from a feed: alerts go to Slack, mail and webhooks.
 *
 * @param sourceId
 *            the source, for the two source events; else null
 * @param sourceLabel
 *            the source's configured label, or null
 * @param count
 *            the limit, the failures or the items concerned
 * @param day
 *            the UTC day, which the alert is once for
 */
public record WatchOccurrence(String watchId, String watchName, WatchAlertEvent event, String sourceId, String sourceLabel, int count,
        LocalDate day) {

    /** What happened, in words built from the fields above. */
    public String describe() {
        String source = sourceLabel == null ? sourceId : sourceLabel;
        String what = switch (event) {
            case DAILY_DELIVERY_LIMIT -> "the daily delivery limit of " + count + " is reached";
            case DAILY_COST_BUDGET -> "the daily cost budget is used up";
            case SOURCE_FAILING -> "source \"" + source + "\" failed " + count + " times in a row";
            case SOURCE_STOPPED -> "source \"" + source + "\" is gone (410) and no longer read";
            case ITEMS_FAILED -> count + " item(s) could not be delivered and were given up";
            case WAITING_OVERFLOW -> count + " waiting item(s) were dropped because too many wait";
        };
        return "watch \"" + (watchName == null || watchName.isBlank() ? watchId : watchName) + "\": " + what;
    }
}
