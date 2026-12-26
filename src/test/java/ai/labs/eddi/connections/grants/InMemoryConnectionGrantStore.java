/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.grants;

import static ai.labs.eddi.utils.RuntimeUtilities.checkNotNull;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A grant store that models what the database guarantees, and nothing more.
 * <p>
 * The point of this double is the conditional writes. Both real stores make
 * {@code claimRefresh}, {@code renewRefreshClaim},
 * {@code storeRefreshedHoldingClaim}, {@code completeRefresh},
 * {@code deleteIfClaimed} and {@code updateSealedTokens} atomic — Mongo with a
 * single {@code updateOne} under a document lock, Postgres with a single
 * {@code UPDATE … WHERE} under a row lock — so this one holds the map's monitor
 * for the whole read-decide-write, which is the same guarantee expressed in the
 * only way a map can express it. A double that merely reads and then writes
 * would let the concurrency tests pass while the property under test was
 * absent.
 * <p>
 * Everything else here is deliberately naive: this is not a persistence test.
 */
public class InMemoryConnectionGrantStore implements IConnectionGrantStore {

    private final Map<String, ConnectionGrant> grants = new ConcurrentHashMap<>();

    private static String key(String tenantId, String connectionName, String principal) {
        return tenantId + "|" + connectionName + "|" + principal;
    }

    private static ConnectionGrant copy(ConnectionGrant source) {
        var copy = new ConnectionGrant();
        copy.setId(source.getId());
        copy.setTenantId(source.getTenantId());
        copy.setConnectionName(source.getConnectionName());
        copy.setPrincipal(source.getPrincipal());
        copy.setEncryptedAccessToken(source.getEncryptedAccessToken());
        copy.setAccessTokenIv(source.getAccessTokenIv());
        copy.setEncryptedRefreshToken(source.getEncryptedRefreshToken());
        copy.setRefreshTokenIv(source.getRefreshTokenIv());
        copy.setDekId(source.getDekId());
        copy.setExpiresAt(source.getExpiresAt());
        copy.setScopes(source.getScopes());
        copy.setStatus(source.getStatus());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setUpdatedAt(source.getUpdatedAt());
        copy.setLastRefreshAt(source.getLastRefreshAt());
        copy.setVersion(source.getVersion());
        copy.setRefreshInProgress(source.getRefreshInProgress());
        copy.setRefreshLeaseExpiresAt(source.getRefreshLeaseExpiresAt());
        copy.setCredentialBinding(source.getCredentialBinding());
        return copy;
    }

    @Override
    public synchronized Optional<ConnectionGrant> find(String tenantId, String connectionName, String principal) {
        // A copy, because the real stores hand back a detached document and a caller
        // that mutated a shared instance would pass here and fail in production.
        return Optional.ofNullable(grants.get(key(tenantId, connectionName, principal))).map(InMemoryConnectionGrantStore::copy);
    }

    @Override
    public synchronized void upsert(ConnectionGrant grant) {
        String mapKey = key(grant.getTenantId(), grant.getConnectionName(), grant.getPrincipal());
        ConnectionGrant existing = grants.get(mapKey);
        ConnectionGrant stored = copy(grant);
        stored.setVersion(existing == null ? 1 : existing.getVersion() + 1);
        stored.setCreatedAt(existing == null ? Instant.now() : existing.getCreatedAt());
        stored.setUpdatedAt(Instant.now());
        // Both real stores write ACTIVE for an unset status rather than storing null.
        stored.setStatus(grant.getStatus() == null ? ConnectionGrant.Status.ACTIVE : grant.getStatus());
        stored.setRefreshInProgress(null);
        stored.setRefreshLeaseExpiresAt(null);
        grants.put(mapKey, stored);
    }

    @Override
    public synchronized boolean claimRefresh(String tenantId, String connectionName, String principal, String claimantId, Duration lease) {
        // Validated first, before the grant is looked up or touched, exactly as both
        // real stores do. Checked any later, a null lease threw from now.plus(lease)
        // after refreshInProgress was already set, leaving a claim with no expiry
        // behind; and a non-positive lease was accepted where both stores refuse it.
        checkNotNull(lease, "lease");
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("A refresh lease must be positive, was " + lease);
        }
        ConnectionGrant grant = grants.get(key(tenantId, connectionName, principal));
        if (grant == null) {
            return false;
        }
        // One clock for writing and comparing the expiry, as in the real stores —
        // here the only clock there is.
        Instant now = Instant.now();
        boolean free = grant.getRefreshInProgress() == null
                || (grant.getRefreshLeaseExpiresAt() != null && grant.getRefreshLeaseExpiresAt().isBefore(now));
        if (!free) {
            return false;
        }
        grant.setRefreshInProgress(claimantId);
        grant.setRefreshLeaseExpiresAt(now.plus(lease));
        // The claim generation, as both real stores advance it.
        grant.setVersion(grant.getVersion() + 1);
        return true;
    }

    @Override
    public synchronized boolean renewRefreshClaim(String tenantId, String connectionName, String principal, String claimantId,
                                                  long expectedVersion, Duration lease) {
        checkNotNull(lease, "lease");
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("A refresh lease must be positive, was " + lease);
        }
        checkNotNull(claimantId, "claimantId");
        ConnectionGrant existing = grants.get(key(tenantId, connectionName, principal));
        if (existing == null || existing.getVersion() != expectedVersion || !claimantId.equals(existing.getRefreshInProgress())) {
            return false;
        }
        // The lease only: no version bump, no token field, as in both real stores.
        existing.setRefreshLeaseExpiresAt(Instant.now().plus(lease));
        return true;
    }

    @Override
    public synchronized boolean storeRefreshedHoldingClaim(ConnectionGrant grant, long expectedVersion, String claimantId, Duration lease) {
        checkNotNull(lease, "lease");
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("A refresh lease must be positive, was " + lease);
        }
        checkNotNull(claimantId, "claimantId");
        ConnectionGrant existing = grants.get(key(grant.getTenantId(), grant.getConnectionName(), grant.getPrincipal()));
        if (existing == null || existing.getVersion() != expectedVersion || !claimantId.equals(existing.getRefreshInProgress())) {
            return false;
        }
        write(grant, existing, claimantId, Instant.now().plus(lease));
        return true;
    }

    @Override
    public synchronized boolean completeRefresh(ConnectionGrant grant, long expectedVersion, String expectedAccessTokenIv, String claimantId) {
        checkNotNull(claimantId, "claimantId");
        ConnectionGrant existing = grants.get(key(grant.getTenantId(), grant.getConnectionName(), grant.getPrincipal()));
        if (existing == null || existing.getVersion() != expectedVersion || !claimantId.equals(existing.getRefreshInProgress())
                || existing.getRefreshLeaseExpiresAt() == null || !existing.getRefreshLeaseExpiresAt().isAfter(Instant.now())
                || !Objects.equals(expectedAccessTokenIv, existing.getAccessTokenIv())) {
            return false;
        }
        write(grant, existing, null, null);
        return true;
    }

    /**
     * Both real stores' write, once its guard held: the tokens, the next version,
     * and the claim as given (kept with a renewed lease, or released).
     */
    private void write(ConnectionGrant grant, ConnectionGrant existing, String claim, Instant leaseExpiresAt) {
        ConnectionGrant stored = copy(grant);
        stored.setVersion(existing.getVersion() + 1);
        stored.setCreatedAt(existing.getCreatedAt());
        stored.setUpdatedAt(Instant.now());
        stored.setLastRefreshAt(Instant.now());
        stored.setRefreshInProgress(claim);
        stored.setRefreshLeaseExpiresAt(leaseExpiresAt);
        grants.put(key(grant.getTenantId(), grant.getConnectionName(), grant.getPrincipal()), stored);
    }

    @Override
    public synchronized void releaseRefresh(String tenantId, String connectionName, String principal, String claimantId) {
        ConnectionGrant grant = grants.get(key(tenantId, connectionName, principal));
        // Scoped to the claimant, exactly like the real stores: an expired claimant
        // must not clear its successor's live claim.
        if (grant != null && claimantId.equals(grant.getRefreshInProgress())) {
            grant.setRefreshInProgress(null);
            grant.setRefreshLeaseExpiresAt(null);
        }
    }

    @Override
    public synchronized boolean delete(String tenantId, String connectionName, String principal) {
        return grants.remove(key(tenantId, connectionName, principal)) != null;
    }

    @Override
    public synchronized boolean deleteIfSealedWith(String tenantId, String connectionName, String principal, String accessTokenIv) {
        String mapKey = key(tenantId, connectionName, principal);
        ConnectionGrant stored = grants.get(mapKey);
        if (accessTokenIv == null || stored == null || !accessTokenIv.equals(stored.getAccessTokenIv())) {
            return false;
        }
        grants.remove(mapKey);
        return true;
    }

    @Override
    public synchronized boolean deleteIfClaimed(String tenantId, String connectionName, String principal, String claimantId,
                                                long expectedVersion, String accessTokenIv) {
        String mapKey = key(tenantId, connectionName, principal);
        ConnectionGrant stored = grants.get(mapKey);
        if (claimantId == null || accessTokenIv == null || stored == null || !claimantId.equals(stored.getRefreshInProgress())
                || stored.getVersion() != expectedVersion || !accessTokenIv.equals(stored.getAccessTokenIv())) {
            return false;
        }
        grants.remove(mapKey);
        return true;
    }

    @Override
    public synchronized int deleteByConnection(String tenantId, String connectionName) {
        String prefix = tenantId + "|" + connectionName + "|";
        var toRemove = grants.keySet().stream().filter(k -> k.startsWith(prefix)).toList();
        toRemove.forEach(grants::remove);
        return toRemove.size();
    }

    @Override
    public synchronized List<ConnectionGrant> findAllByPrincipal(String principal) {
        var results = new ArrayList<ConnectionGrant>();
        for (ConnectionGrant grant : grants.values()) {
            if (principal.equals(grant.getPrincipal())) {
                results.add(copy(grant));
            }
        }
        return results;
    }

    @Override
    public synchronized int deleteAllByPrincipal(String principal) {
        var toRemove = grants.entrySet().stream().filter(e -> principal.equals(e.getValue().getPrincipal())).map(Map.Entry::getKey).toList();
        toRemove.forEach(grants::remove);
        return toRemove.size();
    }

    @Override
    public synchronized List<ConnectionGrant> findByTenant(String tenantId) {
        var results = new ArrayList<ConnectionGrant>();
        for (ConnectionGrant grant : grants.values()) {
            if (tenantId.equals(grant.getTenantId())) {
                results.add(copy(grant));
            }
        }
        return results;
    }

    @Override
    public synchronized boolean updateSealedTokens(ConnectionGrant grant, long expectedVersion, String expectedAccessTokenIv) {
        ConnectionGrant stored = grants.get(key(grant.getTenantId(), grant.getConnectionName(), grant.getPrincipal()));
        // The version belongs in the condition, exactly as it is in the real stores'
        // filter and WHERE clause. A double that wrote unconditionally would make
        // every re-seal succeed, and the CAS tests would then assert nothing.
        // And the IV, which is what tells one link from the next at the same version.
        if (stored == null || stored.getVersion() != expectedVersion || !Objects.equals(stored.getAccessTokenIv(), expectedAccessTokenIv)) {
            return false;
        }
        stored.setEncryptedAccessToken(grant.getEncryptedAccessToken());
        stored.setAccessTokenIv(grant.getAccessTokenIv());
        stored.setEncryptedRefreshToken(grant.getEncryptedRefreshToken());
        stored.setRefreshTokenIv(grant.getRefreshTokenIv());
        stored.setDekId(grant.getDekId());
        // Tied to the access token's IV, which the re-seal changes (see
        // ConnectionGrant#bindTo); both real stores write it.
        stored.setCredentialBinding(grant.getCredentialBinding());
        // No version bump, no updatedAt, no lease field: neither real store touches
        // them, and a re-seal that moved any of them would be visible to a refresh
        // that is mid-flight.
        return true;
    }

    @Override
    public synchronized List<ConnectionGrant> findByPrincipal(String tenantId, String principal) {
        var results = new ArrayList<ConnectionGrant>();
        for (ConnectionGrant grant : grants.values()) {
            if (tenantId.equals(grant.getTenantId()) && principal.equals(grant.getPrincipal())) {
                results.add(copy(grant));
            }
        }
        return results;
    }

    @Override
    public synchronized long countByStatus(String tenantId, ConnectionGrant.Status status) {
        return grants.values().stream().filter(g -> tenantId.equals(g.getTenantId()) && g.getStatus() == status).count();
    }

    @Override
    public synchronized long countByConnection(String tenantId, String connectionName) {
        String prefix = tenantId + "|" + connectionName + "|";
        return grants.keySet().stream().filter(k -> k.startsWith(prefix)).count();
    }

    /** Places a grant directly, for arranging a test. */
    public synchronized void seed(ConnectionGrant grant) {
        upsert(grant);
    }

    /**
     * Test seam: what a successor's claim looks like once the current claimant's
     * lease has expired and been taken over, without waiting the lease out.
     * Advances the version, as a claim does.
     */
    public synchronized void takeOverClaim(String tenantId, String connectionName, String principal, String claimantId, Duration lease) {
        ConnectionGrant grant = grants.get(key(tenantId, connectionName, principal));
        grant.setRefreshInProgress(claimantId);
        grant.setRefreshLeaseExpiresAt(Instant.now().plus(lease));
        grant.setVersion(grant.getVersion() + 1);
    }

    /**
     * Test seam: expires the current claim's lease without anybody claiming, as if
     * the claimant had stalled for a whole lease.
     */
    public synchronized void expireLease(String tenantId, String connectionName, String principal) {
        grants.get(key(tenantId, connectionName, principal)).setRefreshLeaseExpiresAt(Instant.now().minusMillis(1));
    }
}
