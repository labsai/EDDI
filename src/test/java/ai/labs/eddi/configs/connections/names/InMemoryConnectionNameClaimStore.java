/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A name-claim store that models what the database guarantees: one claim per
 * {@code (tenant, name)}, and every write a compare-and-set under one monitor.
 * <p>
 * There is no clock. A claim with no connection id is "older than the stale
 * bound" only once a test says so with {@link #markStale}, which is what lets
 * the stale and the in-flight cases be driven deterministically.
 */
public class InMemoryConnectionNameClaimStore implements IConnectionNameClaimStore {

    private final Map<String, NameClaim> claims = new HashMap<>();
    private final Set<String> stale = new HashSet<>();

    private static String key(String tenantId, String name) {
        return tenantId + "/" + name;
    }

    @Override
    public synchronized boolean claim(String tenantId, String name, String token) {
        if (claims.containsKey(key(tenantId, name))) {
            return false;
        }
        claims.put(key(tenantId, name), new NameClaim(tenantId, name, token, null));
        stale.remove(key(tenantId, name));
        return true;
    }

    @Override
    public synchronized Optional<NameClaim> find(String tenantId, String name) {
        return Optional.ofNullable(claims.get(key(tenantId, name)));
    }

    @Override
    public synchronized boolean takeOver(NameClaim expected, String newToken, Duration staleAfter) {
        String key = key(expected.tenantId(), expected.name());
        NameClaim current = claims.get(key);
        if (current == null || !current.token().equals(expected.token())) {
            return false;
        }
        if (expected.connectionId() == null
                ? current.connectionId() != null || !stale.contains(key)
                : !expected.connectionId().equals(current.connectionId())) {
            return false;
        }
        claims.put(key, new NameClaim(expected.tenantId(), expected.name(), newToken, null));
        stale.remove(key);
        return true;
    }

    @Override
    public synchronized boolean recordConnection(String tenantId, String name, String token, String connectionId) {
        NameClaim current = claims.get(key(tenantId, name));
        if (current == null || !current.token().equals(token)) {
            return false;
        }
        put(current, connectionId, current.reliedOnConnectionId(), current.withdrawingConnectionId(), current.reliants(),
                current.abandonedConnectionId());
        return true;
    }

    @Override
    public synchronized boolean release(String tenantId, String name, String token) {
        NameClaim current = claims.get(key(tenantId, name));
        if (current == null || !current.token().equals(token)) {
            return false;
        }
        claims.remove(key(tenantId, name));
        return true;
    }

    @Override
    public synchronized boolean releaseConnection(String tenantId, String name, String connectionId) {
        NameClaim current = claims.get(key(tenantId, name));
        if (current == null || current.connectionId() == null || !current.connectionId().equals(connectionId)) {
            return false;
        }
        claims.remove(key(tenantId, name));
        return true;
    }

    @Override
    public synchronized Reliance markReliedOn(String tenantId, String name, String connectionId, String relianceToken) {
        NameClaim current = claims.get(key(tenantId, name));
        if (current != null && connectionId.equals(current.connectionId()) && !current.withdrawing()) {
            Reliant reliant = new Reliant(connectionId, relianceToken);
            List<Reliant> reliants = new ArrayList<>(current.reliants());
            if (!reliants.contains(reliant)) {
                reliants.add(reliant);
            }
            current = put(current, current.connectionId(), current.reliedOnConnectionId(), current.withdrawingConnectionId(), reliants,
                    current.abandonedConnectionId());
        }
        return IConnectionNameClaimStore.relianceOf(current, connectionId);
    }

    @Override
    public synchronized boolean confirmReliance(String tenantId, String name, String connectionId, String relianceToken) {
        NameClaim current = claims.get(key(tenantId, name));
        if (current == null) {
            return false;
        }
        boolean holds = connectionId.equals(current.connectionId());
        current = put(current, current.connectionId(), holds ? connectionId : current.reliedOnConnectionId(), current.withdrawingConnectionId(),
                without(current, relianceToken), current.abandonedConnectionId());
        return holds;
    }

    @Override
    public synchronized boolean releaseReliance(String tenantId, String name, String connectionId, String relianceToken) {
        NameClaim current = claims.get(key(tenantId, name));
        if (current == null) {
            return false;
        }
        boolean handOff = current.handsOffWithdrawal(connectionId, relianceToken);
        put(current, current.connectionId(), current.reliedOnConnectionId(), handOff ? connectionId : current.withdrawingConnectionId(),
                without(current, relianceToken), current.abandonedConnectionId());
        return handOff;
    }

    @Override
    public synchronized Withdrawal withdraw(String tenantId, String name, String connectionId) {
        NameClaim current = claims.get(key(tenantId, name));
        if (current == null || !connectionId.equals(current.connectionId()) || current.withdrawing()) {
            return Withdrawal.REFUSED;
        }
        if (current.reliedOn()) {
            put(current, connectionId, current.reliedOnConnectionId(), current.withdrawingConnectionId(), current.reliants(), connectionId);
            return Withdrawal.LEFT_TO_RELIERS;
        }
        put(current, connectionId, current.reliedOnConnectionId(), connectionId, current.reliants(), current.abandonedConnectionId());
        return Withdrawal.WITHDRAWN;
    }

    @Override
    public synchronized boolean cancelWithdrawal(String tenantId, String name, String connectionId) {
        NameClaim current = claims.get(key(tenantId, name));
        if (current == null || !connectionId.equals(current.connectionId()) || !current.withdrawing()) {
            return false;
        }
        put(current, connectionId, current.reliedOnConnectionId(), null, current.reliants(), current.abandonedConnectionId());
        return true;
    }

    private NameClaim put(NameClaim current, String connectionId, String reliedOn, String withdrawing, List<Reliant> reliants, String abandoned) {
        NameClaim next = new NameClaim(current.tenantId(), current.name(), current.token(), connectionId, reliedOn, withdrawing, reliants,
                abandoned);
        claims.put(key(current.tenantId(), current.name()), next);
        return next;
    }

    private static List<Reliant> without(NameClaim current, String relianceToken) {
        return current.reliants().stream().filter(r -> !relianceToken.equals(r.token())).toList();
    }

    /** Places a claim directly, for arranging a test. */
    public synchronized void seed(String tenantId, String name, String token, String connectionId) {
        claims.put(key(tenantId, name), new NameClaim(tenantId, name, token, connectionId));
    }

    /** Declares an unrecorded claim older than any stale bound. */
    public synchronized void markStale(String tenantId, String name) {
        stale.add(key(tenantId, name));
    }
}
