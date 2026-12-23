/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import java.time.Instant;
import java.util.List;

/**
 * Stores {@link DelegationAllowance}s. Every method throws
 * {@link DelegationStoreException} when the store fails; changing a row that is
 * gone does nothing.
 */
public interface IDelegationAllowanceStore {

    void add(DelegationAllowance allowance);

    /** Records the callee's conversation. */
    void attach(String id, String calleeConversationId);

    /** The caller stops waiting. Leaves a settled row alone. */
    void letGo(String id, double chargedUsd, boolean anyTurn, Instant expiresAt);

    /**
     * Fixes what the delegation cost beyond what was charged, and forgets the
     * callee's conversation. A row settled before keeps its amount.
     */
    void settle(String id, double settledUsd);

    void delete(String id);

    List<DelegationAllowance> findByCaller(String conversationId);

    List<DelegationAllowance> findByCallee(String conversationId);

    /** The delegations made by the turns {@code id} reached. */
    List<DelegationAllowance> findByParent(String id);

    /** @return how many rows were deleted */
    long deleteByCaller(String conversationId);
}
