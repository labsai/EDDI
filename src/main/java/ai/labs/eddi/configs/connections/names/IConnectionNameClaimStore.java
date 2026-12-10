/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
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
 * as relied on under its own token ({@link #markReliedOn}) — a provisional
 * reliance, one per import — and, once it has landed, makes it permanent
 * ({@link #confirmReliance}); if it fails instead, its rollback takes the
 * reliance back ({@link #releaseReliance}). The rolling-back creator may delete
 * the connection only after withdrawing it ({@link #withdraw}). Each of these
 * is one conditional write on the one row, and reliance and withdrawal refuse
 * each other, so exactly one side wins. A creator that finds the connection
 * relied on leaves it to the reliers: the last provisional one to be taken
 * back, with no permanent reliance left, withdraws it in the creator's place
 * ({@link #releaseReliance} answers that it did), so a connection relied on
 * only by imports that failed is still removed. Every mark names the connection
 * id it applies to and counts only while the claim still holds that id: a
 * takeover by a node that does not know about them leaves them naming a
 * connection the claim no longer holds, which is the same as unset.
 */
public interface IConnectionNameClaimStore {

    /**
     * A provisional reliance: an import still running (or one that crashed) relies
     * on {@code connectionId}, under its own {@code token}.
     */
    record Reliant(String connectionId, String token) {
    }

    /**
     * One claim.
     *
     * @param token
     *            random per claim; what every conditional write is keyed on
     * @param connectionId
     *            the connection that holds the name, or null while the create that
     *            took the claim is still in flight (or crashed before recording it)
     * @param reliedOnConnectionId
     *            the permanent reliance: an import that relied on this connection
     *            landed
     * @param withdrawingConnectionId
     *            the import that created this connection is deleting it
     * @param reliants
     *            the provisional reliances, never {@code null}
     * @param abandonedConnectionId
     *            the import that created this connection failed, and left it to its
     *            reliers ({@link #withdraw})
     */
    record NameClaim(String tenantId, String name, String token, String connectionId, String reliedOnConnectionId,
            String withdrawingConnectionId, List<Reliant> reliants, String abandonedConnectionId) {

        public NameClaim {
            reliants = reliants == null ? List.of() : List.copyOf(reliants);
        }

        /** A claim with no mark, as every claim was before they existed. */
        public NameClaim(String tenantId, String name, String token, String connectionId) {
            this(tenantId, name, token, connectionId, null, null, List.of(), null);
        }

        /** A claim with the first two marks only. */
        public NameClaim(String tenantId, String name, String token, String connectionId, String reliedOnConnectionId,
                String withdrawingConnectionId) {
            this(tenantId, name, token, connectionId, reliedOnConnectionId, withdrawingConnectionId, List.of(), null);
        }

        /**
         * Whether an import relies on the connection this claim holds — permanently or
         * provisionally.
         */
        public boolean reliedOn() {
            return permanentlyReliedOn() || connectionId != null && reliants.stream().anyMatch(r -> connectionId.equals(r.connectionId()));
        }

        /** Whether an import that landed relies on the connection this claim holds. */
        public boolean permanentlyReliedOn() {
            return connectionId != null && connectionId.equals(reliedOnConnectionId);
        }

        /** Whether an import is rolling back the connection this claim holds. */
        public boolean withdrawing() {
            return connectionId != null && connectionId.equals(withdrawingConnectionId);
        }

        /**
         * Whether the import that created the connection this claim holds failed and
         * left it to its reliers.
         */
        public boolean abandoned() {
            return connectionId != null && connectionId.equals(abandonedConnectionId);
        }

        /**
         * Whether taking back {@code token}'s reliance hands the withdrawal of the
         * connection to its caller: the claim holds {@code connectionId}, its creator
         * abandoned it, nobody withdraws it, nothing relies on it permanently, and no
         * provisional reliance but {@code token}'s is left.
         */
        public boolean handsOffWithdrawal(String connectionId, String token) {
            return connectionId != null && connectionId.equals(this.connectionId) && abandoned() && !withdrawing() && !permanentlyReliedOn()
                    && reliants.stream().noneMatch(r -> connectionId.equals(r.connectionId()) && !Objects.equals(token, r.token()));
        }
    }

    /** What {@link #withdraw} did. */
    enum Withdrawal {
        /** The caller may now delete the connection. */
        WITHDRAWN,
        /**
         * The connection is relied on: nothing is withdrawn, and the claim records that
         * its creator gave it up, so the last provisional reliance taken back withdraws
         * it ({@link #releaseReliance}). A permanent reliance keeps it for good.
         */
        LEFT_TO_RELIERS,
        /**
         * The claim holds another connection (or none), or the connection is already
         * being withdrawn. Nothing was written.
         */
        REFUSED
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
     * Marks the claim as relied on by the import holding {@code relianceToken},
     * which did not create {@code connectionId} but references it — only while the
     * claim holds that connection and it is not being withdrawn. One atomic write;
     * the answer says which case held when it was made. Marking again under the
     * same token adds nothing.
     * <p>
     * The reliance is provisional: the import makes it permanent once it has landed
     * ({@link #confirmReliance}), or takes it back when it rolls back
     * ({@link #releaseReliance}). One that crashed in between keeps it — its
     * configs may have been written. An explicit delete is unaffected by either.
     */
    Reliance markReliedOn(String tenantId, String name, String connectionId, String relianceToken);

    /**
     * Makes {@code relianceToken}'s reliance on {@code connectionId} permanent: the
     * import landed, and its configs reference the connection. The provisional
     * entry is removed either way; the permanent mark is set only while the claim
     * still holds {@code connectionId}.
     *
     * @return whether the claim holds {@code connectionId} and is now marked
     */
    boolean confirmReliance(String tenantId, String name, String connectionId, String relianceToken);

    /**
     * Takes back {@code relianceToken}'s reliance on {@code connectionId}: the
     * import that made it rolled back, and nothing of it references the connection.
     * In the same write, when that leaves a connection its creator gave up on
     * ({@link Withdrawal#LEFT_TO_RELIERS}) with no reliance at all, the connection
     * is marked as being withdrawn — on the creator's behalf, by this caller
     * ({@link NameClaim#handsOffWithdrawal}).
     *
     * @return {@code true} when this caller now holds the withdrawal and must
     *         delete the connection (then {@link #releaseConnection}), or take the
     *         withdrawal back ({@link #cancelWithdrawal}) if it cannot
     */
    boolean releaseReliance(String tenantId, String name, String connectionId, String relianceToken);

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
     * on it, and it is not already being withdrawn. When it is relied on, the same
     * write records that its creator gave it up instead
     * ({@link Withdrawal#LEFT_TO_RELIERS}), so whichever reliance is taken back
     * last withdraws it.
     */
    Withdrawal withdraw(String tenantId, String name, String connectionId);

    /**
     * Takes back a {@link #withdraw} whose delete did not happen, so the connection
     * is held normally again.
     *
     * @return false when the claim no longer holds {@code connectionId} as being
     *         withdrawn
     */
    boolean cancelWithdrawal(String tenantId, String name, String connectionId);
}
