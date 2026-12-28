/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy;

import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.tenancy.model.TenantQuota;
import ai.labs.eddi.engine.tenancy.model.UsageSnapshot;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.time.Duration;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory implementation of {@link ITenantQuotaStore} with atomic
 * check-and-increment operations.
 * <p>
 * Atomicity is achieved via {@code synchronized} on per-tenant counter objects.
 * This is correct for single-instance deployments. For cluster (multi-instance)
 * deployments, replace with a DB-backed store that uses storage-level atomicity
 * (e.g., PostgreSQL {@code UPDATE ... WHERE count < limit RETURNING}).
 * <p>
 * <strong>Lock granularity:</strong> every operation that touches a tenant's
 * counters ({@code tryIncrementConversations}, {@code tryIncrementApiCalls},
 * {@code tryAddCost}, {@code tryReserveCost}, {@code releaseCost},
 * {@code getUsage}, {@code getMonthlyCost}, {@code resetUsage}) shares the same
 * per-tenant lock. In a default single-tenant deployment, "per-tenant" is
 * effectively a global lock. This is acceptable because the critical section is
 * microseconds (a few field reads, one integer increment, one timestamp
 * comparison). No I/O or allocation occurs under the lock.
 * <p>
 * <strong>Not what production runs.</strong> {@code DataStoreProducers} selects
 * {@link PostgresTenantQuotaStore} or {@link MongoTenantQuotaStore} for every
 * deployment, so this implementation is reachable only from tests and from an
 * embedded use where no datastore producer applies. Its Javadoc used to call it
 * "the default bean", which invited readers to reason about production
 * behaviour — including its rolling-window semantics — from this class.
 */
@ApplicationScoped
@DefaultBean
public class InMemoryTenantQuotaStore implements ITenantQuotaStore {

    private static final Logger LOGGER = Logger.getLogger(InMemoryTenantQuotaStore.class);

    private final Map<String, TenantQuota> quotas = new ConcurrentHashMap<>();
    private final Map<String, TenantUsageCounters> usageMap = new ConcurrentHashMap<>();

    /** See {@code TenantUsageCounters}. Production always gets systemUTC. */
    private final Clock clock;

    @Inject
    public InMemoryTenantQuotaStore(@ConfigProperty(name = "eddi.tenant.default-id", defaultValue = "default") String defaultTenantId,
            @ConfigProperty(name = "eddi.tenant.quota.enabled", defaultValue = "false") boolean enabled,
            @ConfigProperty(name = "eddi.tenant.quota.max-conversations-per-day", defaultValue = "-1") int maxConvPerDay,
            @ConfigProperty(name = "eddi.tenant.quota.max-agents-per-tenant", defaultValue = "-1") int maxAgents,
            @ConfigProperty(name = "eddi.tenant.quota.max-api-calls-per-minute", defaultValue = "-1") int maxApiCalls,
            @ConfigProperty(name = "eddi.tenant.quota.max-monthly-cost-usd", defaultValue = "-1") double maxCost) {

        this.clock = Clock.systemUTC();
        var defaultQuota = new TenantQuota(defaultTenantId, maxConvPerDay, maxAgents, maxApiCalls, maxCost, enabled);
        quotas.put(defaultTenantId, defaultQuota);

        LOGGER.infof("Tenant quota store initialized: tenantId=%s, enabled=%s, maxConv=%d, maxAgents=%d, maxApi=%d, maxCost=%.2f", defaultTenantId,
                enabled, maxConvPerDay, maxAgents, maxApiCalls, maxCost);
    }

    /**
     * Test-only constructor — no CDI injection.
     */
    public InMemoryTenantQuotaStore(TenantQuota defaultQuota) {
        this(defaultQuota, Clock.systemUTC());
    }

    /**
     * Test-only constructor taking the clock, so a test can pin "now" and step
     * across a window boundary deliberately — parity with the two DB-backed stores.
     */
    public InMemoryTenantQuotaStore(TenantQuota defaultQuota, Clock clock) {
        this.clock = clock;
        quotas.put(defaultQuota.tenantId(), defaultQuota);
    }

    // ─── Quota Configuration ───

    @Override
    public TenantQuota getQuota(String tenantId) {
        return quotas.get(tenantId);
    }

    @Override
    public void setQuota(TenantQuota quota) {
        quotas.put(quota.tenantId(), quota);
    }

    @Override
    public boolean compareAndSetQuota(TenantQuota expected, TenantQuota next) {
        if (expected == null) {
            return quotas.putIfAbsent(next.tenantId(), next) == null;
        }
        return quotas.replace(next.tenantId(), expected, next);
    }

    @Override
    public List<TenantQuota> listQuotas() {
        return List.copyOf(quotas.values());
    }

    @Override
    public void deleteQuota(String tenantId) {
        quotas.remove(tenantId);
    }

    // ─── Atomic Usage Operations ───

    @Override
    public QuotaCheckResult tryIncrementConversations(String tenantId, int limit) {
        // CHM.computeIfAbsent is itself atomic — guarantees a single counter object
        // per tenant, which the subsequent synchronized block uses as the lock.
        TenantUsageCounters counters = getOrCreateCounters(tenantId);
        synchronized (counters) {
            counters.resetExpiredWindows();
            if (limit >= 0 && counters.getConversationsToday() >= limit) {
                return QuotaCheckResult.denied(
                        String.format("Daily conversation limit (%d) exceeded for tenant '%s'", limit, tenantId));
            }
            counters.incrementConversations();
            return QuotaCheckResult.OK;
        }
    }

    @Override
    public QuotaCheckResult tryIncrementApiCalls(String tenantId, int limit) {
        // CHM.computeIfAbsent is itself atomic — guarantees a single counter object
        // per tenant, which the subsequent synchronized block uses as the lock.
        TenantUsageCounters counters = getOrCreateCounters(tenantId);
        synchronized (counters) {
            counters.resetExpiredWindows();
            if (limit >= 0 && counters.getApiCallsThisMinute() >= limit) {
                return QuotaCheckResult.denied(
                        String.format("API rate limit (%d/min) exceeded for tenant '%s'", limit, tenantId));
            }
            counters.incrementApiCalls();
            return QuotaCheckResult.OK;
        }
    }

    @Override
    public QuotaCheckResult tryAddCost(String tenantId, double cost, double limit) {
        TenantUsageCounters counters = getOrCreateCounters(tenantId);
        synchronized (counters) {
            counters.resetExpiredWindows();
            counters.addCost(cost);
            if (limit >= 0 && counters.getMonthlyCostUsd() >= limit) {
                return QuotaCheckResult.denied(
                        String.format("Monthly cost budget ($%.2f) exceeded for tenant '%s'", limit, tenantId));
            }
            return QuotaCheckResult.OK;
        }
    }

    @Override
    public CostPosting tryAddCostOnce(String tenantId, String chargeId, YearMonth month, double cost, double limit) {
        TenantUsageCounters counters = getOrCreateCounters(tenantId);
        synchronized (counters) {
            counters.resetExpiredWindows();
            CostPosting posting = counters.addCostOnce(chargeId, month, cost);
            return posting == CostPosting.RECORDED && limit >= 0 && counters.getMonthlyCostUsd() >= limit
                    ? CostPosting.RECORDED_OVER_BUDGET
                    : posting;
        }
    }

    @Override
    public CostReservationResult tryReserveCost(String tenantId, double amountUsd, double limit, long ttlMillis) {
        TenantUsageCounters counters = getOrCreateCounters(tenantId);
        synchronized (counters) {
            counters.resetExpiredWindows();
            long generation = counters.tryReserve(amountUsd, limit, ttlMillis);
            if (generation < 0) {
                return CostReservationResult.refused(QuotaCheckResult.denied(
                        String.format("Monthly cost budget ($%.2f) cannot take this call's reservation for tenant '%s'", limit, tenantId)));
            }
            return CostReservationResult.granted(new CostReservation(amountUsd, generation));
        }
    }

    @Override
    public void releaseCost(String tenantId, long generation, double amountUsd) {
        TenantUsageCounters counters = usageMap.get(tenantId);
        if (counters == null) {
            return;
        }
        synchronized (counters) {
            counters.release(generation, amountUsd);
        }
    }

    // ─── Usage Reporting ───

    @Override
    public Map<String, String> reserveAgentSlot(String tenantId, String agentId, String token, Duration ttl) {
        TenantUsageCounters counters = getOrCreateCounters(tenantId);
        synchronized (counters) {
            return counters.reserveAgentSlot(agentId, token, ttl);
        }
    }

    @Override
    public boolean renewAgentSlot(String tenantId, String token, Duration ttl) {
        TenantUsageCounters counters = usageMap.get(tenantId);
        if (counters == null) {
            return false;
        }
        synchronized (counters) {
            return counters.renewAgentSlot(token, ttl);
        }
    }

    @Override
    public Map<String, String> agentSlots(String tenantId) {
        TenantUsageCounters counters = usageMap.get(tenantId);
        if (counters == null) {
            return Map.of();
        }
        synchronized (counters) {
            return counters.agentSlots();
        }
    }

    @Override
    public void releaseAgentSlot(String tenantId, String token) {
        TenantUsageCounters counters = usageMap.get(tenantId);
        if (counters != null) {
            synchronized (counters) {
                counters.releaseAgentSlot(token);
            }
        }
    }

    @Override
    public UsageSnapshot getUsage(String tenantId) {
        TenantUsageCounters counters = usageMap.get(tenantId);
        if (counters == null) {
            return UsageSnapshot.empty(tenantId);
        }
        synchronized (counters) {
            counters.resetExpiredWindows();
            return counters.toSnapshot(tenantId);
        }
    }

    @Override
    public double getMonthlyCost(String tenantId) {
        TenantUsageCounters counters = usageMap.get(tenantId);
        if (counters == null) {
            return 0.0;
        }
        synchronized (counters) {
            counters.resetExpiredWindows();
            return counters.getMonthlyCostUsd();
        }
    }

    @Override
    public void resetUsage(String tenantId) {
        TenantUsageCounters counters = usageMap.get(tenantId);
        if (counters != null) {
            synchronized (counters) {
                counters.resetAll();
            }
            LOGGER.infof("Usage counters reset for tenant '%s'", sanitize(tenantId));
        }
    }

    private TenantUsageCounters getOrCreateCounters(String tenantId) {
        return usageMap.computeIfAbsent(tenantId, k -> new TenantUsageCounters(clock));
    }
}
