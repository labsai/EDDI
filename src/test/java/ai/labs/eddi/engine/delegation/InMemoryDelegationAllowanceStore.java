/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * An {@link IDelegationAllowanceStore} for unit tests, held to
 * {@link DelegationAllowanceStoreContract}. {@link #down} makes every call
 * fail.
 */
public class InMemoryDelegationAllowanceStore implements IDelegationAllowanceStore {

    private final Map<String, DelegationAllowance> rows = new LinkedHashMap<>();
    public volatile boolean down;

    private Map<String, DelegationAllowance> up() {
        if (down) {
            throw new DelegationStoreException("down", null);
        }
        return rows;
    }

    public synchronized List<DelegationAllowance> rows() {
        return new ArrayList<>(rows.values());
    }

    @Override
    public synchronized void add(DelegationAllowance allowance) {
        up().put(allowance.id(), allowance);
    }

    private void updateOpen(String id, UnaryOperator<DelegationAllowance> change) {
        up().computeIfPresent(id, (key, row) -> row.settledUsd() == null ? change.apply(row) : row);
    }

    private void update(String id, UnaryOperator<DelegationAllowance> change) {
        up().computeIfPresent(id, (key, row) -> change.apply(row));
    }

    @Override
    public synchronized Optional<DelegationAllowance> find(String id) {
        return Optional.ofNullable(up().get(id));
    }

    @Override
    public synchronized void attach(String id, String callee) {
        updateOpen(id, r -> new DelegationAllowance(r.id(), r.parentId(), r.callerConversationId(), r.callerStep(), callee, r.allowanceUsd(),
                r.chargedUsd(), r.anyTurn(), r.calleeSpentUsd(), null, r.expiresAt()));
    }

    @Override
    public synchronized void letGo(String id, boolean anyTurn, Instant expiresAt) {
        updateOpen(id, r -> new DelegationAllowance(r.id(), r.parentId(), r.callerConversationId(), r.callerStep(), r.calleeConversationId(),
                r.allowanceUsd(), r.chargedUsd(), anyTurn, r.calleeSpentUsd(), null, expiresAt));
    }

    @Override
    public synchronized void finish(String id, double calleeSpentUsd) {
        updateOpen(id, r -> r.calleeSpentUsd() != null
                ? r
                : new DelegationAllowance(r.id(), r.parentId(), r.callerConversationId(), r.callerStep(), r.calleeConversationId(),
                        r.allowanceUsd(), r.chargedUsd(), r.anyTurn(), calleeSpentUsd, null, r.expiresAt()));
    }

    @Override
    public synchronized void forgetCallee(String id) {
        update(id, r -> new DelegationAllowance(r.id(), r.parentId(), r.callerConversationId(), r.callerStep(), null, r.allowanceUsd(),
                r.chargedUsd(), r.anyTurn(), r.calleeSpentUsd(), r.settledUsd(), r.expiresAt()));
    }

    @Override
    public synchronized void forgetCaller(String id, double chargedUsd) {
        update(id, r -> new DelegationAllowance(r.id(), r.parentId(), null, r.callerStep(), r.calleeConversationId(), r.allowanceUsd(),
                chargedUsd, r.anyTurn(), r.calleeSpentUsd(), r.settledUsd(), r.expiresAt()));
    }

    @Override
    public synchronized void settle(String id, double settledUsd) {
        updateOpen(id, r -> new DelegationAllowance(r.id(), r.parentId(), r.callerConversationId(), r.callerStep(), null, r.allowanceUsd(),
                r.chargedUsd(), r.anyTurn(), r.calleeSpentUsd(), settledUsd, r.expiresAt()));
    }

    @Override
    public synchronized void delete(String id) {
        up().remove(id);
    }

    private List<DelegationAllowance> find(Function<DelegationAllowance, String> field, String value) {
        return up().values().stream().filter(row -> Objects.equals(value, field.apply(row))).toList();
    }

    @Override
    public synchronized List<DelegationAllowance> findByCaller(String conversationId) {
        return find(DelegationAllowance::callerConversationId, conversationId);
    }

    @Override
    public synchronized List<DelegationAllowance> findByCallee(String conversationId) {
        return find(DelegationAllowance::calleeConversationId, conversationId);
    }

    @Override
    public synchronized List<DelegationAllowance> findByParent(String id) {
        return find(DelegationAllowance::parentId, id);
    }
}
