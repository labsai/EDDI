/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.WatchSettings;

import java.time.Instant;
import java.util.List;

/**
 * What the REST endpoints of the source watch answer. Titles and summaries are
 * text written by whoever controls the feed.
 */
public final class WatchViews {

    private WatchViews() {
    }

    /** One source as it was last polled. */
    public record SourceStatus(String id, String label, String url, Instant lastPolledAt, Instant lastListedAt, Instant baselinedAt,
            int failures, Instant backoffUntil, String lastError, boolean stopped, Instant possibleGapAt, String tdmReservation) {
    }

    /** What the watch used today (UTC). {@code budgetUsd} is null without one. */
    public record Usage(String day, int deliveries, int maxDeliveries, double spentUsd, Double budgetUsd) {
    }

    /**
     * Either {@code pollSeconds}, or {@code cron} with the {@code timeZone} it is
     * read in; the other is null. {@code limits} are the ones in effect, defaults
     * applied.
     */
    public record Status(String integrationId, Integer pollSeconds, Instant nextPollAt, Instant lastPollAt, long pendingItems, Usage today,
            List<SourceStatus> sources, WatchSettings.Limits limits, String cron, String timeZone) {
    }

    /**
     * One ledger row. {@code taskId} is set for a backlog target: the task, or the
     * intake item while it waits for review.
     */
    public record Item(String sourceId, String itemKey, String change, String state, String title, String url, Instant publishedAt,
            Instant firstSeenAt, Instant lastSeenAt, String deliveryId, String conversationId, String groupConversationId, String taskId,
            String groupId, int attempts, Instant nextAttemptAt, String lastError) {
    }

    /** {@code nextCursor} is null on the last page. */
    public record ItemPage(List<Item> items, String nextCursor) {
    }

    /**
     * One entry of a previewed feed. {@code filteredBy} is {@code age},
     * {@code include} or {@code exclude} when {@code wouldDeliver} is false.
     */
    public record PreviewItem(String title, String url, String summary, Instant publishedAt, List<String> categories,
            boolean wouldDeliver, String filteredBy) {
    }

    /** {@code error} is null when the source was read. */
    public record SourcePreview(String id, String label, String error, String tdmReservation, List<String> warnings, int totalItems,
            List<PreviewItem> items) {
    }

    public record Preview(List<SourcePreview> sources) {
    }
}
