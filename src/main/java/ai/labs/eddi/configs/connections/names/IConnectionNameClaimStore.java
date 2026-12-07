/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import java.time.Duration;
import java.util.Optional;

/**
 * A durable, atomic claim on a connection's {@code (tenant, name)}.
 * <p>
 * Connection documents live in a versioned document store that cannot carry a
 * unique index on a field inside the document, so the name rule used to be a
 * scan of the descriptor index before and after the write. Two replicas each
 * seeing only their own descriptor both passed it. This store is the arbiter
 * instead: one row per {@code (tenant, name)} under a real unique constraint,
 * so exactly one create can hold a name at a time, whatever replica it runs on.
 * <p>
 * Every write is conditional on what the caller observed — the claim token it
 * holds, or the holder value it read — so a caller that lost a race learns it
 * from the return value and never overwrites the winner.
 * <p>
 * The claim is also the arbiter between an archive import that rolls back a
 * connection it created and another import that skipped creating the same name
 * because the connection was already there. The skipping import marks the claim
 * as relied on ({@link #markReliedOn}); the rolling-back one may delete the
 * connection only after withdrawing it ({@link #withdraw}). Both are
 * conditional writes on the one row, and each refuses the other, so exactly one
 * of them wins. Both marks name the connection id they apply to and count only
 * while the claim still holds that id: a takeover by a node that does not know
 * about them leaves them naming a connection the claim no longer holds, which
 * is the same as unset.
 */
public interface IConnectionNameClaimStore {

    /**
     * One claim.
     *
     * @param token
     *            random per claim; what every conditional write is keyed on
     * @param connectionId
     *            the connection that holds the name, or null while the create that
     *            took the claim is still in flight (or crashed before recording it)
     */
    record NameClaim(String tenantId, String name, String token, String connectionId, String reliedOnConnectionId,
            String withdrawingConnectionId) {

        /** A claim with neither mark, as every claim was before they existed. */
        public NameClaim(String tenantId, String name, String token, String connectionId) {
            this(tenantId, name, token, connectionId, null, null);
        }

        /** Whether an import relies on the connection this claim holds. */
        public boolean reliedOn() {
            return connectionId != null && connectionId.equals(reliedOnConnectionId);
        }

        /** Whether an import is rolling back the connection this claim holds. */
        public boolean withdrawing() {
            return connectionId != null && connectionId.equals(withdrawingConnectionId);
        }
    }

    /** What {@link #markReliedOn} found. */
    enum Reliance {
        /** The claim holds the connection, and is now marked as relied on. */
        MARKED,
        /**
         * The claim holds the connection, but the import that created it is rolling it
         * back: it is about to be deleted. Nothing was marked.
         */
        WITHDRAWING,
        /**
         * No claim for the name. Either the connection predates name claims, or a
         * withdrawal has just finished and the connection is gone; the caller tells the
         * two apart by looking the name up again.
         */
        NO_CLAIM,
        /**
         * The claim holds another connection, or none yet. Nothing was marked.
         */
        OTHER_HOLDER
    }

    /**
     * Inserts a claim with no connection id, stamped with the database clock.
     *
     * @return true if this caller now holds the name; false if a claim for it
     *         already exists — read it with {@link #find}
     */
    boolean claim(String tenantId, String name, String token);

    /** The current claim on a name, or empty. */
    Optional<NameClaim> find(String tenantId, String name);

    /**
     * Replaces a stale claim with a fresh one for {@code newToken}, only if it is
     * still exactly what the caller observed.
     * <p>
     * When {@code expected.connectionId()} is null the claim must still hold
     * {@code expected.token()}, still have no connection id, and have been taken
     * more than {@code staleAfter} ago <em>by the database clock</em> — a create
     * that crashed between claiming and creating. Otherwise it must still hold both
     * {@code expected.token()} and {@code expected.connectionId()}; the caller has
     * already established that the connection is gone. The new claim carries
     * neither the reliance nor the withdrawal mark.
     *
     * @return true if this caller now holds the name
     */
    boolean takeOver(NameClaim expected, String newToken, Duration staleAfter);

    /**
     * Records which connection holds the name, only while the claim still holds
     * {@code token}.
     *
     * @return false when the claim was taken over in the meantime
     */
    boolean recordConnection(String tenantId, String name, String token, String connectionId);

    /** Deletes the claim only while it still holds {@code token}. */
    boolean release(String tenantId, String name, String token);

    /** Deletes the claim only if it names {@code connectionId}. */
    boolean releaseConnection(String tenantId, String name, String connectionId);

    /**
     * Marks the claim as relied on by an import that did not create
     * {@code connectionId} but references it — only while the claim holds that
     * connection and it is not being withdrawn. One atomic write; the answer says
     * which case held when it was made.
     * <p>
     * The mark is never cleared: a connection something once relied on is never
     * rolled back, and an explicit delete is unaffected by it.
     */
    Reliance markReliedOn(String tenantId, String name, String connectionId);

    /**
     * What {@link #markReliedOn} found, read from the claim as its write left it
     * ({@code null}: there was none).
     */
    static Reliance relianceOf(NameClaim after, String connectionId) {
        if (after == null) {
            return Reliance.NO_CLAIM;
        }
        if (!connectionId.equals(after.connectionId())) {
            return Reliance.OTHER_HOLDER;
        }
        return after.withdrawing() ? Reliance.WITHDRAWING : Reliance.MARKED;
    }

    /**
     * Marks the connection the claim holds as being withdrawn by the import that
     * created it — only while the claim holds {@code connectionId}, nobody relies
     * on it, and it is not already being withdrawn.
     *
     * @return true when the caller may now delete the connection; false when the
     *         claim holds another connection (or none), or the connection is relied
     *         on
     */
    boolean withdraw(String tenantId, String name, String connectionId);

    /**
     * Takes back a {@link #withdraw} whose delete did not happen, so the connection
     * is held normally again.
     *
     * @return false when the claim no longer holds {@code connectionId} as being
     *         withdrawn
     */
    boolean cancelWithdrawal(String tenantId, String name, String connectionId);
}
