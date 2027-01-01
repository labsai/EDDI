/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.spend;

import java.util.List;

/**
 * Day-bucketed document spend: one counter per (subject kind, subject, UTC
 * day), holding the dollars charged and the number of charges.
 * <p>
 * <b>Every write is one atomic increment</b> on the database ({@code $inc}
 * upsert on MongoDB, {@code INSERT … ON CONFLICT DO UPDATE} on PostgreSQL), so
 * concurrent charges on any node add up exactly; nothing reads a counter to
 * write it back. The charge's id is part of that write, so posting a charge
 * again ({@code SpendOutbox}) does not count it twice. Reads ({@link #spent})
 * serve the admission check only.
 * <p>
 * <b>Retention</b> is applied by the store on write: {@link #add} deletes the
 * same subject's buckets older than the oldest retained day and, at most every
 * {@link #SWEEP_INTERVAL_MILLIS} per store instance, every subject's
 * ({@link #deleteBefore}). MongoDB also keeps a TTL index as a backstop.
 * <p>
 * Methods throw {@link DocumentSpendStoreException} when the database cannot
 * answer; callers fail closed on admission and log on charging.
 */
public interface IDocumentSpendStore {

    /** How often, at most, a store sweeps every subject's expired buckets. */
    long SWEEP_INTERVAL_MILLIS = 10 * 60 * 1000L;

    /** What a counter counts against. */
    enum SubjectKind {
        /**
         * A user, by the user id a conversation carries. Personal data: erased with the
         * user.
         */
        USER,
        /**
         * A team space ({@code team:<path>}). Holds no user id and survives a member's
         * erasure.
         */
        TEAM,
        /**
         * A document (its root's storage reference): only {@code calls} are counted —
         * the summary jobs started for it that day
         * ({@code eddi.documents.summary.max-calls-per-document-per-day}). Holds no
         * user id; expires with the other buckets.
         */
        DOCUMENT
    }

    /** One day's counter. */
    record DaySpend(SubjectKind kind, String subject, long epochDay, double spentUsd, long calls) {
    }

    /**
     * The answer to {@link #addOnce}.
     *
     * @param after
     *            the bucket after the call
     * @param added
     *            whether this call added the charge; false when an earlier one had
     */
    record DayPosting(DaySpend after, boolean added) {
    }

    /** {@link #addOnce} for a charge that is never posted again: it has no id. */
    default DaySpend add(SubjectKind kind, String subject, long epochDay, double usd, long oldestRetainedDay) {
        return addOnce(null, kind, subject, epochDay, usd, oldestRetainedDay).after();
    }

    /**
     * Adds {@code usd} and one call to the subject's bucket for {@code epochDay},
     * creating it if needed — unless the bucket already took {@code chargeId}, in
     * which case nothing changes. The id and the amount are written atomically, and
     * the id is kept exactly as long as the bucket, so a charge posted again
     * however late either finds its id or is too old to be posted
     * ({@code SpendOutbox}). Also deletes the subject's buckets before
     * {@code oldestRetainedDay}.
     *
     * @param chargeId
     *            identifies the charge across retries and nodes; null for one that
     *            is never posted again
     * @param usd
     *            dollars to add; a non-finite or negative value adds nothing (the
     *            call is still counted)
     */
    DayPosting addOnce(String chargeId, SubjectKind kind, String subject, long epochDay, double usd, long oldestRetainedDay);

    /**
     * Undoes one {@link #addOnce} to a {@link SubjectKind#USER} bucket and deletes
     * the bucket when that was its only charge. Does nothing when no bucket of
     * {@code epochDay} took {@code chargeId}. When it fails, calling it again
     * finishes it: the charge is taken off once, and a bucket the first attempt
     * left without a charge is still deleted.
     */
    void removeUserCharge(String chargeId, long epochDay, double usd);

    /**
     * Takes one call off the subject's bucket for {@code epochDay}: for a slot that
     * was counted before work that then did not start. One atomic decrement, never
     * below zero; no bucket, nothing to do.
     */
    void removeCall(SubjectKind kind, String subject, long epochDay);

    /** Dollars charged to the subject on {@code epochDay}; 0 without a bucket. */
    double spent(SubjectKind kind, String subject, long epochDay);

    /** Deletes every bucket of the subject; returns how many. */
    long deleteBySubject(SubjectKind kind, String subject);

    /** The subject's buckets, newest first, at most {@code max}. */
    List<DaySpend> findBySubject(SubjectKind kind, String subject, int max);

    /** Deletes every subject's buckets before {@code oldestRetainedDay}. */
    long deleteBefore(long oldestRetainedDay);
}
