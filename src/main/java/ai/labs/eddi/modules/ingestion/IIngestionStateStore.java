/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Per-source record of what has been ingested, and the history of the runs that
 * did it.
 *
 * <p>
 * Ingestion is a reconciliation, not an append: every run compares what a
 * source offers now against what the knowledge base already holds, and has to
 * decide per document whether to skip it, re-embed it, or conclude it is gone.
 * That decision needs durable state, and getting its shape wrong corrupts a
 * knowledge base quietly — the failure mode is an answer citing text that was
 * deleted from the source months ago, with nothing in any log.
 *
 * <h2>Three rules that are easy to get wrong</h2>
 *
 * <p>
 * <b>Record a document only after its vectors are safely stored.</b>
 * {@link #recordIngested} exists separately from {@link #lookup} for exactly
 * this reason. A store that writes the new hash while *deciding* whether to
 * ingest will mark a document done even when the embedding call afterwards
 * fails — and because the hash now matches, every later run reports it
 * "unchanged" and it is never embedded again. One provider timeout silently
 * costs you a page, permanently.
 *
 * <p>
 * <b>A document missing from one run is not a deleted document.</b> Sites go
 * down, crawls hit their page cap, networks blip. {@link #tombstoneMissing}
 * therefore counts consecutive misses and only tombstones after a threshold,
 * and callers must not call it at all for a run that failed. Tombstoning is
 * what drives vector deletion, so a hair trigger here empties a knowledge base
 * because a site was briefly unreachable.
 *
 * <p>
 * <b>A run that has been superseded must not write anything.</b> A worker can
 * stall past the stale threshold, have its run reaped by
 * {@link #reapStaleRuns}, and wake up afterwards — by which time a replacement
 * run owns the source. Its late {@code record*} calls would land on rows that
 * belong to the new run. The worst case is not a miscounted run: a document the
 * previous run tombstoned had its vectors deleted, so a stale
 * {@link #recordIngested} that clears the tombstone and restores the old hash
 * makes every later run report the page "unchanged" and it is never embedded
 * again — the page is gone from retrieval for good, with nothing in any log.
 * Implementations must therefore <b>fence</b> document writes, as described
 * below.
 *
 * <h2>The fence</h2>
 *
 * <p>
 * Every document row records which run <em>owns</em> it. Ownership changes in
 * exactly two places, and both are single statements the database applies
 * atomically:
 *
 * <ul>
 * <li>{@link #startRun} takes ownership of the source's document rows for the
 * run it has just claimed.</li>
 * <li>{@link #reapStaleRuns} releases ownership when it actually reaps
 * something, so a reaped worker is fenced from that moment rather than only
 * once a replacement claims the source.</li>
 * </ul>
 *
 * <p>
 * Every {@code record*} and {@link #tombstoneMissing} call then carries its
 * {@code runId} into the update's own filter, so a write from a run that no
 * longer owns the source matches nothing. The caller reads no extra state and
 * makes no extra round trip: the {@code runId} it already passes <em>is</em>
 * the fencing token.
 *
 * <p>
 * A fenced write is a no-op, not an exception. The reaper has already decided
 * this run is dead and {@link #finishRun} logs that its result was discarded;
 * failing every document of a doomed crawl would only add noise to a run whose
 * outcome is thrown away anyway.
 *
 * <p>
 * <b>What the fence does not cover.</b> A document the superseded run is the
 * first ever to see has no row to own, so its insert still lands. That is the
 * benign direction — it adds a document rather than deleting or hiding one, and
 * the owning run's {@link #tombstoneMissing} reconciles it away over the
 * following runs.
 */
public interface IIngestionStateStore extends IngestionWorkQueue {

    /**
     * What is known about one document of one source. Absent means never
     * successfully ingested.
     */
    Optional<DocumentState> lookup(String sourceId, String documentId);

    /**
     * Records that a document was fetched, embedded and stored successfully.
     *
     * <p>
     * Call this <em>after</em> the vectors are in the embedding store, never before
     * or while deciding — see the interface Javadoc. Also counts as seeing the
     * document: the miss counter resets and any tombstone is lifted.
     *
     * <p>
     * Fenced on {@code runId}: ignored when the run no longer owns the source. That
     * is what stops a reaped worker lifting a tombstone whose vectors are already
     * deleted.
     *
     * @param contentHash
     *            hash of the converted content, from {@link ContentHashes}
     * @param etag
     *            the source's ETag, for a conditional fetch next run; may be null
     * @param lastModified
     *            the source's Last-Modified, same purpose; may be null
     */
    default void recordIngested(String sourceId, String documentId, String contentHash,
                                String etag, String lastModified, String runId) {
        recordIngested(sourceId, documentId, contentHash, etag, lastModified, runId, null);
    }

    /**
     * {@link #recordIngested(String, String, String, String, String, String)}, also
     * recording what the chunks were written with as citation metadata — see
     * {@link #recordCitation}.
     *
     * @param citationHash
     *            from {@link ContentHashes#citation}; null when not known
     */
    void recordIngested(String sourceId, String documentId, String contentHash,
                        String etag, String lastModified, String runId, String citationHash);

    /**
     * Records the citation metadata — title and URL — a document's chunks now
     * carry, after a metadata-only update of those chunks.
     *
     * <p>
     * A document renamed at its source keeps its bytes, so its change key does not
     * move and it is not embedded again; its chunks kept the old title as their
     * citation. The pipeline compares this value with what the source reports now
     * and, when they differ, rewrites the chunks' metadata in place. Only this
     * field changes: not the content hash, the validators, the miss counter or the
     * tombstone.
     *
     * <p>
     * Fenced on {@code runId}, and ignored for a document with no row, like
     * {@link #recordSeen}.
     */
    void recordCitation(String sourceId, String documentId, String runId, String citationHash);

    /**
     * Records that a document still exists and has not changed, so it keeps its
     * hash but is not treated as missing. Resets the miss counter and lifts any
     * tombstone.
     *
     * <p>
     * Fenced on {@code runId}, and ignored for a document with no row — both are
     * no-ops.
     */
    void recordSeen(String sourceId, String documentId, String runId);

    /**
     * {@link #recordSeen}, for a document whose body was downloaded again and
     * turned out unchanged — and so also replaces its stored validators with the
     * ones this response carried.
     *
     * <p>
     * Without it the ETag and Last-Modified of the first ingest were kept for ever.
     * A server that rotates its ETag without changing the text (a build id in the
     * validator, markup outside the main content) answered every later conditional
     * request with a full 200, because the validator sent back was one it no longer
     * recognised — so an unchanged page never cost a 304 again. A response without
     * validators clears them: sending back what the server stopped issuing buys
     * nothing.
     *
     * <p>
     * Fenced on {@code runId} and ignored for a document with no row, exactly like
     * {@link #recordSeen}. The validators are written only while the row still has
     * a content hash, checked in the same write: {@link #invalidateContent} is not
     * fenced, and a run that read the row before it must not restore validators —
     * the next conditional request would come back 304 for a document whose chunks
     * are gone. The sighting itself is recorded either way.
     */
    void recordSeen(String sourceId, String documentId, String runId, String etag, String lastModified);

    /**
     * Records that this run could not find out whether a document still exists —
     * the server refused, failed, or asked us to come back later.
     *
     * <p>
     * Neither a sighting nor a miss. The document keeps its miss counter and its
     * hash, but this run no longer counts against it, so a page behind a 503, a 429
     * or a WAF is not deleted for being unreachable. Without this, the same tail
     * pages of a rate-limited site are tombstoned after
     * {@code tombstoneAfterMissedRuns} runs while every run reports success.
     *
     * <p>
     * Fenced on {@code runId}. Stamping the run marker is exactly how a document
     * escapes the owning run's miss count, so a stale worker allowed to stamp it
     * would hand a page the owning run had just seen back to
     * {@link #tombstoneMissing}.
     */
    void recordUnreachable(String sourceId, String documentId, String runId);

    /**
     * Increments the miss counter for every live document this run did not see, and
     * tombstones those that have now been missed {@code missedRunsThreshold} times
     * in a row.
     *
     * <p>
     * Only call this for a run that completed — a failed or aborted run saw an
     * arbitrary subset of the source and would tombstone the remainder.
     *
     * <p>
     * Fenced on {@code runId}: a superseded run tombstones nothing and is handed
     * back an empty list, so it deletes no vectors.
     *
     * @return the documents tombstoned by this call, whose vectors the caller is
     *         then responsible for removing
     */
    default List<DocumentState> tombstoneMissing(String sourceId, String runId, int missedRunsThreshold) {
        List<DocumentState> missing = bumpAndFindMissing(sourceId, runId, missedRunsThreshold);
        markTombstoned(sourceId, runId, missing.stream().map(DocumentState::documentId).toList());
        // Restamped, because bumpAndFindMissing reports its candidates BEFORE they
        // are marked and DocumentState is immutable -- so the list still says
        // tombstoned=false although marking has just succeeded. A caller that
        // believed it would re-report the same documents on the next run.
        return missing.stream().map(DocumentState::asTombstoned).toList();
    }

    /**
     * Counts this run's misses and returns the documents that have now been missed
     * often enough to be considered gone — <em>without</em> tombstoning them.
     *
     * <p>
     * Split from the marking so a caller can remove the vectors first. Marking
     * first is durable in the wrong order: a crash, or a store that refuses the
     * delete, leaves a document flagged as gone while its chunks stay retrievable,
     * and a tombstoned document is never reported again — so nothing would ever
     * remove them.
     */
    List<DocumentState> bumpAndFindMissing(String sourceId, String runId, int missedRunsThreshold);

    /**
     * Marks documents gone, after their vectors have actually been removed. Safe to
     * call with an empty list, and safe to repeat.
     *
     * <p>
     * Fenced on {@code runId}, the run or maintenance claim that removed the
     * vectors: a document a later run has taken over is left alone, or a worker
     * delayed between the removal and this write would retire a document that run
     * has published again.
     */
    void markTombstoned(String sourceId, String runId, List<String> documentIds);

    /** How many entries {@link #chunkRuns} can hold per document. */
    int MAX_CHUNK_RUNS = 50;

    /**
     * What {@link #recordIngested} keeps of the list, the newest entries. The rest
     * of {@link #MAX_CHUNK_RUNS} is for runs that publish the document but cannot
     * finish it, because the store does not delete what they replace.
     */
    int KEPT_CHUNK_RUNS = MAX_CHUNK_RUNS / 2;

    /**
     * The runs that may have written chunks of one document, for a delete that must
     * not match the chunks of a run that takes over while it is under way.
     *
     * <p>
     * Complete when it is present: {@link #recordIngested} vouches for the list,
     * once every other run's chunks have been removed, and {@link #startPublishing}
     * adds a run before it writes. Empty when nothing vouches for the list: the
     * document was last ingested before the list was kept (or by a node of such a
     * release), was never ingested, its content was {@linkplain #invalidateContent
     * forgotten}, which can mean another store, or more than
     * {@link #MAX_CHUNK_RUNS} entries were needed.
     */
    Optional<Set<String>> chunkRuns(String sourceId, String documentId);

    /**
     * Forgets what a document was last embedded as, like
     * {@link #recordContentVersion} with {@code null}s, and adds {@code runId} to
     * its {@link #chunkRuns}. Written right before the run publishes the document's
     * new chunks. Fenced on {@code runId}, and ignored for a document with no row.
     *
     * <p>
     * Added to a list nothing vouches for too: this run may write its chunks after
     * a later one has recorded the document, and is then in the list that run
     * vouches for. A full list stops counting.
     */
    void startPublishing(String sourceId, String documentId, String runId);

    /**
     * One removal a source still owes; see {@link #oweRemovals}.
     */
    record OwedRemoval(Kind kind, String id) {

        /** What {@code id} names. */
        public enum Kind {
            /**
             * A document reported deleted whose older queued work could not be withdrawn:
             * that work must not run, and the document is still to be removed.
             */
            DOCUMENT,
            /** A run that is over, whose chunks could not be removed. */
            RUN
        }

        public static OwedRemoval document(String documentId) {
            return new OwedRemoval(Kind.DOCUMENT, documentId);
        }

        public static OwedRemoval run(String runId) {
            return new OwedRemoval(Kind.RUN, runId);
        }
    }

    /** The most removals one source can owe at a time. */
    int MAX_OWED_REMOVALS = 1_000;

    /**
     * Records removals the source's next run has to finish before it processes any
     * queued work.
     *
     * <p>
     * Most removals that fail need no record of their own: a queued deletion
     * ({@link IngestionWorkQueue#DELETE_TOKEN}) is one, and is retried. This is for
     * what cannot be queued: a document whose row could not be written, which is
     * the row its queued work lives on, and the chunks of a run, which belong to no
     * document. So it is kept apart from the document rows, with the source, and
     * goes with {@link #purgeSource} and {@link #purgeSourceGeneration}.
     *
     * @param runId
     *            the fence: nothing is recorded unless this run owns the source;
     *            {@code null} records without one, for a
     *            {@link OwedRemoval.Kind#RUN} only, whose chunks nobody else writes
     * @return whether everything is recorded; false when the run no longer owns the
     *         source, or the source would owe more than {@link #MAX_OWED_REMOVALS}
     */
    boolean oweRemovals(String sourceId, String runId, List<OwedRemoval> removals);

    /**
     * A document's removal is only as current as the run that reported it, so it is
     * never recorded without that run's fence.
     */
    static void requireFenceFor(String runId, List<OwedRemoval> removals) {
        if (runId == null && removals.stream().anyMatch(removal -> removal.kind() != OwedRemoval.Kind.RUN)) {
            throw new IllegalArgumentException("A document's owed removal needs the run that reported it");
        }
    }

    /** What {@link #oweRemovals} recorded and nothing has settled yet. */
    List<OwedRemoval> owedRemovals(String sourceId);

    /**
     * Drops owed removals that are done, or that a newer report of the document
     * overtook. Fenced on {@code runId}; safe to repeat.
     */
    void settleOwedRemovals(String sourceId, String runId, List<OwedRemoval> removals);

    /**
     * Replaces what one document was last embedded as — its content hash and its
     * validators — and nothing else: not the timestamps, the miss counter or the
     * tombstone. {@code null}s make the next run embed the document again, whatever
     * it then offers.
     *
     * <p>
     * For a document whose vectors are about to be removed. Written before the
     * removal, so a removal that succeeds and a {@link #markTombstoned} that then
     * fails cannot leave a live row whose hash still vouches for vectors that are
     * gone: the document's old text coming back would be reported "unchanged" and
     * never embedded again.
     *
     * <p>
     * Fenced on {@code runId}, and ignored for a document with no row — both are
     * no-ops, like {@link #recordUnreachable}.
     */
    void recordContentVersion(String sourceId, String documentId, String runId, String contentHash, String etag,
                              String lastModified);

    /**
     * Forgets what every document of a source was last embedded as — its content
     * hash and its validators — so the next run embeds each one again. Nothing else
     * changes: not ownership, not the miss counter, not the tombstone.
     *
     * <p>
     * Also forgets the source's {@linkplain #cursors cursors}. "Embeds each one
     * again" only holds for a run that lists every document: a run resuming a
     * change feed would re-embed only what changed since its cursor, and the rest
     * would stay missing from a store that no longer has them.
     *
     * <p>
     * For a source whose rows may describe vectors that are not in the store the
     * knowledge base now addresses, when {@link #purgeSource} cannot be used
     * because another run holds the source. Deliberately not fenced, like
     * {@link #markTombstoned}: the rows belong to that run. And not a tombstone,
     * which would stop the owning run from ever removing vectors it did write,
     * should the page later disappear.
     */
    void invalidateContent(String sourceId);

    /**
     * The fingerprint of the vector store this source's document state was written
     * against, as last recorded by {@link #recordStoreFingerprint}.
     *
     * <p>
     * Content hashes say what a document was embedded as; they cannot say
     * <em>where</em>. An in-memory store is gone after a restart, and a knowledge
     * base whose embedding configuration changes gets a fresh one, while the hashes
     * survive both — so every document read as "unchanged" over an empty store and
     * nothing re-embedded it. A run compares this value with the store it is about
     * to write to and, on any difference, re-embeds everything.
     *
     * <p>
     * An opaque string: the caller composes it (today the store's epoch; an
     * embedding-model component is planned) and the store only keeps it. Empty for
     * a source that has never recorded one — including every source whose state
     * predates this method, which the caller treats as unknown.
     */
    Optional<String> storeFingerprint(String sourceId);

    /**
     * Records the fingerprint this source's state is now written against. Call it
     * only after {@link #invalidateContent} has made every existing row re-embed,
     * so that a crash between the two leaves rows that re-embed rather than a
     * fingerprint that vouches for vectors that are not there.
     *
     * <p>
     * Not fenced: it is written right after a run claims the source, by that run.
     * Removed by {@link #purgeSource}.
     */
    void recordStoreFingerprint(String sourceId, String fingerprint);

    /**
     * The longest cursor a store keeps. A provider continuation link is a few
     * hundred characters; anything near this is a connector bug, and refusing it
     * costs one full listing rather than an unbounded row.
     */
    int MAX_CURSOR_LENGTH = 8 * 1024;

    /**
     * The cursors stored for a source, one per partition, in no particular order.
     * Empty for a source whose connector keeps none, and after
     * {@link #clearCursors}.
     */
    List<PartitionCursor> cursors(String sourceId);

    /**
     * Stores the cursor a partition's discovery should resume from, replacing the
     * previous one in a single write.
     *
     * <p>
     * <b>Fenced on {@code runId}, the insert included.</b> A cursor says "every
     * change before this point is in the knowledge base". A reaped worker whose
     * document writes the fence already discarded would otherwise move it past work
     * nobody recorded, and the provider's change feed never reports those changes
     * again — they are lost until the next full listing. Unlike a document row,
     * there is no benign direction here, so the very first write for a partition is
     * fenced too.
     *
     * @param listingStartedAt
     *            when the listing this cursor continues began — the start of the
     *            run that first wrote a cursor for the partition after it had none.
     *            What {@code fullResyncEveryDays} is measured from
     * @return whether it was stored: false when the run no longer owns the source,
     *         or the cursor is longer than {@link #MAX_CURSOR_LENGTH}
     */
    boolean saveCursor(String sourceId, String partitionId, String cursor, Instant listingStartedAt, String runId);

    /**
     * Forgets one partition's cursor, so its next discovery lists in full. Not
     * fenced: forgetting is the safe direction, and it is used for partitions the
     * source no longer lists and for cursors the provider declared invalid.
     */
    void clearCursor(String sourceId, String partitionId);

    /**
     * {@link #clearCursor} for a run: fenced on {@code runId} as
     * {@link #saveCursor} is, so a run reaped meanwhile cannot drop what its
     * successor checkpointed.
     *
     * @return whether the run still owned the source
     */
    boolean clearCursorOwnedBy(String sourceId, String partitionId, String runId);

    /**
     * Forgets every cursor of a source — an operator reset, or anything that makes
     * the stored document state untrustworthy. Not fenced, like
     * {@link #clearCursor}. {@link #invalidateContent} and {@link #purgeSource}
     * clear the cursors themselves.
     */
    void clearCursors(String sourceId);

    /**
     * Forgets every cursor of a source, fenced on {@code runId} as
     * {@link #saveCursor} is: only while that run still owns the source. A run that
     * resets the cursors after a failed removal checks its ownership first, but a
     * reap between that check and the clear would otherwise discard the progress
     * its successor checkpointed meanwhile.
     *
     * @return whether the run still owned the source, so the cursors (if any) are
     *         gone; false when it did not, and nothing was cleared
     */
    boolean clearCursorsOwnedBy(String sourceId, String runId);

    /**
     * What a source has spent on embedding in one calendar month (UTC), in USD.
     * Zero for a month with no spend.
     */
    double monthlySpend(String sourceId, YearMonth month);

    /**
     * Adds to a source's spend for a month, in one atomic increment, so two
     * instances embedding for one source never lose each other's cost.
     *
     * <p>
     * Not fenced: the money was spent whichever run spent it. And kept apart from
     * everything {@link #purgeSource} removes, so purging a source and re-ingesting
     * it does not reset its monthly ceiling — a purge followed by a full backfill
     * is exactly the spend the ceiling exists for.
     */
    void addSpend(String sourceId, YearMonth month, double usd);

    /**
     * {@link #recordStoreFingerprint} for a record another claim guards: written
     * only while {@code claimId} still holds the claim on {@code claimSourceId} (a
     * knowledge base's re-embed claim, for the record it marks as being rebuilt).
     * PostgreSQL makes the claim part of the write itself, so a claim reaped and
     * taken over cannot land a stale mark; MongoDB cannot condition a write on a
     * row of another collection and reads the claim immediately before the write.
     *
     * @return {@code true} when written; {@code false} when the claim is no longer
     *         held, with nothing written
     */
    boolean recordStoreFingerprintUnderClaim(String sourceId, String fingerprint, String claimSourceId, String claimId);

    /**
     * The generation of this source's ingestion state and the vector destination it
     * was written against, as last recorded by {@link #recordStateGeneration}.
     *
     * <p>
     * A generation is the lifetime of one body of document state: it starts when a
     * run finds no state it can trust for the destination it writes to, and ends
     * when that state is purged. An owed removal remembers the generation whose
     * vectors it is to remove ({@link PendingCleanup#stateGeneration()}), so that
     * its retry purges that state and never the state of a later run — a source
     * re-added and run since, at the same location or another one (#1179).
     *
     * <p>
     * Empty for a source whose state predates generations, or that has none.
     * Removed by {@link #purgeSource} and {@link #purgeSourceGeneration}, with the
     * store fingerprint, which lives in the same per-source record.
     */
    Optional<StateGeneration> stateGeneration(String sourceId);

    /**
     * Records the generation this source's state is now written under. Not fenced,
     * like {@link #recordStoreFingerprint}: written by the run that has just
     * claimed the source, after it has invalidated whatever it could not trust.
     */
    void recordStateGeneration(String sourceId, StateGeneration generation);

    /**
     * Records the generation this source's state is now written under, only while
     * {@code runId} still holds the source's claim — one conditional write in the
     * store, ordered against the reaper and against a replacement run's claim.
     * Without the fence a run reaped after its claim check could overwrite the
     * generation a replacement run recorded, and the owed removal that remembers
     * the replacement's generation would then purge the wrong state.
     *
     * @return {@code true} when the generation was written; {@code false} when the
     *         claim is no longer held (nothing is written)
     */
    boolean recordStateGeneration(String sourceId, StateGeneration generation, String runId);

    /**
     * Forgets a source's state — documents, runs and its per-source record — but
     * only the state of one generation, and only while a claim is still held.
     *
     * <p>
     * For an owed removal that has just removed the vectors one generation of state
     * vouched for. Purging by the source key alone, as {@link #purgeSource} does,
     * took the state of a source re-added and run since — its document tracking and
     * history — and left that run's vectors in place, so documents later gone from
     * the source were never removed again.
     *
     * <p>
     * What is removed, and in this order so that a crash part-way leaves state that
     * re-embeds rather than state that vouches for vectors that are gone:
     * <ol>
     * <li>the document rows the claim owns — fenced like every document write: a
     * row a newer claim took over, or a row reaping released, is not one of
     * them;</li>
     * <li>the runs claimed before {@code claimId}, never the claim itself or a
     * later one (the claim is released by its caller, which keeps the claim
     * sequence counting on);</li>
     * <li>last, the per-source record — fingerprint and generation — conditional on
     * the generation still being {@code expectedGeneration}.</li>
     * </ol>
     *
     * @param expectedGeneration
     *            the generation the caller's vectors belonged to; {@code null}
     *            means "state with no generation recorded" — state written before
     *            generations existed — and matches only a source whose record
     *            carries none
     * @param claimId
     *            the maintenance claim the caller holds on the source
     * @return {@link PurgeOutcome#PURGED}; {@link PurgeOutcome#NOT_CURRENT} when
     *         the source's state belongs to another generation, which is left
     *         exactly as it is; {@link PurgeOutcome#CLAIM_LOST} when
     *         {@code claimId} is no longer the source's running claim, in which
     *         case nothing at all is removed (or, on MongoDB, which cannot make the
     *         statements one transaction, nothing a newer claim owns: the
     *         per-source record is deleted under an ownership token that every
     *         write to it and every claim sets, and a record a newer run touched
     *         meanwhile is kept and answered {@code CLAIM_LOST} as well)
     */
    PurgeOutcome purgeSourceGeneration(String sourceId, String expectedGeneration, String claimId);

    /** What {@link #purgeSourceGeneration} did. */
    enum PurgeOutcome {
        /** The generation's state is gone. */
        PURGED,
        /** The source's state is of another generation; nothing was removed. */
        NOT_CURRENT,
        /** The caller's claim was reaped or replaced; nothing was purged. */
        CLAIM_LOST
    }

    /**
     * One generation of a source's state.
     *
     * @param generation
     *            opaque token, unique per generation
     * @param destination
     *            where the generation's vectors are — the digest of
     *            {@code IngestionPipeline.destinationOf}; {@code null} when it
     *            could not be told
     */
    record StateGeneration(String generation, String destination) {
    }

    /**
     * What a source's configured scope resolved to, as last recorded by
     * {@link #recordResolvedScope} — for a Google Drive source, the folder id each
     * configured path was resolved to. Later runs read the recorded id rather than
     * resolving the path again, so a renamed folder stays in scope.
     * <p>
     * An opaque string the connector composes and reads back; empty for a source
     * that has never recorded one. Kept in state, never in the versioned
     * knowledge-base configuration, which a run must not write.
     */
    Optional<String> resolvedScope(String sourceId);

    /**
     * Records what the scope resolved to. Not fenced, like
     * {@link #recordStoreFingerprint}: written by the run that holds the source.
     * Removed by {@link #purgeSource}.
     */
    void recordResolvedScope(String sourceId, String resolvedScope);

    /**
     * The signature of the scope the last completed reconciliation of this source
     * applied, as recorded by {@link #recordScopeSignature}. A run whose scope has
     * a different signature removes the documents its complete listing did not see
     * at once, rather than after {@code tombstoneAfterMissedRuns} runs: a folder
     * taken out of the scope is a configuration change, not an outage. Empty for a
     * source that has never recorded one.
     */
    Optional<String> scopeSignature(String sourceId);

    /**
     * Records the scope signature a completed reconciliation applied. Not fenced;
     * removed by {@link #purgeSource}.
     */
    void recordScopeSignature(String sourceId, String signature);

    /**
     * Records the fingerprint this source holds, like
     * {@link #recordStoreFingerprint}, only when nothing is recorded for the key:
     * one conditional write, so a record another writer stored between a read and
     * this call is never replaced.
     *
     * @return {@code true} if the fingerprint was recorded, {@code false} if a
     *         record already exists (left as it is)
     */
    boolean recordStoreFingerprintIfAbsent(String sourceId, String fingerprint);

    /**
     * The change-feed cursor the connector last committed for this source — opaque,
     * composed and read by the connector alone (for Google Drive, the
     * {@code changes.list} page token with what it was taken for). Empty for a
     * source that never recorded one, and after {@link #purgeSource}.
     */
    Optional<String> changeCursor(String sourceId);

    /**
     * Moves the cursor from {@code expected} to {@code cursor}, and only from
     * there: a compare-and-set, so a run that was reaped and wakes up later cannot
     * move the cursor of the run that replaced it — backwards, losing nothing but
     * work, or past changes it never queued.
     *
     * <p>
     * The caller must have made durable everything the feed reported up to
     * {@code cursor} before calling this: the cursor is the promise that nothing
     * before it needs reading again.
     *
     * @param expected
     *            the cursor the caller read, or null when none was stored
     * @param cursor
     *            the new cursor; null clears it
     * @return whether the cursor was moved; false when another writer moved it
     *         first
     */
    boolean recordChangeCursor(String sourceId, String expected, String cursor);

    /**
     * Documents of a source recorded under a folder: rows whose folder chain holds
     * {@code folderId}, with vectors (not tombstoned) or with work still to do. For
     * a folder a change feed reports moved, trashed or removed — Drive does not
     * report the files below it — so the connector can decide each one.
     *
     * @param afterDocumentId
     *            paging: only documents whose id sorts after this one; null for the
     *            first page
     * @return at most {@code limit} documents, ordered by id
     */
    List<FolderMember> documentsUnderFolder(String sourceId, String folderId, String afterDocumentId, int limit);

    /**
     * Records the folder chain a listing found an unchanged document under, when it
     * differs from the stored one. Fenced on {@code runId}.
     */
    void recordFolderChain(String sourceId, String documentId, String runId, String folderChain);

    /**
     * A document under a folder, the chain recorded for it, and whether the work it
     * has queued is a deletion.
     */
    record FolderMember(String documentId, String folderChain, boolean deletionPending) {

        public FolderMember(String documentId, String folderChain) {
            this(documentId, folderChain, false);
        }
    }

    /** Every document known for a source, tombstoned ones included. */
    List<DocumentState> listDocuments(String sourceId, int limit);

    /**
     * How many of a source's documents still hold anything
     * ({@link DocumentState#holdsAnything}), counted no further than {@code limit}.
     * Tombstoned rows with nothing queued are not counted and do not use up the
     * limit.
     */
    long countHeldDocuments(String sourceId, int limit);

    /** The id of the row the orphan sweep waits on; it is not a document. */
    String SWEEP_MARKER = "eddi:orphan-sweep";

    /**
     * Forgets a source entirely — documents, runs, its
     * {@linkplain #storeFingerprint store fingerprint} and its {@linkplain #cursors
     * cursors}. Used when the source is deleted or a full re-ingest is requested;
     * the caller purges the vectors separately.
     */
    void purgeSource(String sourceId);

    /**
     * Opens a run and returns its id. A source may have only one run in flight:
     * this returns empty when one is already active, which is what stops an
     * impatient operator clicking "run now" five times from starting five
     * concurrent crawls into one knowledge base.
     *
     * <p>
     * A successful claim also takes ownership of the source's existing document
     * rows — the fence described in the interface Javadoc. That costs one bulk
     * update per run, proportional to the documents the source already holds; it
     * buys a fence the caller can enforce with the {@code runId} it already has,
     * which is the only shape both backends can apply in the same statement as the
     * document write.
     *
     * @param staleAfter
     *            when this run counts as abandoned if it is still {@code RUNNING} —
     *            set at the claim, from the time budget the run was started under,
     *            and moved only by its holder ({@link #renewRun}).
     *            {@link #reapStaleRuns} judges the run by this and nothing else, so
     *            lowering the source's budget while it runs cannot have it reaped,
     *            and its worker fenced, while it is still working. {@code null}
     *            leaves the run to the start-time rule, as for runs claimed before
     *            deadlines were recorded.
     */
    Optional<String> startRun(String sourceId, Instant staleAfter);

    /**
     * A claim with no recorded deadline — see {@link #startRun(String, Instant)}.
     */
    default Optional<String> startRun(String sourceId) {
        return startRun(sourceId, null);
    }

    /**
     * Moves the deadline of a claim its holder is still working under — the
     * heartbeat of a maintenance claim whose work (a removal from the vector store)
     * can outlast the deadline it was claimed with (#1179).
     *
     * <p>
     * One conditional write, on the claim's own row and only while it is still
     * {@code RUNNING}: {@link #reapStaleRuns} fails the row in one conditional
     * write too, so the database orders the two. Either the renewal lands first —
     * the deadline has moved and the reaper no longer matches the row — or the
     * reaper does, and the renewal matches nothing. A claim that was reaped, closed
     * or purged is never revived.
     *
     * <p>
     * The deadline only moves forward: the store keeps the later of the stored and
     * the proposed one, in that same write, so a heartbeat that computed its
     * deadline earlier and stalled before writing it cannot shorten what a
     * confirmation stored in between.
     *
     * @param staleAfter
     *            the new deadline, as {@link #startRun(String, Instant)} takes it
     * @return whether {@code runId} is still the source's running claim, with that
     *         deadline or a later one; false once it is not, which the holder must
     *         treat as having lost it
     */
    boolean renewRun(String sourceId, String runId, Instant staleAfter);

    /** Closes a run with its outcome and counters. */
    void finishRun(IngestionRun run);

    /**
     * Writes a run's counters so far onto its row while it is still
     * {@code RUNNING}, so the run history shows progress instead of a row of zeroes
     * until the run ends.
     *
     * <p>
     * Only the counters and the trigger are written, and only while the row is
     * still {@code RUNNING}: a progress write that loses the race with
     * {@link #finishRun} or with the reaper matches nothing, and never reopens or
     * overwrites a closed run. Best effort — a caller treats a failure here as a
     * missed update, never as a reason to stop the run.
     */
    void reportProgress(IngestionRun progress);

    /** The run currently in flight for a source, if any. */
    Optional<IngestionRun> activeRun(String sourceId);

    /**
     * Most recent runs first — the runs, not the maintenance claims.
     *
     * <p>
     * A claim closed as {@link IngestionRun.Status#MAINTENANCE} (deleting a file
     * takes the run slot so no run can race it) is left out. It used to be closed
     * as a {@code COMPLETED} run with zeroes in every counter, so after deleting
     * one file the source's "last run" read as a successful run that saw nothing —
     * and the real last run, with its errors, was pushed down the list.
     */
    List<IngestionRun> listRuns(String sourceId, int limit);

    /**
     * Fails a run of <em>this source</em> left {@code RUNNING} by a process that
     * died, so a crash does not block the source forever. Called before claiming a
     * new run.
     *
     * <p>
     * Scoped to the source on purpose. The staleness threshold is derived from the
     * source's own time budget, so a store-wide sweep let a source with the default
     * 10-minute budget reap the live run of a source configured for hours — and a
     * reaped run is one whose source immediately accepts a second, concurrent
     * crawl.
     *
     * <p>
     * When it reaps anything it also releases ownership of the source's document
     * rows, so the worker it just declared dead is fenced immediately rather than
     * only once a replacement run claims the source.
     *
     * <p>
     * A run claimed with a deadline is reaped once that deadline has passed, and
     * {@code startedBefore} does not apply to it: it is computed from the source's
     * <em>current</em> settings, and a budget lowered mid-run would otherwise
     * declare the live run dead. {@code startedBefore} decides only for runs with
     * no recorded deadline — those claimed before deadlines were recorded.
     *
     * @return how many runs were reaped
     */
    int reapStaleRuns(String sourceId, Instant startedBefore);

    /**
     * Records a removed source whose content could not be taken out of its
     * knowledge base, so a later update, run or restart can try again (#1179).
     *
     * <p>
     * Kept apart from the source's own state on purpose: {@link #purgeSource}
     * forgets that state on paths that remove no vectors, and a record cleared
     * there would be cleared without the content having gone. Only
     * {@link #clearPendingCleanup} removes it. Recording the same
     * {@link PendingCleanup#cleanupKey()} again replaces the earlier record with a
     * new one — a new {@link PendingCleanup#recordId()}, which late writes of a
     * retry of the earlier one no longer match. A null
     * {@link PendingCleanup#erasureToken()} keeps the token already stored.
     */
    void recordPendingCleanup(PendingCleanup cleanup);

    /** The cleanups still owed for one knowledge base, oldest first. */
    List<PendingCleanup> pendingCleanups(String ragConfigId);

    /**
     * Cleanups still owed for any knowledge base, at most {@code limit} (none for a
     * limit of zero or less) — for the sweep that retries those whose knowledge
     * base was deleted and so sees no later update or run.
     *
     * <p>
     * Least recently attempted first: never attempted before any attempted one,
     * then by {@link PendingCleanup#lastAttemptAt()}, then by
     * {@link PendingCleanup#recordedAt()} and the key. A retry that does not settle
     * a record notes the attempt ({@link #notePendingCleanupAttempt}), which moves
     * it behind the others — so a bounded sweep cannot keep selecting the same
     * refused records while later ones are never tried.
     */
    List<PendingCleanup> listPendingCleanups(int limit);

    /**
     * The ids of every knowledge base with a cleanup whose key starts with
     * {@code cleanupKeyPrefix} ({@link PendingCleanup#WHOLE_KNOWLEDGE_BASE} or
     * {@link PendingCleanup#BY_HAND}), each once and in no particular order. Not
     * limited: who asks has to name all of them, and the records of sources must
     * not push one out of a bounded listing.
     */
    List<String> knowledgeBasesOwed(String cleanupKeyPrefix);

    /**
     * Links every cleanup on record for {@code ragConfigId} to the erasure of one
     * person, so that a repeated erasure still finds what it owes once the
     * knowledge base names nobody. The link lives on the record: it is gone when
     * the record is cleared, and recording the cleanup again under its key keeps
     * it. For records written without a {@link PendingCleanup#erasureToken()}; one
     * written with it needs no link.
     *
     * @param erasureToken
     *            the person's keyed one-way token, never their id
     */
    void linkPendingCleanupsToErasure(String ragConfigId, String erasureToken);

    /**
     * The ids of the knowledge bases with a cleanup linked to {@code erasureToken}
     * (recorded with it, or {@link #linkPendingCleanupsToErasure}), each once and
     * in no particular order. A cleanup recorded without a link is not found here.
     */
    List<String> knowledgeBasesOwedToErasure(String erasureToken);

    /**
     * The ids of the knowledge bases with a cleanup of one source that carries no
     * {@link PendingCleanup#erasureToken()}, each once and in no particular order.
     * Those of a knowledge base as a whole are {@link #knowledgeBasesOwed}'s.
     */
    List<String> knowledgeBasesOwedWithoutLink();

    /** The owed cleanup recorded under this key, if there is one. */
    Optional<PendingCleanup> pendingCleanup(String cleanupKey);

    /**
     * Notes a retry of {@code cleanup} that did not settle it: one more attempt, at
     * {@code at}. Also writes the record's minimal form (its
     * {@link PendingCleanup#knowledgeBase()} and {@link PendingCleanup#source()}),
     * and its {@link PendingCleanup#destination()} where none was pinned yet —
     * never over a pinned one.
     *
     * <p>
     * Only ever these fields. Two retries can run over one record, and the one that
     * read it before the other acknowledged the vectors' removal must not write
     * {@link PendingCleanup#vectorsRemoved()} back to false: only
     * {@link #markPendingCleanupVectorsRemoved} writes it, and only to true.
     *
     * <p>
     * Scoped to the record's identity — its key <em>and</em> its
     * {@link PendingCleanup#recordId()} — and never records one again: a late retry
     * of a record that was settled, or replaced by a new removal under the same
     * key, changes nothing.
     *
     * @return whether that record was still there
     */
    boolean notePendingCleanupAttempt(PendingCleanup cleanup, Instant at);

    /**
     * Acknowledges that the vectors {@code cleanup} owes are gone. Monotonic: sets
     * {@link PendingCleanup#vectorsRemoved()} and nothing ever clears it. Scoped to
     * the record's identity like {@link #notePendingCleanupAttempt}; also pins the
     * destination where none was pinned yet.
     *
     * @return whether the acknowledgment was recorded: {@code false} when the
     *         record is gone, or still there but with another pinned destination,
     *         in which case it is still owed
     */
    boolean markPendingCleanupVectorsRemoved(PendingCleanup cleanup);

    /**
     * Notes that the content of the source {@code cleanup} is about was forgotten
     * for it. Monotonic, and scoped to the record's identity, like
     * {@link #markPendingCleanupVectorsRemoved}.
     *
     * @return whether that record was still there
     */
    boolean markPendingCleanupContentForgotten(PendingCleanup cleanup);

    /**
     * Forgets an owed cleanup once its content is gone — that record, by key and
     * {@link PendingCleanup#recordId()}: a removal recorded again under the key
     * meanwhile is another record and stays. A missing one is a no-op.
     */
    void clearPendingCleanup(String cleanupKey, String recordId);

    /**
     * A source's content that is still owed a removal.
     *
     * @param cleanupKey
     *            the record's identity, composed by the caller from the source and
     *            where its vectors are, so two locations of one source are two
     *            records
     * @param ragConfigId
     *            the knowledge base the source belonged to
     * @param knowledgeBase
     *            what of the knowledge base configuration says where the vectors
     *            are — only that, never its embedding settings or other sources —
     *            serialized by the caller; opaque to the store
     * @param source
     *            the removed source's identity (id, name, kind), serialized by the
     *            caller — opaque to the store
     * @param recordedAt
     *            when the removal was last refused
     * @param destination
     *            a digest of where the vectors were when the removal was owed, with
     *            global variables expanded — what a retry must still address before
     *            it may delete or acknowledge anything; {@code null} for a record
     *            written before it was pinned
     * @param attempts
     *            how many retries have not settled it
     * @param lastAttemptAt
     *            when the last unsettled retry ran; {@code null} before the first
     * @param vectorsRemoved
     *            the vectors are gone — and with them the state that vouched for
     *            them — and only the uploaded files are still owed; acknowledged
     *            apart, so a file-store failure cannot clear the record with files
     *            left behind. Never goes back to false
     * @param recordId
     *            this record's identity within its key: a removal recorded again
     *            under the key is a new record with a new id, and every write a
     *            retry makes is scoped to the id it read. {@code null} for a record
     *            written before ids were. Opaque to the store: a removal announced
     *            before its update is stored names the version it replaces here
     * @param stateGeneration
     *            the generation of the source's state ({@link #stateGeneration})
     *            when the removal was owed — the state the owed vectors belong to,
     *            and the only state a retry may purge. {@code null} when the source
     *            had state of no recorded generation, or none at all (a record of
     *            files only, written after the state was already purged); see
     *            {@link #purgeSourceGeneration} for what {@code null} matches
     * @param erasureToken
     *            the keyed one-way token of the person whose personal knowledge
     *            base this is, never their id; {@link #NOBODYS} for a knowledge
     *            base that is no person's. {@code null} says the link is missing:
     *            the token could not be derived, nobody owns the knowledge base any
     *            more, or the record was written before the link was kept
     * @param contentForgotten
     *            the source's content was forgotten for this record, which makes
     *            the source embed its documents again: once is enough.
     *            {@code false} for a record written before it was noted. Never goes
     *            back to false
     */
    record PendingCleanup(String cleanupKey, String ragConfigId, String knowledgeBase, String source,
            Instant recordedAt, String destination, int attempts, Instant lastAttemptAt, boolean vectorsRemoved,
            String recordId, String stateGeneration, String erasureToken, boolean contentForgotten) {

        /** {@link #erasureToken} of a knowledge base that is not personal. */
        public static final String NOBODYS = "none";

        /**
         * Key prefix of a removal owed for a knowledge base as a whole — everything
         * that carries its tag, whichever source or upload made it. A source's record
         * starts with the knowledge base's id, so the two never share a prefix.
         */
        public static final String WHOLE_KNOWLEDGE_BASE = "knowledge-base/";

        /** Whether this record owes the removal of a whole knowledge base's vectors. */
        public boolean isWholeKnowledgeBase() {
            return cleanupKey != null && cleanupKey.startsWith(WHOLE_KNOWLEDGE_BASE);
        }

        /**
         * Key prefix of the vectors of a whole knowledge base that only a request may
         * remove: whoever deleted it could not make the server open its store, so no
         * retry without a caller opens it either.
         */
        public static final String BY_HAND = "by-hand/";

        /** Whether this record waits for a permitted caller, never for a retry. */
        public boolean isByHand() {
            return cleanupKey != null && cleanupKey.startsWith(BY_HAND);
        }

        /**
         * Key prefix of what one directly ingested document left in a knowledge base:
         * the chunks that carry the ingestion id between this prefix and the next
         * slash. It names no source.
         */
        public static final String ONE_INGESTION = "ingestion/";

        /**
         * The ingestion whose chunks this record owes; {@code null} for any other
         * record.
         */
        public String ingestionId() {
            if (cleanupKey == null || !cleanupKey.startsWith(ONE_INGESTION)) {
                return null;
            }
            int end = cleanupKey.indexOf('/', ONE_INGESTION.length());
            return end < 0 ? null : cleanupKey.substring(ONE_INGESTION.length(), end);
        }

        /** A record no content was forgotten for yet. */
        public PendingCleanup(String cleanupKey, String ragConfigId, String knowledgeBase, String source, Instant recordedAt,
                String destination, int attempts, Instant lastAttemptAt, boolean vectorsRemoved, String recordId, String stateGeneration,
                String erasureToken) {
            this(cleanupKey, ragConfigId, knowledgeBase, source, recordedAt, destination, attempts, lastAttemptAt, vectorsRemoved,
                    recordId, stateGeneration, erasureToken, false);
        }

        /** A record without an erasure token. */
        public PendingCleanup(String cleanupKey, String ragConfigId, String knowledgeBase, String source, Instant recordedAt,
                String destination, int attempts, Instant lastAttemptAt, boolean vectorsRemoved, String recordId, String stateGeneration) {
            this(cleanupKey, ragConfigId, knowledgeBase, source, recordedAt, destination, attempts, lastAttemptAt, vectorsRemoved,
                    recordId, stateGeneration, null);
        }

        /** A record nothing has retried yet, with no pinned destination. */
        public PendingCleanup(String cleanupKey, String ragConfigId, String knowledgeBase, String source, Instant recordedAt) {
            this(cleanupKey, ragConfigId, knowledgeBase, source, recordedAt, null, 0, null, false, null, null);
        }

        /** A record without an id or a state generation. */
        public PendingCleanup(String cleanupKey, String ragConfigId, String knowledgeBase, String source, Instant recordedAt,
                String destination, int attempts, Instant lastAttemptAt, boolean vectorsRemoved) {
            this(cleanupKey, ragConfigId, knowledgeBase, source, recordedAt, destination, attempts, lastAttemptAt, vectorsRemoved,
                    null, null);
        }

        /** This record after a retry at {@code at} that did not settle it. */
        public PendingCleanup attempted(Instant at) {
            return new PendingCleanup(cleanupKey, ragConfigId, knowledgeBase, source, recordedAt, destination, attempts + 1, at,
                    vectorsRemoved, recordId, stateGeneration, erasureToken, contentForgotten);
        }

        /** This record once its vectors are gone. */
        public PendingCleanup withVectorsRemoved() {
            return new PendingCleanup(cleanupKey, ragConfigId, knowledgeBase, source, recordedAt, destination, attempts,
                    lastAttemptAt, true, recordId, stateGeneration, erasureToken, contentForgotten);
        }

        /** This record with what it owes rewritten: its content and destination. */
        public PendingCleanup rewritten(String knowledgeBase, String source, String destination) {
            return new PendingCleanup(cleanupKey, ragConfigId, knowledgeBase, source, recordedAt, destination, attempts,
                    lastAttemptAt, vectorsRemoved, recordId, stateGeneration, erasureToken, contentForgotten);
        }

        /** Whether {@code other} is this very record: the same key and id. */
        public boolean sameRecord(PendingCleanup other) {
            return other != null && Objects.equals(cleanupKey, other.cleanupKey)
                    && Objects.equals(recordId, other.recordId);
        }
    }

    /**
     * What a previous run knows about a document.
     *
     * @param contentHash
     *            hash of the content as last successfully ingested
     * @param etag
     *            last seen ETag, for a conditional fetch; may be null
     * @param lastModified
     *            last seen Last-Modified header; may be null
     * @param missedRuns
     *            consecutive completed runs that did not see this document
     * @param tombstoned
     *            whether the document is considered gone from the source
     * @param citationHash
     *            what the document's chunks carry as citation metadata, from
     *            {@link ContentHashes#citation}; null on a row written before it
     *            was recorded, which the pipeline adopts rather than treating as a
     *            change
     * @param folderChain
     *            the folder chain the document was last listed under
     *            ({@code /a/b/}), for a source with folders; null otherwise and on
     *            rows written before it was recorded
     * @param workPending
     *            whether the row has work pending or claimed
     * @param deletionPending
     *            whether the row's pending or claimed work is a queued deletion
     *            ({@link IngestionWorkQueue#DELETE_TOKEN}): the document must not
     *            be judged unchanged, or the deletion lands on a file that came
     *            back
     */
    record DocumentState(
            String sourceId,
            String documentId,
            String contentHash,
            String etag,
            String lastModified,
            Instant firstIngestedAt,
            Instant lastIngestedAt,
            String lastRunId,
            int missedRuns,
            boolean tombstoned,
            String citationHash,
            String folderChain,
            boolean workPending,
            boolean deletionPending) {

        /** A row as written before its work state was read with it. */
        public DocumentState(String sourceId, String documentId, String contentHash, String etag,
                String lastModified, Instant firstIngestedAt, Instant lastIngestedAt, String lastRunId,
                int missedRuns, boolean tombstoned, String citationHash, String folderChain) {
            this(sourceId, documentId, contentHash, etag, lastModified, firstIngestedAt, lastIngestedAt,
                    lastRunId, missedRuns, tombstoned, citationHash, folderChain, false, false);
        }

        /**
         * Whether the row still holds anything a removal would touch: vectors, or
         * queued work. A tombstoned row with nothing pending needs no second deletion.
         */
        public boolean holdsAnything() {
            return !tombstoned || workPending;
        }

        /** A row with no citation recorded. */
        public DocumentState(String sourceId, String documentId, String contentHash, String etag,
                String lastModified, Instant firstIngestedAt, Instant lastIngestedAt, String lastRunId,
                int missedRuns, boolean tombstoned) {
            this(sourceId, documentId, contentHash, etag, lastModified, firstIngestedAt, lastIngestedAt,
                    lastRunId, missedRuns, tombstoned, null, null);
        }

        /** A row with no folder chain recorded. */
        public DocumentState(String sourceId, String documentId, String contentHash, String etag,
                String lastModified, Instant firstIngestedAt, Instant lastIngestedAt, String lastRunId,
                int missedRuns, boolean tombstoned, String citationHash) {
            this(sourceId, documentId, contentHash, etag, lastModified, firstIngestedAt, lastIngestedAt,
                    lastRunId, missedRuns, tombstoned, citationHash, null);
        }

        /**
         * Whether this document needs embedding again.
         *
         * <p>
         * True for a tombstoned document even when its content is byte-identical:
         * tombstoning deleted its vectors, so the store no longer holds what the hash
         * says it holds. Comparing hashes alone means a page that 404s for two runs and
         * then comes back unchanged is reported "unchanged" forever and is never
         * retrievable again — silent, permanent loss with nothing in any log.
         */
        public boolean hasChanged(String candidateHash) {
            return tombstoned || contentHash == null || !contentHash.equals(candidateHash);
        }

        /** The same document, reported as gone. */
        public DocumentState asTombstoned() {
            return tombstoned
                    ? this
                    : new DocumentState(sourceId, documentId, contentHash, etag, lastModified,
                            firstIngestedAt, lastIngestedAt, lastRunId, missedRuns, true, citationHash, folderChain,
                            workPending, deletionPending);
        }
    }

    /**
     * Where one partition's discovery resumes.
     *
     * @param partitionId
     *            the connector's {@code Partition.id()}
     * @param cursor
     *            opaque to the store and the pipeline; versioned and read by the
     *            connector
     * @param listingStartedAt
     *            when the listing this cursor continues began — see
     *            {@link #saveCursor}
     * @param updatedAt
     *            when it was last advanced
     */
    record PartitionCursor(String partitionId, String cursor, Instant listingStartedAt, Instant updatedAt) {
    }

    /**
     * One execution of a source's ingestion.
     *
     * @param documentsThrottled
     *            documents left for a later run because the embedding provider
     *            refused calls for its quota; zero on a row written before it was
     *            recorded
     * @param resumeAfter
     *            when the provider said it would take calls again, on a run that
     *            stopped as {@code THROTTLED}, or as {@code BUDGET_EXHAUSTED} after
     *            meeting a throttle too; null otherwise
     * @param changeFeed
     *            what the run did with the source's change feed — a
     *            {@code ChangeFeed.Status} name; null for a source without one and
     *            on rows written before it was recorded
     * @param changesSeen
     *            the change-feed entries the run read
     */
    /**
     * What a run did with media files.
     *
     * @param segments
     *            media segments stored — one per image, whatever its entry count
     * @param companionFailed
     *            segments stored without their companion text under {@code BOTH},
     *            because the companion model could not describe them
     * @param skipped
     *            media files not indexed: over {@code maxMediaBytes}, or of a
     *            modality neither the embedding model nor a companion model reads
     * @param captionsPending
     *            segments stored by their native vector with the caption owed — the
     *            companion model was throttled or failed transiently; the next run
     *            writes it
     * @param nativeEmbeds
     *            native media embeddings requested — paid, and not priced by
     *            {@code costPerThousandSegments}
     * @param captionCalls
     *            companion-model calls made — paid, and not priced by
     *            {@code costPerThousandSegments}
     */
    record MediaCounts(int segments, int companionFailed, int skipped, int captionsPending, int nativeEmbeds,
            int captionCalls) {
        public static final MediaCounts NONE = new MediaCounts(0, 0, 0);

        public MediaCounts(int segments, int companionFailed, int skipped) {
            this(segments, companionFailed, skipped, 0, 0, 0);
        }
    }

    record IngestionRun(
            String runId,
            String sourceId,
            Status status,
            Instant startedAt,
            Instant finishedAt,
            int documentsSeen,
            int documentsIngested,
            int documentsUnchanged,
            int documentsFailed,
            int documentsTombstoned,
            int segmentsStored,
            double costUsd,
            String error,
            int documentsSkipped,
            String stopReason,
            Trigger trigger,
            int documentsThrottled,
            Instant resumeAfter,
            String changeFeed,
            int changesSeen,
            MediaCounts media) {

        public IngestionRun {
            media = media == null ? MediaCounts.NONE : media;
        }

        /** A run as recorded before its media was. */
        public IngestionRun(String runId, String sourceId, Status status, Instant startedAt, Instant finishedAt,
                int documentsSeen, int documentsIngested, int documentsUnchanged, int documentsFailed,
                int documentsTombstoned, int segmentsStored, double costUsd, String error, int documentsSkipped,
                String stopReason, Trigger trigger, int documentsThrottled, Instant resumeAfter, String changeFeed,
                int changesSeen) {
            this(runId, sourceId, status, startedAt, finishedAt, documentsSeen, documentsIngested,
                    documentsUnchanged, documentsFailed, documentsTombstoned, segmentsStored, costUsd, error,
                    documentsSkipped, stopReason, trigger, documentsThrottled, resumeAfter, changeFeed, changesSeen,
                    MediaCounts.NONE);
        }

        /** A run as recorded before its change feed was. */
        public IngestionRun(String runId, String sourceId, Status status, Instant startedAt, Instant finishedAt,
                int documentsSeen, int documentsIngested, int documentsUnchanged, int documentsFailed,
                int documentsTombstoned, int segmentsStored, double costUsd, String error, int documentsSkipped,
                String stopReason, Trigger trigger, int documentsThrottled, Instant resumeAfter) {
            this(runId, sourceId, status, startedAt, finishedAt, documentsSeen, documentsIngested,
                    documentsUnchanged, documentsFailed, documentsTombstoned, segmentsStored, costUsd, error,
                    documentsSkipped, stopReason, trigger, documentsThrottled, resumeAfter, null, 0);
        }

        /** A run as recorded before throttled documents were. */
        public IngestionRun(String runId, String sourceId, Status status, Instant startedAt, Instant finishedAt,
                int documentsSeen, int documentsIngested, int documentsUnchanged, int documentsFailed,
                int documentsTombstoned, int segmentsStored, double costUsd, String error, int documentsSkipped,
                String stopReason, Trigger trigger) {
            this(runId, sourceId, status, startedAt, finishedAt, documentsSeen, documentsIngested,
                    documentsUnchanged, documentsFailed, documentsTombstoned, segmentsStored, costUsd, error,
                    documentsSkipped, stopReason, trigger, 0, null);
        }

        /**
         * A run as recorded before skipped documents, stop reasons and triggers were —
         * and as most callers still build it.
         */
        public IngestionRun(String runId, String sourceId, Status status, Instant startedAt, Instant finishedAt,
                int documentsSeen, int documentsIngested, int documentsUnchanged, int documentsFailed,
                int documentsTombstoned, int segmentsStored, double costUsd, String error) {
            this(runId, sourceId, status, startedAt, finishedAt, documentsSeen, documentsIngested,
                    documentsUnchanged, documentsFailed, documentsTombstoned, segmentsStored, costUsd, error, 0,
                    null, null);
        }

        /**
         * What started a run. Null on a row written before it was recorded, which the
         * Manager shows as unknown rather than guessing.
         */
        public enum Trigger {
            /** "Run now", from the Manager or the REST API. */
            MANUAL,
            /** The source's cron. */
            SCHEDULED,
            /**
             * A continuation: drains the documents an earlier run queued in the work table
             * and lists nothing ({@link RagIngestionSchedules#continuationName}).
             */
            CONTINUATION;

            /** Reads a stored trigger, tolerating one this build does not know. */
            public static Trigger parse(String stored) {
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

        public enum Status {
            RUNNING, COMPLETED, FAILED, CANCELLED,
            /**
             * The run slot was held for something other than a run — a file delete — and
             * has been released. Kept as a row, never shown: the row carries the claim's
             * generation, which the next claim must count past, or the document rows
             * stamped by this claim would outrank the run that follows it and fence it out
             * of every write. {@link IIngestionStateStore#listRuns} skips it.
             */
            MAINTENANCE;

            /**
             * Reads a stored status, tolerating one this build does not know. A row written
             * by a newer build — as {@code MAINTENANCE} was new to the build before it —
             * reads as {@code FAILED} instead of failing the whole run history with an
             * exception during a rolling upgrade or after a rollback.
             */
            public static Status parse(String stored) {
                if (stored == null) {
                    return FAILED;
                }
                try {
                    return valueOf(stored);
                } catch (IllegalArgumentException e) {
                    return FAILED;
                }
            }
        }

        /**
         * A run that completed with no failed documents, as opposed to one that failed,
         * was cancelled or lost pages. Used to decide whether tombstoning is safe.
         */
        public boolean completedCleanly() {
            return status == Status.COMPLETED && documentsFailed == 0;
        }
    }
}
