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
 * row per integration with the UTC day's spend and delivery count, and a set of
 * one-off notice keys. MongoDB and PostgreSQL twins, selected by
 * {@code eddi.datastore.type}. No user id is stored.
 * <p>
 * <b>Writers.</b> A source row is written whole by the poller of its watch,
 * which the schedule claim makes one node at a time. The day counters are
 * changed by any node and every change is atomic.
 * <p>
 * <b>Day roll-over.</b> {@link #addSpend} and {@link #tryReserveDelivery} start
 * a new day by resetting <em>both</em> the spend and the delivery count. A call
 * for a day <em>older</em> than the stored one (a late booking, a node whose
 * clock lags) changes nothing, so it cannot wipe the newer day's counters.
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
     */
    record SourceState(String integrationId, String sourceId, String sourceUrl, String etag, String lastModified, Instant baselinedAt,
            Instant lastListedAt, Instant lastPolledAt, int failures, Instant backoffUntil, String lastError, boolean stopped, Instant possibleGapAt,
            String tdmReservation) {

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
            return new SourceState(integrationId, sourceId, sourceUrl, null, null, null, null, null, 0, null, null, false, null, null);
        }
    }

    /** What an integration used on {@code day} (UTC). */
    record DailyUsage(LocalDate day, double spentUsd, int deliveries) {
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

    /**
     * Adds {@code amountUsd} to the spend of {@code day}, atomically.
     *
     * @return the stored day's spend after the call
     */
    double addSpend(String integrationId, LocalDate day, double amountUsd);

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
