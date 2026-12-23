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

    @Override
    public synchronized void attach(String id, String callee) {
        updateOpen(id, r -> new DelegationAllowance(r.id(), r.parentId(), r.callerConversationId(), r.callerStep(), callee, r.allowanceUsd(),
                r.chargedUsd(), r.anyTurn(), null, r.expiresAt()));
    }

    @Override
    public synchronized void letGo(String id, double chargedUsd, boolean anyTurn, Instant expiresAt) {
        updateOpen(id, r -> new DelegationAllowance(r.id(), r.parentId(), r.callerConversationId(), r.callerStep(), r.calleeConversationId(),
                r.allowanceUsd(), chargedUsd, anyTurn, null, expiresAt));
    }

    @Override
    public synchronized void settle(String id, double settledUsd) {
        updateOpen(id, r -> new DelegationAllowance(r.id(), r.parentId(), r.callerConversationId(), r.callerStep(), null, r.allowanceUsd(),
                r.chargedUsd(), r.anyTurn(), settledUsd, r.expiresAt()));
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

    @Override
    public synchronized long deleteByCaller(String conversationId) {
        int before = up().size();
        rows.values().removeIf(row -> row.callerConversationId().equals(conversationId));
        return before - rows.size();
    }
}
