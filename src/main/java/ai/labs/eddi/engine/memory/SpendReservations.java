/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * The paid calls of one conversation that are in flight: what each is expected
 * to cost, held against the agent's {@code maxCostPerConversationUsd} until the
 * call is over. Without it, calls that start at the same time all read the same
 * spend, all pass the same ceiling check, and the ceiling is overrun by every
 * one of them at once.
 * <h3>The rule</h3> A call is admitted when the conversation's spend so far
 * plus every reservation still held stays <em>below</em> the ceiling. Its own
 * expected cost is not part of the comparison, so the call that crosses the
 * ceiling still completes — the rule that applies to a single call since the
 * ceiling exists — but a second call can no longer start on the strength of a
 * figure the first one is about to make stale.
 * <h3>Lifecycle</h3> {@link #tryReserve} holds the expected cost;
 * {@link Reservation#settle} replaces it with the actual cost once the call is
 * done, and {@link Reservation#close} releases whatever is held. A caller that
 * records the actual cost in memory ({@code audit:cost}) itself closes the
 * reservation right after, so the amount is counted once; a caller that leaves
 * the recording to a later point settles and keeps the reservation open until
 * then. Close in a {@code finally}: a failed call releases its reservation like
 * a finished one.
 * <h3>Scope</h3> One instance per loaded conversation memory, held in memory
 * and never persisted. That is exactly the scope the ceiling needs: the ceiling
 * is computed from the conversation's own steps, and its turns are serialized —
 * by the conversation coordinator on one node and by the conversation lease in
 * a cluster — so every paid call of a conversation runs on the node that holds
 * it. Concurrency only exists <em>within</em> a turn, which this class makes
 * safe. It does not reserve against the tenant's monthly budget, which is
 * shared by every conversation of every node and read, not reserved.
 * <p>
 * Thread-safe; every method is short and holds only this object's monitor.
 */
public final class SpendReservations {

    private double heldUsd;
    private int open;
    /** The part of {@link #heldUsd} that delegations hold. */
    private double heldForDelegationsUsd;
    private int openDelegations;
    private OutstandingDelegations outstandingDelegations;
    /**
     * Delegations this turn has charged in full; see {@link #delegationCharged}.
     */
    private final Set<String> chargedDelegations = new HashSet<>();
    /** Until when a failed read of them is not repeated; null: none failed. */
    private Instant outstandingPausedUntil;
    /**
     * What running tool loops have spent and not yet recorded; see
     * {@link #trackUnrecorded}.
     */
    private final List<DoubleSupplier> unrecorded = new ArrayList<>();

    /**
     * What delegations of earlier turns may still cost the conversation
     * ({@code DelegationLedger}), read once per loaded conversation.
     *
     * @param beforeThisTurnUsd
     *            made before the current step
     * @param thisTurnUsd
     *            made by the current step before it paused and was loaded again
     */
    public record OutstandingDelegations(double beforeThisTurnUsd, double thisTurnUsd) {
        public static final OutstandingDelegations NONE = new OutstandingDelegations(0.0, 0.0);
        /** They could not be read: more than any ceiling allows. */
        public static final OutstandingDelegations UNKNOWN = new OutstandingDelegations(Double.POSITIVE_INFINITY, 0.0);

        public boolean known() {
            return Double.isFinite(totalUsd());
        }

        public double totalUsd() {
            return beforeThisTurnUsd + thisTurnUsd;
        }
    }

    /** As remembered, or null before the first read. */
    public synchronized OutstandingDelegations outstandingDelegations() {
        return outstandingDelegations;
    }

    /**
     * Notes that a read failed and need not be tried again before {@code until}.
     */
    public synchronized void pauseOutstandingReads(Instant until) {
        outstandingPausedUntil = until;
    }

    public synchronized boolean outstandingReadsPaused(Instant now) {
        return outstandingPausedUntil != null && now.isBefore(outstandingPausedUntil);
    }

    /**
     * Notes that nothing of delegation {@code id} is left to count once the
     * conversation is stored with its charge.
     */
    public synchronized void delegationCharged(String id) {
        chargedDelegations.add(id);
    }

    /** Takes those of {@code stored} noted by {@link #delegationCharged}. */
    public synchronized List<String> takeChargedDelegations(Set<String> stored) {
        List<String> taken = chargedDelegations.stream().filter(stored::contains).toList();
        taken.forEach(chargedDelegations::remove);
        return taken;
    }

    public synchronized boolean hasChargedDelegations() {
        return !chargedDelegations.isEmpty();
    }

    /** Remembers {@code found} unless a read finished before; returns the first. */
    public synchronized OutstandingDelegations rememberOutstanding(OutstandingDelegations found) {
        if (outstandingDelegations == null) {
            outstandingDelegations = found;
        }
        return outstandingDelegations;
    }

    /**
     * Registers what a running task has spent and not yet recorded in
     * {@code audit:cost} — a tool loop's model rounds and tool calls, which it
     * records only once it is over. A delegation admitted mid-loop
     * ({@code MemoryDelegationBudget}) counts it, as the loop's own ceiling check
     * does; otherwise it could be handed money the loop has already spent. Close
     * the handle in a {@code finally} when the run is over: its spend is then
     * recorded, or carried by its failure, and must not be counted twice.
     */
    public synchronized Unrecorded trackUnrecorded(DoubleSupplier spentUsd) {
        Unrecorded handle = new Unrecorded(spentUsd);
        if (spentUsd != null) {
            unrecorded.add(spentUsd);
        }
        return handle;
    }

    /**
     * What the registered runs have spent and not yet recorded, never negative. The
     * suppliers are evaluated outside this object's monitor: the figure moves with
     * the run anyway, as a pending figure passed into an admission does.
     */
    public double unrecordedUsd() {
        List<DoubleSupplier> current;
        synchronized (this) {
            if (unrecorded.isEmpty()) {
                return 0.0;
            }
            current = List.copyOf(unrecorded);
        }
        double total = 0.0;
        for (DoubleSupplier supplier : current) {
            total += sanitize(supplier.getAsDouble());
        }
        return total;
    }

    /** A registration made by {@link #trackUnrecorded}. Idempotent close. */
    public final class Unrecorded implements AutoCloseable {
        private final DoubleSupplier supplier;
        private boolean closed;

        private Unrecorded(DoubleSupplier supplier) {
            this.supplier = supplier;
        }

        @Override
        public void close() {
            synchronized (SpendReservations.this) {
                if (closed) {
                    return;
                }
                closed = true;
                // By identity: two runs may register equal suppliers.
                for (int i = 0; i < unrecorded.size(); i++) {
                    if (unrecorded.get(i) == supplier) {
                        unrecorded.remove(i);
                        break;
                    }
                }
            }
        }
    }

    /**
     * Admits one call and holds {@code expectedUsd} for it, or refuses.
     *
     * @param spentUsd
     *            the conversation's priced spend that is already settled — every
     *            step's {@code audit:cost} plus what the caller has spent but not
     *            yet recorded
     * @param ceilingUsd
     *            the ceiling; not negative
     * @param expectedUsd
     *            what the call is expected to cost; negative, NaN and infinite
     *            values count as 0
     * @return the reservation, or empty when {@code spentUsd} plus everything
     *         already held reaches the ceiling
     */
    public synchronized Optional<Reservation> tryReserve(double spentUsd, double ceilingUsd, double expectedUsd) {
        if (spentUsd + heldUsd >= ceilingUsd) {
            return Optional.empty();
        }
        double amount = sanitize(expectedUsd);
        heldUsd += amount;
        open++;
        return Optional.of(new Reservation(amount));
    }

    /**
     * Reserves for a delegation all the headroom left — {@code ceilingUsd} less
     * {@code spentUsd} less what is already held — in one step, so nothing reserved
     * in between can push the total above the ceiling.
     *
     * @return the reservation, holding the headroom it took; empty when there is
     *         none
     */
    public synchronized Optional<Reservation> reserveHeadroom(double spentUsd, double ceilingUsd) {
        return reserveHeadroom(() -> spentUsd, ceilingUsd);
    }

    /**
     * As {@link #reserveHeadroom(double, double)}, with the recorded spend read
     * <em>inside</em> this object's monitor: a charge written under the same
     * monitor (see {@link #exclusively}) then lands either wholly before the read
     * or wholly after the reservation, never between them.
     */
    public synchronized Optional<Reservation> reserveHeadroom(DoubleSupplier spentUsd, double ceilingUsd) {
        return reserveHeadroom(spentUsd, ceilingUsd, 1.0);
    }

    /** As above, reserving only {@code share} (0 to 1) of the headroom. */
    public synchronized Optional<Reservation> reserveHeadroom(DoubleSupplier spentUsd, double ceilingUsd, double share) {
        double headroom = (ceilingUsd - spentUsd.getAsDouble() - heldUsd) * share;
        if (!Double.isFinite(headroom) || !(headroom > 0.0)) {
            return Optional.empty();
        }
        return Optional.of(holdForDelegation(headroom));
    }

    /** Holds {@code usd} for a delegation, whatever is left. */
    public synchronized Reservation holdForDelegation(double usd) {
        double amount = sanitize(usd);
        heldUsd += amount;
        heldForDelegationsUsd += amount;
        open++;
        openDelegations++;
        return new Reservation(amount, true);
    }

    /**
     * What delegations hold: those running, and those the turn stopped waiting for.
     * Unlike {@link #heldUsd} it leaves out what a paid call in flight holds for
     * itself, so that call can count it against the ceiling.
     */
    public synchronized double heldForDelegationsUsd() {
        return heldForDelegationsUsd;
    }

    /**
     * Runs {@code action} under this object's monitor, the one every reservation,
     * settlement and release takes, so a write to the recorded spend it makes is
     * atomic with respect to {@link #reserveHeadroom(DoubleSupplier, double)}.
     */
    public synchronized void exclusively(Runnable action) {
        action.run();
    }

    /**
     * As {@link #exclusively(Runnable)}, returning what {@code action} computes:
     * for a decision (the ceiling, the headroom, the hold) that must be taken from
     * one consistent view of the spend.
     */
    public synchronized <T> T computeExclusively(Supplier<T> action) {
        return action.get();
    }

    /** What the calls in flight are holding right now. */
    public synchronized double heldUsd() {
        return heldUsd;
    }

    /** How many reservations are open. */
    public synchronized int openReservations() {
        return open;
    }

    private synchronized void adjustDelegations(double delta, boolean closing) {
        if (closing) {
            openDelegations--;
        }
        heldForDelegationsUsd = openDelegations == 0 ? 0.0 : Math.max(0.0, heldForDelegationsUsd + delta);
    }

    private synchronized void adjust(double delta, boolean closing) {
        heldUsd += delta;
        if (closing) {
            open--;
        }
        if (open == 0 || heldUsd < 0.0) {
            // Floating-point residue must not accumulate into a phantom reservation.
            heldUsd = open == 0 ? 0.0 : Math.max(0.0, heldUsd);
        }
    }

    private static double sanitize(double usd) {
        return Double.isFinite(usd) && usd > 0.0 ? usd : 0.0;
    }

    /**
     * One admitted call. Not shared between threads: the call that reserved it
     * settles and closes it.
     */
    public final class Reservation implements AutoCloseable {
        private double amount;
        private final boolean delegation;
        private boolean closed;

        private Reservation(double amount) {
            this(amount, false);
        }

        private Reservation(double amount, boolean delegation) {
            this.amount = amount;
            this.delegation = delegation;
        }

        private void change(double delta, boolean closing) {
            synchronized (SpendReservations.this) {
                adjust(delta, closing);
                if (delegation) {
                    adjustDelegations(delta, closing);
                }
            }
        }

        /** What this reservation holds right now; 0 once closed. */
        public double amountUsd() {
            return closed ? 0.0 : amount;
        }

        /**
         * Replaces the expected cost with the actual one and keeps holding it until
         * {@link #close}. No effect once closed.
         */
        public void settle(double actualUsd) {
            if (closed) {
                return;
            }
            double actual = sanitize(actualUsd);
            change(actual - amount, false);
            amount = actual;
        }

        /** Releases what is held. Idempotent. */
        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            change(-amount, true);
            amount = 0.0;
        }
    }
}
