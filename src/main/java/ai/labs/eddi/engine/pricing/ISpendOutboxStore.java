/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Charges a counter could not take, kept until it does. A row is written only
 * after a failed posting, never for a charge that went through.
 * <p>
 * The outbox itself promises at-least-once: a claim is a lease, and a node that
 * dies after posting a charge leaves the row to be posted again. Exactly-once
 * comes from the counters, which take each {@link SpendCharge#id()} once.
 * <p>
 * Methods throw {@link SpendOutboxException} when the database cannot answer.
 */
public interface ISpendOutboxStore {

    /** Stores {@code charge}; a second add of the same id changes nothing. */
    void add(SpendCharge charge);

    /**
     * Takes the oldest charge that is due at {@code now} and makes it due again at
     * {@code leaseUntil}, in one step, so two nodes never work on it at once unless
     * the first one stalls past its lease.
     */
    Optional<SpendCharge> claimNext(Instant now, Instant leaseUntil);

    /**
     * Removes a posted charge.
     *
     * @return whether this call removed it; exactly one caller gets {@code true}
     */
    boolean settle(String id);

    /** Charges attributed to {@code userId}, oldest first, at most {@code max}. */
    List<SpendCharge> findByUser(String userId, int max);

    /**
     * Deletes the user's daily charges and removes the user id from the tenant
     * charges attributed to them (the tenant still owes those).
     *
     * @return how many charges were deleted or changed
     */
    long eraseUser(String userId);

    /**
     * {@link #eraseUser} for one charge: deletes a daily one, removes the user id
     * from a tenant's. Does nothing when there is no such charge.
     */
    void eraseCharge(String id);
}
