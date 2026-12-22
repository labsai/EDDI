/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr.erasure;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The durable side of the erasure guarantee — MongoDB
 * ({@code erasuretombstones}, {@code erasurependingremovals},
 * {@code erasuremeta}) or PostgreSQL ({@code erasure_tombstones},
 * {@code erasure_pending_removals}, {@code erasure_meta}).
 * <p>
 * <b>Tombstones</b> record that a user (by a keyed hash, never the id) or a
 * conversation (by its id) was erased, and when. They are written
 * <em>before</em> anything is deleted and kept for
 * {@code eddi.gdpr.tombstone-retention}, so an asynchronous writer that runs
 * late — on any node — can tell that the row it is about to write, or has just
 * written, belongs to erased data.
 * <p>
 * <b>Pending removals</b> are rows a writer wrote, found to be erased and could
 * not remove at once. They stay until the writer removed them; an erasure whose
 * user or conversation still has one reports its step as failed.
 * <p>
 * Every method may throw on a store failure. Callers treat a failure as "not
 * known to be safe": a guarded write is skipped, an erasure step is reported as
 * failed.
 *
 * @see ErasureGuard
 */
public interface IErasureTombstoneStore {

    /** What a tombstone stands for. */
    enum Kind {
        /** A user, keyed by {@link ErasureGuard#userKey}. */
        USER,
        /** A conversation, keyed by its id. */
        CONVERSATION
    }

    /**
     * A row that must still be removed.
     *
     * @param writer
     *            the {@link AsyncErasureWriter#name()} that wrote it
     * @param rowId
     *            the writer's own id of the row
     * @param userKey
     *            the keyed user hash of the row's user, or null
     * @param conversationId
     *            the row's conversation, or null
     */
    record PendingRemoval(String writer, String rowId, String userKey, String conversationId, Instant createdAt) {
    }

    /**
     * Records the tombstones, or moves an existing one's {@code erasedAt} and
     * {@code expiresAt} later (never earlier). Idempotent.
     */
    void putTombstones(Kind kind, Collection<String> keys, Instant erasedAt, Instant expiresAt);

    /**
     * When the tombstone was (last) written, or empty when there is none or it has
     * expired at {@code now}: the later of the {@code erasedAt} the erasing node
     * gave and the database's own clock when it stored the tombstone, so one node
     * with a slow clock cannot move the cut-off back.
     */
    Optional<Instant> erasedAt(Kind kind, String key, Instant now);

    /**
     * Which of {@code keys} have a tombstone of {@code kind} that has not expired
     * at {@code now} — {@link #erasedAt} for many keys at once, for a writer that
     * checks a batch (thousands of conversations) within a short bound. The default
     * asks {@link #erasedAt} once per key; the stores answer with one query per
     * bounded chunk of keys.
     *
     * @return the tombstoned keys among {@code keys}; empty for none or no keys
     */
    default Set<String> erasedKeys(Kind kind, Collection<String> keys, Instant now) {
        Set<String> erased = new LinkedHashSet<>();
        if (keys == null) {
            return erased;
        }
        for (String key : keys) {
            if (key != null && erasedAt(kind, key, now).isPresent()) {
                erased.add(key);
            }
        }
        return erased;
    }

    /** Deletes the tombstones expired at {@code now}; returns how many. */
    long deleteExpiredTombstones(Instant now);

    /**
     * A deployment-wide value of the guarantee — the tombstone salt, the key check
     * value: the stored one, or {@code value} if none is stored yet. An
     * insert-if-absent, so every node adopts the first one written.
     */
    String putMetaIfAbsent(String name, String value);

    /**
     * The stored deployment-wide value {@code name}, or empty when none is stored.
     * A plain read, never a write: a running node re-checks its tombstone key with
     * it, and an insert there would put back a check value an operator has just
     * removed.
     */
    Optional<String> meta(String name);

    /** Records a pending removal; a second record of the same row is a no-op. */
    void addPendingRemoval(PendingRemoval removal);

    /**
     * Pending removals, at most {@code limit}, of {@code writer} (null: every
     * writer): all of them when {@code userKey} and {@code conversationId} are both
     * null, otherwise those whose user key or conversation matches either non-null
     * one.
     * <p>
     * With {@code dueBy} null (an erasure retrying its own removals), every match
     * is returned, oldest first. With {@code dueBy} set (the maintenance pass),
     * only those whose next attempt is due by then, the longest-due first: a
     * removal that failed was {@link #deferPendingRemoval deferred}, so it moves
     * behind the others and a batch of removals that keep failing cannot starve the
     * rest. A {@code limit} of 0 or less returns nothing.
     */
    List<PendingRemoval> pendingRemovals(String writer, String userKey, String conversationId, Instant dueBy, int limit);

    /**
     * Moves the next attempt of a pending removal to {@code notBefore} (see
     * {@link #pendingRemovals}). A removal that no longer exists is ignored.
     */
    void deferPendingRemoval(String writer, String rowId, Instant notBefore);

    /** How many {@link #pendingRemovals} would return without a limit. */
    long countPendingRemovals(String writer, String userKey, String conversationId);

    /** Forgets a pending removal; {@code true} when it existed. */
    boolean removePendingRemoval(String writer, String rowId);
}
