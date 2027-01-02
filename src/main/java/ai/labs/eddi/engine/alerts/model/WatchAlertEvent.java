/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.alerts.model;

/**
 * What a {@link AlertSource#WATCH} rule reports. Each fires at most once per
 * rule, watch (and source) and UTC day.
 */
public enum WatchAlertEvent {
    /** The daily delivery limit holds items back. */
    DAILY_DELIVERY_LIMIT,
    /** The daily cost budget holds items back. */
    DAILY_COST_BUDGET,
    /** A source failed three times in a row. */
    SOURCE_FAILING,
    /** A source answered 410 Gone and is no longer read. */
    SOURCE_STOPPED,
    /** Items were given up: their delivery failed for good. */
    ITEMS_FAILED,
    /** More items waited than the watch keeps; the oldest were dropped. */
    WAITING_OVERFLOW
}
