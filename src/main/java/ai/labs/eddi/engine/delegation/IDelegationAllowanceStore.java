/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Stores {@link DelegationAllowance}s. Every method throws
 * {@link DelegationStoreException} when the store fails; changing a row that is
 * gone does nothing.
 */
public interface IDelegationAllowanceStore {

    void add(DelegationAllowance allowance);

    Optional<DelegationAllowance> find(String id);

    /** Records the callee's conversation. */
    void attach(String id, String calleeConversationId);

    /** The caller stops waiting. Leaves a settled row alone. */
    void letGo(String id, boolean anyTurn, Instant expiresAt);

    /**
     * Fixes what the callee's own turns cost. The first amount stays, and a settled
     * row is left alone.
     */
    void finish(String id, double calleeSpentUsd);

    /** The callee's conversation is deleted: drops its id. */
    void forgetCallee(String id);

    /**
     * The caller's conversation is deleted while the delegation that reached it
     * still counts this one: drops its id and keeps what it had charged.
     */
    void forgetCaller(String id, double chargedUsd);

    /**
     * Fixes what the delegation cost in all, and forgets the callee's conversation.
     * A row settled before keeps its amount.
     */
    void settle(String id, double settledUsd);

    void delete(String id);

    List<DelegationAllowance> findByCaller(String conversationId);

    List<DelegationAllowance> findByCallee(String conversationId);

    /** The delegations made by the turns {@code id} reached. */
    List<DelegationAllowance> findByParent(String id);
}
