/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.delegation.DelegationLedger;
import ai.labs.eddi.engine.memory.DelegationCharges;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.SpendReservations;
import ai.labs.eddi.engine.memory.SpendReservations.OutstandingDelegations;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.modules.llm.tools.DelegationBudget;
import org.jboss.logging.Logger;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.DoubleSupplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The {@link DelegationBudget} of one conversation, read from and written to
 * its memory.
 * <ul>
 * <li>{@link #remainingUsd} — the conversation's effective ceiling
 * ({@link LlmSpendGate#effectiveCeiling}: the agent's
 * {@code maxCostPerConversationUsd}, tightened by a schedule's
 * {@code maxCostPerFire} or by a delegation that reached this conversation)
 * less what it has spent and holds, and less what the running tool loop has
 * spent and not yet recorded ({@link SpendReservations#trackUnrecorded}) — the
 * same sum the loop's own ceiling check takes between rounds.</li>
 * <li>{@link #charge} — adds the amount to the current step's
 * {@link MemoryKeys#AUDIT_DELEGATED_COST}, which every conversation total and
 * ceiling counts and the tenant meter does not (the callee's own turn already
 * charged the tenant).</li>
 * </ul>
 */
final class MemoryDelegationBudget implements DelegationBudget {

    private static final Logger LOGGER = Logger.getLogger(MemoryDelegationBudget.class);

    private final IConversationMemory memory;
    private final double share;

    /** Hands a delegation everything that is left (tests). */
    MemoryDelegationBudget(IConversationMemory memory) {
        this(memory, 1.0);
    }

    /**
     * @param share
     *            how much of what is left one delegation is handed, up to 1
     */
    MemoryDelegationBudget(IConversationMemory memory, double share) {
        this.memory = memory;
        this.share = share;
    }

    @Override
    public OptionalDouble remainingUsd() {
        if (memory == null) {
            return OptionalDouble.empty();
        }
        SpendReservations reservations = memory.getSpendReservations();
        if (reservations == null) {
            return remaining(null, 0.0);
        }
        double unrecorded = reservations.unrecordedUsd();
        LlmSpendGate.readOutstanding(memory);
        // Ceiling, spend and holds from one view: under the monitor every charge-back
        // and reservation takes.
        return reservations.computeExclusively(() -> remaining(reservations, unrecorded));
    }

    private OptionalDouble remaining(SpendReservations reservations, double unrecorded) {
        OptionalDouble ceiling = LlmSpendGate.effectiveCeiling(memory);
        if (!LlmSpendGate.ceilingApplies(ceiling)) {
            return OptionalDouble.empty();
        }
        double spent = LlmSpendGate.conversationCost(memory) + DelegationLedger.outstanding(memory).totalUsd() + unrecorded
                + (reservations != null ? reservations.heldUsd() : 0.0);
        return OptionalDouble.of(Math.max(0.0, ceiling.getAsDouble() - spent));
    }

    /**
     * Reads what is left and holds the configured share of it in one step, under
     * the conversation's {@link SpendReservations} monitor: the effective ceiling
     * (whose baseline is itself a spend read) and the recorded spend are both read
     * there ({@link SpendReservations#reserveHeadroom(DoubleSupplier, double)}),
     * and {@link #charge} and every release take the same monitor, so neither a
     * parallel delegation nor a charge-back can land between the read and the hold.
     * A delegation that finds no headroom (or no reservations to hold it in) is
     * refused with an allowance of {@code 0}; only a conversation with no ceiling
     * at all gets no allowance (unbounded) and no hold.
     * <p>
     * Under a ceiling the allowance is also stored ({@link DelegationLedger}), so
     * it outlives this turn. If it cannot be, or if those of earlier delegations
     * cannot be read, the delegation is refused. A conversation without an id yet
     * (its start turn) has the hold only.
     */
    @Override
    public Hold admit() {
        if (memory == null) {
            return Hold.NONE;
        }
        SpendReservations reservations = memory.getSpendReservations();
        if (reservations == null) {
            // Nothing to hold a reservation in: refused under a ceiling, unbounded
            // without one.
            return LlmSpendGate.ceilingApplies(LlmSpendGate.effectiveCeiling(memory)) ? REFUSED : Hold.NONE;
        }
        // What the running tool loop has spent and not recorded: read before the
        // monitor, as a pending figure is (it moves with the loop, not under it).
        double unrecorded = reservations.unrecordedUsd();
        LlmSpendGate.readOutstanding(memory);
        Admitted admitted = reservations.computeExclusively(() -> admitLocked(reservations, unrecorded));
        if (!admitted.underCeiling()) {
            return Hold.NONE;
        }
        if (admitted.held().isEmpty()) {
            return admitted.outstandingKnown() ? REFUSED : UNSTORED;
        }
        SpendReservations.Reservation reservation = admitted.held().get();
        DelegationLedger ledger = memory.getConversationId() != null ? DelegationLedger.installed() : null;
        if (ledger == null) {
            return new ReservedHold(memory, reservation, null, null);
        }
        try {
            return new ReservedHold(memory, reservation, ledger, ledger.open(memory, reservation.amountUsd()));
        } catch (RuntimeException e) {
            reservation.close();
            LOGGER.warnf("The allowance of a delegation of conversation %s could not be stored: %s", sanitize(memory.getConversationId()),
                    sanitize(e.getMessage()));
            return UNSTORED;
        }
    }

    /** {@code held} is empty when nothing is left, or no ceiling applies. */
    private record Admitted(boolean underCeiling, boolean outstandingKnown, Optional<SpendReservations.Reservation> held) {
    }

    private Admitted admitLocked(SpendReservations reservations, double unrecorded) {
        OptionalDouble ceiling = LlmSpendGate.effectiveCeiling(memory);
        if (!LlmSpendGate.ceilingApplies(ceiling)) {
            return new Admitted(false, true, Optional.empty());
        }
        OutstandingDelegations outstanding = DelegationLedger.outstanding(memory);
        return new Admitted(true, outstanding.known(), reservations.reserveHeadroom(
                () -> LlmSpendGate.conversationCost(memory) + outstanding.totalUsd() + unrecorded, ceiling.getAsDouble(), share));
    }

    /** An admitted delegation: held in this turn, and stored beyond it. */
    private static final class ReservedHold implements Hold {
        private final IConversationMemory memory;
        private final SpendReservations.Reservation reservation;
        /** Null when the allowance is not stored. */
        private final DelegationLedger ledger;
        private final String id;
        private final double allowanceUsd;
        private String calleeConversationId;
        private boolean messageSent;
        private boolean finished;
        private double chargedUsd;
        /** What {@link #charge} has noted on the step. */
        private double notedUsd;

        private ReservedHold(IConversationMemory memory, SpendReservations.Reservation reservation, DelegationLedger ledger, String id) {
            this.memory = memory;
            this.reservation = reservation;
            this.ledger = ledger;
            this.id = id;
            this.allowanceUsd = reservation.amountUsd();
        }

        @Override
        public OptionalDouble allowance() {
            return OptionalDouble.of(allowanceUsd);
        }

        @Override
        public void release() {
            finish(chargedUsd);
        }

        @Override
        public void charge(DelegationBudget budget, double usd) {
            var step = memory.getCurrentStep();
            if (ledger == null || step == null || !Double.isFinite(usd) || !(usd > 0.0)) {
                budget.charge(usd);
                return;
            }
            // The order every writer takes them in: reservations, then the step.
            memory.getSpendReservations().exclusively(() -> {
                synchronized (step) {
                    budget.charge(usd);
                    notedUsd += usd;
                    DelegationCharges.record(step, id, notedUsd);
                }
            });
        }

        @Override
        public void finish(double charged) {
            if (finished) {
                return;
            }
            finished = true;
            double held = 0.0;
            if (ledger != null) {
                recordCharge(charged);
                // While it is unknown what nested delegations may still cost, all of the
                // allowance that is left could be theirs.
                held = ledger.finished(memory, id, calleeConversationId, charged).orElse(allowanceUsd - charged);
            }
            if (held > 0.0) {
                reservation.settle(held);
            } else {
                reservation.close();
            }
        }

        /** After the charge itself: without it, the ledger counts too much. */
        private void recordCharge(double charged) {
            var step = memory.getCurrentStep();
            if (step != null && Double.isFinite(charged) && charged > 0.0) {
                memory.getSpendReservations().exclusively(() -> DelegationCharges.record(step, id, charged));
            }
        }

        @Override
        public void keep(double usd) {
            reservation.settle(usd);
            chargedUsd = Math.max(0.0, allowanceUsd - usd);
            if (ledger != null) {
                recordCharge(chargedUsd);
                ledger.letGo(id, !messageSent);
            }
        }

        @Override
        public boolean abandon() {
            if (ledger == null) {
                return false;
            }
            ledger.letGo(id, !messageSent);
            return true;
        }

        @Override
        public void mark(Map<String, Context> context) {
            if (ledger != null) {
                context.put(ClientContextGuard.KEY_DELEGATION_ALLOWANCE, new Context(Context.ContextType.string, id));
            }
        }

        @Override
        public boolean started(String conversationId) {
            calleeConversationId = conversationId;
            return ledger == null || ledger.started(id, conversationId);
        }

        @Override
        public void messageSent() {
            messageSent = true;
        }
    }

    /** Refuses with an allowance of {@code 0}, nothing held. */
    private record Refused(boolean storeUnavailable) implements Hold {
        @Override
        public OptionalDouble allowance() {
            return OptionalDouble.of(0.0);
        }

        @Override
        public void release() {
            // nothing held
        }

        @Override
        public void keep(double usd) {
            // nothing held
        }
    }

    private static final Hold REFUSED = new Refused(false);
    private static final Hold UNSTORED = new Refused(true);

    @Override
    public void reserve(double usd) {
        if (memory == null || !Double.isFinite(usd) || !(usd > 0.0)) {
            return;
        }
        SpendReservations reservations = memory.getSpendReservations();
        if (reservations != null) {
            reservations.holdForDelegation(usd);
        }
    }

    @Override
    public void charge(double usd) {
        // !(usd > 0.0): NaN fails every comparison, and one NaN would disable every
        // ceiling compared against the total.
        if (memory == null || !Double.isFinite(usd) || !(usd > 0.0)) {
            return;
        }
        var step = memory.getCurrentStep();
        if (step == null) {
            return;
        }
        // Under the reservations monitor (the one admit() reads the spend in), so an
        // admission sees the charge wholly or not at all; and under the step's, as
        // parallel tool calls of one task may charge at once and the read-add-store
        // must not lose one of them.
        SpendReservations reservations = memory.getSpendReservations();
        if (reservations != null) {
            reservations.exclusively(() -> addToStep(step, usd));
        } else {
            addToStep(step, usd);
        }
    }

    private static void addToStep(IWritableConversationStep step, double usd) {
        synchronized (step) {
            IData<Object> existing = step.getData(MemoryKeys.AUDIT_DELEGATED_COST);
            double total = usd;
            if (existing != null && existing.getResult() instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() > 0.0) {
                total += n.doubleValue();
            }
            step.storeData(new Data<>(MemoryKeys.AUDIT_DELEGATED_COST, total));
        }
    }
}
