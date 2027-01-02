/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Polling state of the source watches, next to the {@link IWatchItemLedger}:
 * one row per integration and source (validators, back-off, last listing), one
 * row per integration with the UTC day's delivery count, one row per started
 * conversation or group discussion with the cost counted for it, and a set of
 * one-off notice keys. MongoDB and PostgreSQL twins, selected by
 * {@code eddi.datastore.type}. No user id is stored.
 * <p>
 * <b>Writers.</b> A source row is written whole by the poller of its watch,
 * which the schedule claim makes one node at a time. The day counters are
 * changed by any node and every change is atomic.
 * <p>
 * <b>Day roll-over.</b> {@link #tryReserveDelivery} starts a new day by
 * resetting the delivery count. A call for a day <em>older</em> than the stored
 * one (a node whose clock lags) changes nothing.
 * <p>
 * <b>Costs.</b> The spend of a day is the sum, over the cost rows, of what was
 * booked to each on that day. Booking is one conditional write of one row
 * ({@link #bookCost}), so a crash or a second node can neither lose nor repeat
 * it.
 */
public interface IWatchStateStore {

    int MAX_URL = 2048;
    int MAX_ETAG = 1024;
    int MAX_LAST_MODIFIED = 128;
    int MAX_ERROR = 512;
    int MAX_TDM = 512;

    /**
     * The state of one source. All instants are kept to millisecond precision.
     *
     * @param sourceUrl
     *            the address the state belongs to; a changed address needs a new
     *            baseline
     * @param baselinedAt
     *            when the first run recorded what was there, or null
     * @param lastListedAt
     *            the last successful full read, or null; retention reads it, so it
     *            must not be later than the {@code lastSeenAt} the same read gave
     *            its items
     * @param lastPolledAt
     *            the last attempt, successful or not
     * @param backoffUntil
     *            no poll before this instant, or null
     * @param stopped
     *            the source is not polled until it is edited ({@code 410 Gone})
     * @param possibleGapAt
     *            the last poll that found no item it already knew, or null
     * @param tdmReservation
     *            the source's text-and-data-mining reservation as read, or null
     * @param newAddress
     *            the address was changed and its feed has not been recorded yet:
     *            that first recording only baselines, however many reads fail
     *            before it
     */
    record SourceState(String integrationId, String sourceId, String sourceUrl, String etag, String lastModified, Instant baselinedAt,
            Instant lastListedAt, Instant lastPolledAt, int failures, Instant backoffUntil, String lastError, boolean stopped, Instant possibleGapAt,
            String tdmReservation, boolean newAddress) {

        public SourceState {
            if (integrationId == null || sourceId == null) {
                throw new IllegalArgumentException("integrationId and sourceId are required");
            }
            sourceUrl = WatchText.cap(sourceUrl, MAX_URL);
            etag = WatchText.cap(etag, MAX_ETAG);
            lastModified = WatchText.cap(lastModified, MAX_LAST_MODIFIED);
            lastError = WatchText.cap(lastError, MAX_ERROR);
            tdmReservation = WatchText.cap(tdmReservation, MAX_TDM);
            baselinedAt = WatchText.millis(baselinedAt);
            lastListedAt = WatchText.millis(lastListedAt);
            lastPolledAt = WatchText.millis(lastPolledAt);
            backoffUntil = WatchText.millis(backoffUntil);
            possibleGapAt = WatchText.millis(possibleGapAt);
        }

        /** A source never polled. */
        public static SourceState initial(String integrationId, String sourceId, String sourceUrl) {
            return new SourceState(integrationId, sourceId, sourceUrl, null, null, null, null, null, 0, null, null, false, null, null, false);
        }
    }

    /** The delivery slots an integration took on {@code day} (UTC). */
    record DailyUsage(LocalDate day, int deliveries) {
    }

    /** What a cost row belongs to. */
    enum CostKind {
        /** An agent conversation. */
        AGENT,
        /** A group discussion. */
        GROUP
    }

    /**
     * The cost counted so far for one conversation or group discussion a watch
     * started.
     *
     * @param refId
     *            the conversation or group conversation id
     * @param countedUsd
     *            the stored cost that has been booked to some day
     * @param day
     *            the last day something was booked, or null
     * @param dayUsd
     *            what was booked on {@code day}
     * @param checkedAt
     *            the last time the stored cost was read, or null
     * @param closed
     *            no longer read
     */
    record TrackedCost(String integrationId, String refId, CostKind kind, Instant startedAt, double countedUsd, LocalDate day, double dayUsd,
            Instant checkedAt, boolean closed) {
        public TrackedCost {
            startedAt = WatchText.millis(startedAt);
            checkedAt = WatchText.millis(checkedAt);
        }
    }

    Optional<SourceState> readSource(String integrationId, String sourceId);

    /** Every source row of the integration, ordered by source id. */
    List<SourceState> listSources(String integrationId);

    /** Writes the whole row (upsert). */
    void saveSource(SourceState state);

    /** Removes the row of a source that is no longer configured. */
    void deleteSource(String integrationId, String sourceId);

    /** The counters of the latest day booked, whatever today is. */
    Optional<DailyUsage> readUsage(String integrationId);

    /** Starts a cost row; does nothing when it exists. */
    void trackCost(String integrationId, String refId, CostKind kind, Instant startedAt);

    Optional<TrackedCost> readCost(String integrationId, String refId);

    /**
     * The rows still being read, those never read first, then the longest not read.
     */
    List<TrackedCost> openCosts(String integrationId, int limit);

    /**
     * Raises the counted cost from {@code countedUsd} to {@code totalUsd} and books
     * the difference to {@code day}, or to the row's day when that is later.
     *
     * @return false, changing nothing, when the row no longer counts
     *         {@code countedUsd} or does not exist
     */
    boolean bookCost(String integrationId, String refId, double countedUsd, double totalUsd, LocalDate day);

    /** Records that the row's cost was read, and whether it is read again. */
    void markCostChecked(String integrationId, String refId, Instant now, boolean closed);

    /** What was booked on {@code day} over all rows of the integration. */
    double spentOn(String integrationId, LocalDate day);

    /** Removes closed rows that hold nothing of {@code today} or later. */
    void deleteClosedCosts(String integrationId, LocalDate today);

    /**
     * Removes, for every integration, rows started before {@code startedBefore}: a
     * bound for rows nothing settles any more. A row holding spend of {@code today}
     * stays, as {@link #spentOn} still needs it.
     */
    void purgeCosts(Instant startedBefore, LocalDate today);

    /**
     * Takes one of {@code dailyCap} delivery slots of {@code day}, atomically
     * across nodes.
     *
     * @return whether the slot was granted
     */
    boolean tryReserveDelivery(String integrationId, LocalDate day, int dailyCap);

    /**
     * Gives back a slot reserved on {@code day} (nothing was delivered). Does
     * nothing when the day has rolled over since, and never goes below zero.
     */
    void releaseDelivery(String integrationId, LocalDate day);

    /**
     * Records that the notice {@code noticeKey} went out for this integration, once
     * cluster-wide.
     *
     * @return true for the one caller that claimed it
     */
    boolean claimNotice(String integrationId, String noticeKey, Instant now);

    /** Removes everything held for the integration (it was deleted). */
    void delete(String integrationId);
}
