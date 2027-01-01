/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * The durable per-document work table of a source: what discovery listed and
 * the drain has not processed yet.
 *
 * <p>
 * It lives on the document-state rows themselves
 * ({@link IIngestionStateStore}), keyed {@code (source, document)} like them,
 * so one row says both what a document was last ingested as and what is still
 * to be done with it. A run lists the source and <em>enqueues</em> every
 * document that needs fetching; it then <em>claims</em> due rows in batches and
 * processes them one by one. Whatever a run does not finish stays in the table:
 * a crash, a deploy or the end of the time budget loses at most the rows a run
 * had claimed, and those become claimable again once their claim expires.
 *
 * <h2>The rules</h2>
 *
 * <ul>
 * <li><b>Enqueueing is idempotent.</b> A document already queued (pending,
 * claimed or failed for good) under the same version token keeps its row as it
 * is — its {@code notBefore} and attempt count included. Re-listing a source
 * must not undo a throttle's deferral, nor re-arm a poisoned document. A new
 * version token re-arms the row and bumps its {@code workVersion}. A document
 * that was never ingested and whose last work is {@code DONE} at the same token
 * — a file with no text, one too large for any run — only gets the run stamp
 * too: nothing about it changed, so it is not downloaded again every listing. A
 * document that was ingested once is always queued again when it is listed as
 * changed, because then its vectors are what is at stake.</li>
 * <li><b>Enqueueing counts as seeing.</b> It stamps the row with the listing
 * run's id, as {@link IIngestionStateStore#recordUnreachable} does, so a
 * document the listing found but the drain has not reached is never counted as
 * missed. It never touches the content hash, the validators, the miss counter
 * or the tombstone: a queued document is not an ingested one. A document the
 * source has never held gets a row that is {@code tombstoned} with no content
 * hash — it has no vectors, and every reader already treats such a row as
 * "embed me".</li>
 * <li><b>Claims are exclusive.</b> A claim moves a row to {@code CLAIMED} in
 * one atomic statement per row, so two claimers — two threads, two nodes —
 * never hold the same row. A claim whose lease ({@code claimUntil}) has passed
 * can be claimed again: that is how a crashed run's rows come back. So can a
 * claim held by any run other than the claimer: only the run that owns the
 * source's rows can claim at all (claims are fenced like document writes), so a
 * claim by another run belongs to one that has ended — whose release did not
 * land — or to one that was reaped, whose writes are fenced already.</li>
 * <li><b>Completion is conditional</b> on the claimer and the
 * {@code workVersion} it claimed. When discovery queued a newer version while a
 * worker held the old one, the worker's completion matches nothing and the
 * newer work stays pending.</li>
 * <li><b>Deferring is not failing.</b> {@link #deferWork} moves a row's
 * {@code notBefore} and leaves its attempts alone — for a throttle, a budget
 * stop or lost ownership. {@link #failWork} counts an attempt, and a row that
 * reaches the cap is poisoned until its version changes or
 * {@link #retryFailedWork} re-arms it.</li>
 * <li><b>A lost run counts against the document it was working on.</b>
 * {@link #startWork} marks the row before its document is processed, and
 * everything that settles or releases the claim takes the mark away. A mark
 * that is still there when the row is claimed again means the run ended in the
 * middle — most likely with the process. That is an attempt, so a document that
 * ends the process cannot do so for ever. The rows the run had claimed and not
 * started are untouched.</li>
 * </ul>
 *
 * <p>
 * <b>The deletion invariant:</b> a document that is still reachable must never
 * lose its vectors through a queued deletion. So the latest report about a
 * document wins: a live one replaces its queued deletion ({@link #enqueueWork})
 * or, when processed without being queued, withdraws it
 * ({@link #cancelQueuedDeletion}). And a producer queues a deletion only when
 * nothing it can see still reaches the document; where it cannot tell (a folder
 * reached through a shortcut) it owes a full listing instead.
 */
public interface IngestionWorkQueue {

    /** Where a row's work stands. Null on a row that never had any. */
    enum WorkState {
        /** Waiting for a claim once {@code notBefore} has passed. */
        PENDING,
        /** Held by a claimer until {@code claimUntil}. */
        CLAIMED,
        /** The last work queued for the row was processed. */
        DONE,
        /** Failed {@code maxAttempts} times; re-armed only by a new version. */
        POISON;

        /** Reads a stored state, tolerating one this build does not know. */
        public static WorkState parse(String stored) {
            if (stored == null) {
                return null;
            }
            try {
                return valueOf(stored);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    /**
     * One document to queue.
     *
     * @param versionToken
     *            the version discovery saw (a Drive checksum, an upload's hash);
     *            null when the source has none. Two nulls are equal: the drain
     *            fetches the current content whatever was listed, so re-queueing
     *            would only reset the row's deferral
     * @param payload
     *            what the drain needs to rebuild the work item — the connector's
     *            hints and the citation — as opaque text, at most
     *            {@link #MAX_PAYLOAD_LENGTH} characters
     * @param folderChain
     *            the folder chain discovery found the document under
     *            ({@code /a/b/}), recorded on the row so that a folder which later
     *            leaves the scope can find the documents below it; null keeps what
     *            the row has
     */
    record WorkRequest(String documentId, String versionToken, String payload, String folderChain) {

        /** A document without a folder chain. */
        public WorkRequest(String documentId, String versionToken, String payload) {
            this(documentId, versionToken, payload, null);
        }
    }

    /**
     * The version token of queued work that removes a document instead of ingesting
     * it — a change feed's deletion. No source reports it, so a deletion queued
     * over pending ingest work re-arms the row rather than passing for equal work,
     * and the reverse. A complete listing does not withdraw it
     * ({@link #cancelUnlistedWork}): a document the listing did not see is exactly
     * one whose deletion must still happen. Two deletions are equal work only with
     * equal payloads: a real one replaces a queued media withdrawal, which is
     * dropped when media is read again.
     */
    String DELETE_TOKEN = "!delete";

    /** The longest payload a row carries. */
    int MAX_PAYLOAD_LENGTH = 16_384;

    /**
     * The most documents one {@link #enqueueWork(String, String, List, Instant)}
     * call takes.
     */
    int MAX_ENQUEUE_BATCH = 1_000;

    /** What {@link #enqueueWork} did. */
    enum EnqueueOutcome {
        /** The row now has pending work at this version. */
        QUEUED,
        /**
         * Equal work was already queued (or poisoned); the row only got the run stamp.
         */
        ALREADY_QUEUED,
        /** The row belongs to another run; nothing was written. */
        FENCED
    }

    /**
     * A claimed row, handed to the drain.
     *
     * @param attempts
     *            what it has failed so far, a run lost while working on it included
     * @param interrupted
     *            whether the last run that worked on it was lost in the middle;
     *            that attempt is already in {@code attempts}
     */
    record WorkClaim(String documentId, long workVersion, String versionToken, String payload, int attempts, boolean interrupted) {
    }

    /** What {@link #failWork} did. */
    enum FailOutcome {
        /** The row waits for another attempt after its backoff. */
        RETRY,
        /** The row reached the attempt cap and is poisoned. */
        POISONED,
        /** The claim was no longer this claimer's, or the version moved on. */
        NOT_CLAIMED
    }

    /**
     * Counts by work state, for progress.
     *
     * @param queued
     *            pending rows that may be claimed now
     * @param waiting
     *            pending rows whose {@code notBefore} is still ahead — deferred by
     *            a throttle, a budget or a backoff
     * @param inFlight
     *            claimed rows
     * @param done
     *            rows whose last work was processed
     * @param failed
     *            poisoned rows
     * @param nextAttemptAt
     *            the earliest {@code notBefore} of a waiting row; null when none
     *            waits
     */
    record WorkCounts(long queued, long waiting, long inFlight, long done, long failed, Instant nextAttemptAt) {

        public static final WorkCounts NONE = new WorkCounts(0, 0, 0, 0, 0, null);

        /** Rows that still need a run: queued, waiting or in flight. */
        public long outstanding() {
            return queued + waiting + inFlight;
        }
    }

    /**
     * Queues one document for the drain — see the interface for when this is a
     * no-op. Fenced on {@code runId} like every document write.
     */
    default EnqueueOutcome enqueueWork(String sourceId, String runId, WorkRequest request, Instant now) {
        return enqueueWork(sourceId, runId, List.of(request), now).get(0);
    }

    /**
     * Queues up to {@link #MAX_ENQUEUE_BATCH} documents in a few statements — one
     * listing page at a time, not one round trip per document.
     *
     * <p>
     * A document named more than once is judged by its last request alone
     * ({@link #lastPerDocument}): a deletion followed by the live file again must
     * leave the live file queued.
     *
     * @return the outcome of each request, in order
     */
    List<EnqueueOutcome> enqueueWork(String sourceId, String runId, List<WorkRequest> requests, Instant now);

    /**
     * The one collapse rule of every store: per document, the last request is
     * written and keeps its own outcome; the earlier ones report
     * {@link EnqueueOutcome#ALREADY_QUEUED}, or {@link EnqueueOutcome#FENCED} when
     * the last one did. A folder chain only an earlier request named is kept.
     *
     * @param write
     *            queues requests that name each document once, one outcome each
     */
    static List<EnqueueOutcome> lastPerDocument(List<WorkRequest> requests,
                                                Function<List<WorkRequest>, List<EnqueueOutcome>> write) {
        Map<String, WorkRequest> latest = new LinkedHashMap<>();
        for (WorkRequest request : requests) {
            latest.merge(request.documentId(), request, (earlier, later) -> later.folderChain() != null
                    ? later
                    : new WorkRequest(later.documentId(), later.versionToken(), later.payload(), earlier.folderChain()));
        }
        List<WorkRequest> distinct = List.copyOf(latest.values());
        List<EnqueueOutcome> written = write.apply(distinct);
        Map<String, EnqueueOutcome> byDocument = new HashMap<>();
        Map<String, Integer> lastIndex = new HashMap<>();
        for (int i = 0; i < distinct.size(); i++) {
            byDocument.put(distinct.get(i).documentId(), written.get(i));
        }
        for (int i = 0; i < requests.size(); i++) {
            lastIndex.put(requests.get(i).documentId(), i);
        }
        List<EnqueueOutcome> outcomes = new ArrayList<>(requests.size());
        for (int i = 0; i < requests.size(); i++) {
            String documentId = requests.get(i).documentId();
            EnqueueOutcome outcome = byDocument.get(documentId);
            outcomes.add(i == lastIndex.get(documentId) || outcome == EnqueueOutcome.FENCED
                    ? outcome
                    : EnqueueOutcome.ALREADY_QUEUED);
        }
        return outcomes;
    }

    /**
     * Claims up to {@code limit} due rows for {@code claimer}: queued deletions
     * ({@link #DELETE_TOKEN}) before anything else, each group oldest
     * {@code notBefore} first. Due are pending rows due by {@code now}, and claimed
     * rows whose lease passed or that another run holds. Only rows {@code claimer}
     * owns are claimed. A row whose processing was started and never settled counts
     * one more attempt with the claim ({@link #startWork}).
     */
    List<WorkClaim> claimWork(String sourceId, String claimer, int limit, Instant now, Instant claimUntil);

    /**
     * Notes that a claimed row's document is about to be processed, so that losing
     * the run in the middle counts as an attempt. Conditional on the claimer and
     * the version.
     */
    boolean startWork(String sourceId, String documentId, String claimer, long workVersion);

    /** Marks a claimed row done. Conditional on the claimer and the version. */
    boolean completeWork(String sourceId, String documentId, String claimer, long workVersion);

    /**
     * Marks a claimed row done, as {@link #completeWork} does, for a document whose
     * embedding costs more than a whole dollar ceiling, and keeps that cost on the
     * row for {@link #forgetPricedOut}. Conditional on the claimer and the version.
     */
    boolean completeWorkPricedOut(String sourceId, String documentId, String claimer, long workVersion,
                                  long costMicros);

    /**
     * Forgets the version token of every priced-out document a whole ceiling of
     * {@code affordableMicros} now covers, so the next listing that names it queues
     * it again. A change feed does not name an unchanged document: the caller lists
     * in full when this returns more than zero. Fenced on {@code runId}.
     *
     * @return how many documents were forgotten
     */
    int forgetPricedOut(String sourceId, String runId, long affordableMicros);

    /**
     * What a priced-out row keeps as its last error. Fixed width, so the cost
     * compares as text on every database.
     */
    static String pricedOutNote(long costMicros) {
        return PRICED_OUT_PREFIX + String.format(Locale.ROOT, "%019d", Math.max(0, costMicros));
    }

    String PRICED_OUT_PREFIX = "priced-out=";

    /**
     * Returns a claimed row to pending, due at {@code notBefore}, with its attempts
     * unchanged. Conditional on the claimer and the version.
     */
    boolean deferWork(String sourceId, String documentId, String claimer, long workVersion, Instant notBefore);

    /**
     * Counts a failed attempt: the row waits until {@code notBefore}, or is
     * poisoned once it has failed {@code maxAttempts} times. Conditional on the
     * claimer and the version.
     *
     * @param error
     *            why, kept on the row; truncated
     */
    FailOutcome failWork(String sourceId, String documentId, String claimer, long workVersion, String error,
                         Instant notBefore, int maxAttempts);

    /**
     * Returns every row {@code claimer} still holds to pending, due when it was due
     * before. Called when a run ends, so its unprocessed claims need not wait for
     * their lease.
     *
     * @return how many rows were released
     */
    int releaseClaims(String sourceId, String claimer);

    /**
     * Moves every pending row of a source that is due before {@code notBefore} to
     * {@code notBefore}, attempts unchanged — a budget stop: nothing more can be
     * spent before then, so nothing is due before then. Queued deletions
     * ({@link #DELETE_TOKEN}) cost nothing and stay due. Rows due later keep their
     * time; claimed and poisoned rows are untouched. Fenced on {@code runId}: a run
     * that no longer owns the source moves nothing.
     *
     * @return how many rows were deferred
     */
    int deferDueWork(String sourceId, String runId, Instant notBefore);

    /**
     * Makes the pending rows held until exactly {@code deferredUntil} due at
     * {@code now}: what a daily budget stop deferred, once a listing run may find
     * that the ceiling was raised or removed. A row waiting for another time (a
     * throttle, a retry backoff) is left alone, and attempts are not touched.
     * Fenced on {@code runId}. Returns the number of rows moved.
     */
    int resumeDeferredWork(String sourceId, String runId, Instant deferredUntil, Instant now);

    /**
     * Withdraws the pending and poisoned work of every document this run's complete
     * listing did not see: they are not in the source, or not in its scope, any
     * more. A claim a closed run still holds is withdrawn too, as in
     * {@link #cancelWork}. Call it only for a listing that covered the whole source
     * — a partial one saw an arbitrary subset. Queued deletions
     * ({@link #DELETE_TOKEN}) are kept. Fenced on {@code runId}.
     *
     * @return how many rows lost their work
     */
    int cancelUnlistedWork(String sourceId, String runId);

    /**
     * Withdraws the pending or poisoned work of one document — a change feed that
     * reports it deleted after an earlier listing queued it. Left in place, the
     * drain would fetch and index the document again after the cursor has passed
     * its deletion. A row still claimed by another (closed) run is withdrawn too:
     * this run's drain would take that claim over. Work queued after this call is
     * untouched. Fenced on {@code runId}, like {@link #cancelUnlistedWork}.
     *
     * @return whether the document had work that was withdrawn
     */
    boolean cancelWork(String sourceId, String documentId, String runId);

    /**
     * Withdraws the queued deletion of one document: a listing reported it live and
     * its item is processed where it was found, so no queued upsert replaces the
     * deletion. Pending, claimed and poisoned deletions alike; any other work
     * stays. Fenced on {@code runId} like {@link #cancelUnlistedWork}.
     *
     * @return whether a deletion was withdrawn
     */
    boolean cancelQueuedDeletion(String sourceId, String documentId, String runId);

    /** Counts by work state; {@link WorkCounts#NONE} for a source without work. */
    WorkCounts workCounts(String sourceId, Instant now);

    /** Re-arms every poisoned row of a source, due at once with no attempts. */
    int retryFailedWork(String sourceId, Instant now);

    /**
     * Re-arms the poisoned deletions of a source: due at {@code now}, their
     * attempts kept, so one that fails again is tried once a day. This build never
     * gives a deletion up; a node from before that rule, in a mixed cluster or
     * after a rollback, can. Fenced on {@code runId}, like
     * {@link #cancelUnlistedWork}.
     *
     * @return how many were re-armed
     */
    int rearmFailedDeletions(String sourceId, String runId, Instant now);
}
