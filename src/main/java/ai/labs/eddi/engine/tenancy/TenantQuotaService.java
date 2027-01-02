/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy;

import ai.labs.eddi.engine.org.OrgJobs;
import java.util.concurrent.ConcurrentHashMap;
import java.util.HashMap;
import io.quarkus.scheduler.Scheduled;
import java.util.Map;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.engine.tenancy.model.AgentSlotReservation;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.memory.TenantCostHolds;
import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.tenancy.model.TenantQuota;
import ai.labs.eddi.engine.tenancy.model.UsageSnapshot;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.UUID;
import java.time.Duration;
import java.time.YearMonth;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicLong;
import java.util.List;

/**
 * Tenant quota enforcement engine.
 * <p>
 * Provides <strong>atomic</strong> quota acquisition methods that merge the
 * check ("am I within budget?") and record ("increment the counter") into a
 * single indivisible operation, eliminating TOCTOU races.
 * <p>
 * Single-instance atomicity is guaranteed by the in-memory store's per-tenant
 * locks. Cluster-safe atomicity requires a DB-backed {@link ITenantQuotaStore}
 * that uses storage-level atomic operations.
 * <p>
 * In single-tenant mode, all operations use the default tenant ID.
 */
@ApplicationScoped
public class TenantQuotaService {

    private static final Logger LOGGER = Logger.getLogger(TenantQuotaService.class);

    @Inject
    ITenantQuotaStore quotaStore;

    @Inject
    MeterRegistry meterRegistry;

    @Inject
    ICacheFactory cacheFactory;

    /**
     * Name of the short-TTL cache behind {@link #quotaFor}. Public for the reason
     * {@code GdprComplianceService.RESTRICTION_CACHE_NAME} is:
     * {@code CacheFactory.CACHE_SIZES} keys the sizing on this string and
     * {@code CacheFactoryTest} binds the two, so a rename fails a test instead of
     * silently reverting the cache to the default size.
     */
    public static final String QUOTA_CACHE_NAME = "tenantQuotas";

    /**
     * How long a tenant's quota configuration is reused before it is read again.
     * <p>
     * Short enough that a change made on another cluster node takes effect within
     * seconds, long enough that the configuration is not fetched twice per
     * conversation turn. {@code RestTenantQuota} invalidates explicitly on write,
     * so this only bounds the cross-node case.
     */
    static final Duration QUOTA_CACHE_TTL = Duration.ofSeconds(5);

    /**
     * Quota configuration, cached per tenant.
     * <p>
     * Every gate in this class opened with {@code quotaStore.getQuota(tenantId)},
     * and {@code ConversationService} calls two of them per request — so each turn
     * paid a store round trip (two pooled connection checkouts on PostgreSQL) on
     * the hottest path in the system, usually only to learn that quotas are
     * disabled. Only non-null results are cached: a tenant with no quota row is the
     * "unlimited" case, it is rare once the default tenant is bootstrapped, and a
     * {@code ConcurrentMap} cannot hold a null anyway.
     */
    private ICache<String, TenantQuota> quotaCache;

    /** Bumped on every invalidation; a cache fill publishes only under its own. */
    private final AtomicLong quotaGeneration = new AtomicLong();
    private final Object quotaFillLock = new Object();

    @ConfigProperty(name = "eddi.tenant.default-id", defaultValue = "default")
    String defaultTenantId;

    /**
     * Opt-in hard ceiling: hold a call's maximum cost against the monthly budget
     * before the call, instead of only charging it afterwards. Off by default. See
     * {@code docs/tenant-quotas.md#hard-ceiling-cost-reservation-opt-in}.
     */
    @ConfigProperty(name = "eddi.tenant.quota.cost-reservation.enabled", defaultValue = "false")
    boolean costReservationEnabled;

    /**
     * How long a hold that was never released (its node died mid-turn) may pin the
     * budget before it is dropped.
     */
    @ConfigProperty(name = "eddi.tenant.quota.cost-reservation.ttl", defaultValue = "PT10M")
    Duration costReservationTtl;

    /**
     * Output-token cap assumed for a model call that sets none of its own, when
     * sizing its reservation.
     */
    @ConfigProperty(name = "eddi.tenant.quota.cost-reservation.default-max-output-tokens", defaultValue = "4096")
    int costReservationDefaultMaxOutputTokens;

    // Metrics
    //
    // There is deliberately no aggregate (untagged) counter for denials. A
    // PrometheusMeterRegistry keeps only the first tag-key shape registered
    // under a given name and silently drops every later one — no exception, no
    // warning. Registering "eddi.tenant.quota.denied" with no tags here meant
    // the tagged {tenant, type} increments below never reached /q/metrics at
    // all, so the per-tenant breakdown documented in docs/metrics.md did not
    // exist. Every denial is now recorded once, tagged; the aggregate is
    // sum(rate(eddi_tenant_quota_denied_total[...])) at query time.
    //
    // "eddi.tenant.quota.allowed" has a single untagged shape everywhere and is
    // therefore safe to hold as a field.
    private Counter quotaAllowedCounter;

    @PostConstruct
    void init() {
        quotaAllowedCounter = meterRegistry.counter("eddi.tenant.quota.allowed");
        registerUnavailableCounters();
        quotaCache = cacheFactory.getCache(QUOTA_CACHE_NAME, QUOTA_CACHE_TTL);
        LOGGER.info("Tenant quota service initialized");
    }

    /**
     * CDI constructor.
     */
    public TenantQuotaService() {
    }

    /**
     * Test-only constructor — skips CDI.
     */
    public TenantQuotaService(ITenantQuotaStore quotaStore, MeterRegistry meterRegistry, String defaultTenantId) {
        this.quotaStore = quotaStore;
        this.meterRegistry = meterRegistry;
        this.defaultTenantId = defaultTenantId;
        this.quotaAllowedCounter = meterRegistry.counter("eddi.tenant.quota.allowed");
        registerUnavailableCounters();
        this.cacheFactory = new CacheFactory();
        this.quotaCache = this.cacheFactory.getCache(QUOTA_CACHE_NAME, QUOTA_CACHE_TTL);
    }

    /**
     * The tenant's quota configuration, from the short-TTL cache when possible.
     * <p>
     * Nothing is cached when the store cannot answer — only a non-null result is
     * put — so a refusal is re-derived on the next turn rather than pinned for the
     * TTL.
     *
     * @return the quota, or null when the tenant has none configured
     * @throws QuotaAccountingUnavailableException
     *             when the store could not be reached; every gate below turns that
     *             into a counted {@link QuotaCheckResult}
     */
    private TenantQuota quotaFor(String tenantId) {
        if (tenantId == null || quotaCache == null) {
            return quotaStore.getQuota(tenantId);
        }
        TenantQuota cached = quotaCache.get(tenantId);
        if (cached != null) {
            return cached;
        }
        // A fill that read the store before a concurrent write must not publish its
        // (now stale) value after that write's invalidation: it publishes only if no
        // invalidation happened since it started. Reads stay lock-free.
        long generation = quotaGeneration.get();
        TenantQuota resolved = quotaStore.getQuota(tenantId);
        if (resolved != null) {
            synchronized (quotaFillLock) {
                if (quotaGeneration.get() == generation) {
                    quotaCache.put(tenantId, resolved);
                }
            }
        }
        return resolved;
    }

    /**
     * Store a tenant's quota and make it effective on this node immediately.
     * <p>
     * The enforcement gates read configuration through {@link #QUOTA_CACHE_TTL}, so
     * a write straight to the store would not apply until the entry expired.
     * Writing through here is the supported path; a write made on another cluster
     * node is still bounded by the TTL.
     */
    public void setQuota(TenantQuota quota) {
        quotaStore.setQuota(quota);
        if (quota != null) {
            invalidateQuotaCache(quota.tenantId());
        }
    }

    /**
     * {@link #setQuota}, but only while the stored quota still equals
     * {@code expected} ({@code null}: none stored). Drops the cached entry on
     * success, as {@link #setQuota} does.
     *
     * @return whether the quota was written
     */
    public boolean compareAndSetQuota(TenantQuota expected, TenantQuota next) {
        boolean written = quotaStore.compareAndSetQuota(expected, next);
        if (written) {
            invalidateQuotaCache(next.tenantId());
        }
        return written;
    }

    /**
     * Read a tenant's stored quota configuration straight from the store (no
     * cache): {@code null} when none is stored.
     */
    public TenantQuota readStoredQuota(String tenantId) {
        return quotaStore.getQuota(tenantId);
    }

    /**
     * Forget a tenant's cached quota configuration. Call after any write that did
     * not go through {@link #setQuota}, so the change takes effect on this node
     * immediately rather than after {@link #QUOTA_CACHE_TTL}.
     */
    public void invalidateQuotaCache(String tenantId) {
        if (quotaCache != null && tenantId != null) {
            synchronized (quotaFillLock) {
                quotaGeneration.incrementAndGet();
                quotaCache.remove(tenantId);
            }
        }
    }

    /**
     * The configured {@code eddi.tenant.default-id}: the single-mode quota key.
     * <p>
     * To key a counter for the work at hand, pass it to
     * {@code OrgQuotaKeys.current(String)}, which keys by the bound org in multi
     * mode and counts an unbound caller (plan Phase 1 task 4). On its own it means
     * the default tenant whatever org is bound; {@code OrgQuotaKeyGuardTest} pins
     * the classes that still use it that way.
     */
    public String getDefaultTenantId() {
        return defaultTenantId;
    }

    /**
     * Refuse a request whose tenant configuration could not be read, and count it
     * as the outage it is.
     * <p>
     * {@link ITenantQuotaStore#getQuota} raises
     * {@link QuotaAccountingUnavailableException} rather than returning something,
     * because {@code null} there already means "no quota configured" — i.e.
     * unlimited. Converting it back into a {@link QuotaCheckResult} here keeps
     * every gate's contract intact (callers still branch on {@code allowed()} and
     * {@code accountingUnavailable()}) and routes it through {@link #recordDenial},
     * so the READ half of a store outage lands on
     * {@code eddi.tenant.quota.unavailable} and answers 503 exactly as the WRITE
     * half already did. Before this, whichever call happened to fail first decided
     * the outcome: the read is always first, so an outage exited as an opaque 500
     * (MongoDB) or bypassed enforcement entirely (PostgreSQL), and the wrapped
     * mutators were only reachable in the partial case where reads still worked.
     */
    private QuotaCheckResult quotaUnreadable(String tenantId, String type) {
        QuotaCheckResult result = ITenantQuotaStore.accountingUnavailable();
        recordDenial(result, tenantId, type);
        return result;
    }

    // ─── Atomic Slot Acquisition ───

    /**
     * Atomically acquire a conversation slot for the default tenant. If the daily
     * limit has been reached, returns a denied result. Otherwise, increments the
     * counter and returns OK.
     */
    public QuotaCheckResult acquireConversationSlot() {
        return acquireConversationSlot(defaultTenantId);
    }

    /**
     * Atomically acquire a conversation slot for a specific tenant. If the daily
     * limit has been reached, returns a denied result. Otherwise, increments the
     * counter and returns OK.
     */
    public QuotaCheckResult acquireConversationSlot(String tenantId) {
        TenantQuota quota;
        try {
            quota = quotaFor(tenantId);
        } catch (QuotaAccountingUnavailableException e) {
            return quotaUnreadable(tenantId, "conversation");
        }
        if (quota == null || !quota.enabled()) {
            return QuotaCheckResult.OK;
        }

        int limit = quota.maxConversationsPerDay();
        QuotaCheckResult result = quotaStore.tryIncrementConversations(tenantId, limit);

        if (result.allowed()) {
            quotaAllowedCounter.increment();
            meterRegistry.counter("eddi.tenant.usage.conversations", "tenant", tenantId).increment();
        } else {
            recordDenial(result, tenantId, "conversation");
        }

        return result;
    }

    /**
     * Atomically acquire an API call slot for the default tenant. If the per-minute
     * rate limit has been reached, returns a denied result. Otherwise, increments
     * the counter and returns OK.
     */
    public QuotaCheckResult acquireApiCallSlot() {
        return acquireApiCallSlot(defaultTenantId);
    }

    /**
     * Atomically acquire an API call slot for a specific tenant. If the per-minute
     * rate limit has been reached, returns a denied result. Otherwise, increments
     * the counter and returns OK.
     */
    public QuotaCheckResult acquireApiCallSlot(String tenantId) {
        TenantQuota quota;
        try {
            quota = quotaFor(tenantId);
        } catch (QuotaAccountingUnavailableException e) {
            return quotaUnreadable(tenantId, "api_call");
        }
        if (quota == null || !quota.enabled()) {
            return QuotaCheckResult.OK;
        }

        int limit = quota.maxApiCallsPerMinute();
        QuotaCheckResult result = quotaStore.tryIncrementApiCalls(tenantId, limit);

        if (result.allowed()) {
            quotaAllowedCounter.increment();
            meterRegistry.counter("eddi.tenant.usage.api_calls", "tenant", tenantId).increment();
        } else {
            recordDenial(result, tenantId, "api_call");
        }

        return result;
    }

    // ─── Agent Capacity ───

    /**
     * How long a slot counts after it was made or last extended. This node extends
     * the slots of its running deployments every minute, so one lapses only when
     * its node died or could not reach the store for this long.
     */
    static final Duration AGENT_SLOT_TTL = Duration.ofMinutes(10);

    /**
     * The slots of the deployments running on this node, token to tenant: what
     * {@link #renewHeldAgentSlots} extends. One entry per running deployment.
     */
    private final Map<String, String> heldAgentSlots = new ConcurrentHashMap<>();

    /**
     * First half of the agent limit: announces that {@code agentId} is about to be
     * deployed. The caller then counts the deployed agents, passes the count to
     * {@link #checkAgentQuota} together with
     * {@link AgentSlotReservation#reservedBefore()}, and calls
     * {@link #releaseAgentSlot} once the deployment is recorded, has failed or was
     * refused. Counting <em>after</em> reserving is what makes the limit exact: an
     * earlier deployment is then either still reserved or already deployed.
     * <p>
     * The count itself is not stored. It would drift, because several paths add or
     * remove deployments without passing here — the scheduled re-deploy sweep, the
     * old-version undeploy sweep, teardown tooling, and the lazy re-deploy on first
     * use.
     *
     * @return {@link AgentSlotReservation#NOT_NEEDED}, with nothing written, when
     *         no agent limit applies to the tenant
     */
    public AgentSlotReservation reserveAgentSlot(String tenantId, String agentId) {
        try {
            TenantQuota quota = quotaFor(tenantId);
            if (quota == null || !quota.enabled() || quota.maxAgentsPerTenant() < 0) {
                return AgentSlotReservation.NOT_NEEDED;
            }
            String token = UUID.randomUUID().toString();
            Map<String, String> earlier = quotaStore.reserveAgentSlot(tenantId, agentId, token, AGENT_SLOT_TTL);
            heldAgentSlots.put(token, tenantId);
            return AgentSlotReservation.held(token, earlier);
        } catch (QuotaAccountingUnavailableException e) {
            return AgentSlotReservation.unavailable(quotaUnreadable(tenantId, "agent"));
        }
    }

    /**
     * Extends a slot to {@link #AGENT_SLOT_TTL} from now, if it still counts.
     *
     * @return whether it still counts; one that lapsed is not brought back
     * @throws QuotaAccountingUnavailableException
     *             if the store could not be reached
     */
    public boolean renewAgentSlot(String tenantId, AgentSlotReservation reservation) {
        return quotaStore.renewAgentSlot(tenantId, reservation.token(), AGENT_SLOT_TTL);
    }

    /**
     * Those of {@code earlier} that still count now.
     *
     * @throws QuotaAccountingUnavailableException
     *             if the store could not be reached
     */
    public Map<String, String> stillReserved(String tenantId, Map<String, String> earlier) {
        if (earlier.isEmpty()) {
            return earlier;
        }
        Map<String, String> still = new HashMap<>(earlier);
        still.keySet().retainAll(quotaStore.agentSlots(tenantId).keySet());
        return still;
    }

    @Scheduled(every = "1m", delayed = "1m", identity = "tenant-agent-slot-renewal", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void renewHeldAgentSlotsOnSchedule() {
        OrgJobs.run("job:TenantQuotaService.renewHeldAgentSlotsOnSchedule", this::renewHeldAgentSlots);
    }

    /**
     * Extends the slot of every deployment running on this node: one job for all of
     * them, however many there are. A slot that lapsed is left alone; its
     * deployment asks for a new one before the agent goes into service.
     */
    public void renewHeldAgentSlots() {
        heldAgentSlots.forEach((token, tenantId) -> {
            try {
                if (!quotaStore.renewAgentSlot(tenantId, token, AGENT_SLOT_TTL)) {
                    heldAgentSlots.remove(token);
                }
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not extend an agent slot of tenant '%s'; trying again in a minute: %s", LogSanitizer.sanitize(tenantId),
                        LogSanitizer.sanitize(e.getMessage()));
            }
        });
    }

    /**
     * Gives a slot back. Never throws: a slot that cannot be released stops
     * counting after {@link #AGENT_SLOT_TTL}.
     */
    public void releaseAgentSlot(String tenantId, AgentSlotReservation reservation) {
        if (!reservation.isHeld()) {
            return;
        }
        heldAgentSlots.remove(reservation.token());
        try {
            quotaStore.releaseAgentSlot(tenantId, reservation.token());
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not release an agent slot of tenant '%s'; it stops counting after %s: %s", LogSanitizer.sanitize(tenantId),
                    AGENT_SLOT_TTL, LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * Second half of the agent limit: whether one MORE distinct agent fits into
     * {@link TenantQuota#maxAgentsPerTenant()}. See {@link #reserveAgentSlot}.
     * <p>
     * Like {@code checkCostBudget}, this does NOT increment
     * {@code quotaAllowedCounter} on the happy path — that counter is documented as
     * counting slot acquisitions only.
     *
     * @param deployedAgents
     *            number of distinct agent ids currently deployed for this tenant,
     *            excluding the agent being deployed
     * @param agentsBeingDeployed
     *            number of further distinct agent ids reserved before it and not
     *            deployed yet
     */
    public QuotaCheckResult checkAgentQuota(String tenantId, int deployedAgents, int agentsBeingDeployed) {
        TenantQuota quota;
        try {
            quota = quotaFor(tenantId);
        } catch (QuotaAccountingUnavailableException e) {
            return quotaUnreadable(tenantId, "agent");
        }
        if (quota == null || !quota.enabled()) {
            return QuotaCheckResult.OK;
        }

        int limit = quota.maxAgentsPerTenant();
        if (limit >= 0 && deployedAgents + agentsBeingDeployed >= limit) {
            meterRegistry.counter("eddi.tenant.quota.denied", "tenant", tenantId, "type", "agent").increment();
            String reason = agentLimitReason(limit, deployedAgents, agentsBeingDeployed);
            LOGGER.warnf("Tenant '%s': %s", LogSanitizer.sanitize(tenantId), reason);
            return QuotaCheckResult.denied(reason);
        }

        return QuotaCheckResult.OK;
    }

    /** Says what is in use, and the one step that helps in that situation. */
    private static String agentLimitReason(int limit, int deployed, int beingDeployed) {
        if (deployed >= limit) {
            return "Agent limit reached: %d of %d allowed agents are in use. Undeploy an agent you no longer need, or ask an administrator to raise the limit (maxAgentsPerTenant)."
                    .formatted(deployed, limit);
        }
        return "Agent limit reached: %d of %d allowed agents are in use and %d more are being deployed right now. Try again in a minute; if it is still refused, undeploy an agent or ask an administrator to raise the limit (maxAgentsPerTenant)."
                .formatted(deployed, limit, beingDeployed);
    }

    /**
     * The agent gate's answer when the caller could not count the deployed agents:
     * {@code OK} when no agent limit applies to the tenant (no quota, a disabled
     * one, or an unlimited {@code maxAgentsPerTenant}), otherwise a refusal flagged
     * {@code accountingUnavailable} and counted on
     * {@code eddi.tenant.quota.unavailable{type=agent}} — an unknown count must not
     * admit a deploy past a limit that is in force.
     */
    public QuotaCheckResult agentCountUnavailable(String tenantId) {
        TenantQuota quota;
        try {
            quota = quotaFor(tenantId);
        } catch (QuotaAccountingUnavailableException e) {
            return quotaUnreadable(tenantId, "agent");
        }
        if (quota == null || !quota.enabled() || quota.maxAgentsPerTenant() < 0) {
            return QuotaCheckResult.OK;
        }
        return quotaUnreadable(tenantId, "agent");
    }

    // ─── Cost Budget ───

    /**
     * Read-only pre-call gate: checks whether the monthly cost budget has been
     * exceeded. Does NOT add any cost — this is a "can I proceed?" check used
     * before an LLM call whose cost is not yet known.
     * <p>
     * Note: unlike {@code acquire*Slot()}, this method does NOT increment
     * {@code quotaAllowedCounter} on the happy path — it is a read-only gate, not
     * an acquisition. The {@code quota.allowed} metric only counts slot
     * acquisitions.
     * <p>
     * Called before every tool call ({@code ToolLoopRunner}) and once before the
     * model phase of every LLM task ({@code LlmSpendGate}). It denies once the
     * month's metered cost — written by {@link #recordCost} from
     * {@code TurnCostMeter} at every turn-settle point and from Dream runs —
     * reaches {@link TenantQuota#maxMonthlyCostUsd()}. Only priced spend is
     * metered, so a deployment whose models carry no prices never reaches it.
     */
    public QuotaCheckResult checkCostBudget(String tenantId) {
        return checkCostBudget(tenantId, 0.0);
    }

    /**
     * Whether {@code tenantId} has a monthly dollar budget in force — what the
     * strict unpriced-call policy ({@code REFUSE_WHEN_BUDGETED}) asks. A store that
     * cannot answer counts as budgeted: the stricter reading.
     */
    public boolean hasCostBudget(String tenantId) {
        try {
            TenantQuota quota = quotaFor(tenantId);
            return quota != null && quota.enabled() && quota.maxMonthlyCostUsd() >= 0;
        } catch (QuotaAccountingUnavailableException e) {
            return true;
        }
    }

    /**
     * What is left of the tenant's monthly dollar budget (never negative), or empty
     * when none is in force. Read-only, for callers that size their own ceiling
     * against it (team budgets).
     *
     * @throws QuotaAccountingUnavailableException
     *             when the quota or its counter cannot be read -- the caller
     *             decides how to fail, this never answers "unlimited" for an outage
     */
    public OptionalDouble remainingCostUsd(String tenantId) {
        TenantQuota quota = quotaFor(tenantId);
        if (quota == null || !quota.enabled() || quota.maxMonthlyCostUsd() < 0) {
            return OptionalDouble.empty();
        }
        return OptionalDouble.of(Math.max(0.0, quota.maxMonthlyCostUsd() - quotaStore.getMonthlyCost(tenantId)));
    }

    /**
     * {@link #checkCostBudget(String)} with spend the caller has made but the
     * monthly counter has not seen yet. The counter is charged when a turn settles
     * ({@code TurnCostMeter}), so a paid call later in the same turn — a re-ask, a
     * reprompt, a second LLM task — compared against the counter alone would pass
     * however much the turn has already spent. {@code pendingUsd} is that unsettled
     * amount; a non-finite or negative value counts as none.
     */
    public QuotaCheckResult checkCostBudget(String tenantId, double pendingUsd) {
        double pending = Double.isFinite(pendingUsd) && pendingUsd > 0.0 ? pendingUsd : 0.0;
        TenantQuota quota;
        try {
            quota = quotaFor(tenantId);
        } catch (QuotaAccountingUnavailableException e) {
            return quotaUnreadable(tenantId, "cost");
        }
        if (quota == null || !quota.enabled()) {
            return QuotaCheckResult.OK;
        }

        double currentCost;
        try {
            currentCost = quotaStore.getMonthlyCost(tenantId) + pending;
        } catch (QuotaAccountingUnavailableException e) {
            // Fail closed, as a result rather than an exception: every caller turns a
            // refusal into a deterministic answer (the LLM task's fallback, a tool error
            // result, Dream stopping), and none of them is inside a guard for a throw.
            return quotaUnreadable(tenantId, "cost");
        }
        double limit = quota.maxMonthlyCostUsd();
        if (limit >= 0 && currentCost >= limit) {
            meterRegistry.counter("eddi.tenant.quota.denied", "tenant", tenantId, "type", "cost").increment();
            String reason = String.format("Monthly cost budget ($%.2f) exceeded for tenant '%s'", limit, tenantId);
            LOGGER.warn(reason);
            return QuotaCheckResult.denied(reason);
        }

        return QuotaCheckResult.OK;
    }

    /**
     * Post-call accounting: atomically adds the actual cost incurred and checks
     * whether the budget has been exceeded. Use the returned result to decide
     * whether to block subsequent calls or emit metrics.
     * <p>
     * Callers: {@code TurnCostMeter} (the priced spend of every settled
     * conversation turn, metered once per step) and {@code DreamService} (priced
     * consolidation calls, which run outside any conversation). The cost is always
     * added, even past the budget — the spend already happened; a denied result
     * only tells the caller the budget is now exhausted, and the pre-call gate
     * ({@link #checkCostBudget}) is what stops the next call. Callers must not fail
     * the work that already ran over a denied or unavailable result.
     * <p>
     * Note: internally calls {@link ITenantQuotaStore#tryAddCost}, which also rolls
     * an expired monthly window (the in-memory store resets the minute and day
     * windows too). This is harmless (lazy reset is idempotent), but means this
     * method has broader side effects than its name suggests.
     */
    public QuotaCheckResult recordCost(String tenantId, double cost) {
        TenantQuota quota;
        try {
            quota = quotaFor(tenantId);
        } catch (QuotaAccountingUnavailableException e) {
            return quotaUnreadable(tenantId, "cost");
        }
        if (quota == null || !quota.enabled()) {
            return QuotaCheckResult.OK;
        }

        double limit = quota.maxMonthlyCostUsd();
        QuotaCheckResult result = quotaStore.tryAddCost(tenantId, cost, limit);
        meterRegistry.counter("eddi.tenant.usage.cost", "tenant", tenantId).increment(cost);

        if (!result.allowed()) {
            recordDenial(result, tenantId, "cost");
        }

        return result;
    }

    /**
     * {@link #recordCost} for a charge that may be posted more than once: the
     * tenant's counter for {@code month} takes {@code chargeId} once. A month the
     * counter has already left takes nothing ({@link CostPosting#PERIOD_CLOSED}). A
     * tenant without an enabled quota has no counter
     * ({@link CostPosting#NO_COUNTER}).
     * <p>
     * Does not move {@code eddi.tenant.usage.cost}: only the caller knows when a
     * charge posted several times is settled, and then calls
     * {@link #countSettledCost}.
     */
    public CostPosting recordCostOnce(String tenantId, String chargeId, YearMonth month, double cost) {
        TenantQuota quota;
        try {
            quota = quotaFor(tenantId);
        } catch (QuotaAccountingUnavailableException e) {
            quotaUnreadable(tenantId, "cost");
            return CostPosting.UNAVAILABLE;
        }
        if (quota == null || !quota.enabled()) {
            return CostPosting.NO_COUNTER;
        }
        CostPosting posting = quotaStore.tryAddCostOnce(tenantId, chargeId, month, cost, quota.maxMonthlyCostUsd());
        if (posting == CostPosting.RECORDED_OVER_BUDGET) {
            recordDenial(QuotaCheckResult.denied("Monthly cost budget exceeded"), tenantId, "cost");
        } else if (posting == CostPosting.UNAVAILABLE) {
            recordDenial(ITenantQuotaStore.accountingUnavailable(), tenantId, "cost");
        }
        return posting;
    }

    /**
     * Adds a charge the counter holds to {@code eddi.tenant.usage.cost}. Call it
     * once per charge, when it is settled, whichever of its postings was the one
     * that added it.
     */
    public void countSettledCost(String tenantId, double cost) {
        meterRegistry.counter("eddi.tenant.usage.cost", "tenant", tenantId).increment(cost);
    }

    // ─── Hard ceiling: cost reservations ───

    /** Whether the deployment turned reservations on at all (a cheap flag read). */
    public boolean costReservationEnabled() {
        return costReservationEnabled;
    }

    /** Output-token cap to size a reservation with when the model sets none. */
    public int costReservationDefaultMaxOutputTokens() {
        return costReservationDefaultMaxOutputTokens > 0 ? costReservationDefaultMaxOutputTokens : 4096;
    }

    /** Test hook; production configures these through the properties above. */
    void configureCostReservation(boolean enabled, Duration ttl, int defaultMaxOutputTokens) {
        this.costReservationEnabled = enabled;
        this.costReservationTtl = ttl;
        this.costReservationDefaultMaxOutputTokens = defaultMaxOutputTokens;
    }

    /**
     * Holds {@code maxUsd} — the most a call can cost — against the monthly budget
     * so it cannot be overshot by the call that crosses it, nor by calls running at
     * the same time on any node. Refused when {@code cost so far + everything held
     * + maxUsd} would pass the limit; a store that cannot answer refuses too (fail
     * closed). Gives {@link CostReservationResult#notNeeded()} when reservations
     * are off, the tenant has no enabled budget, or the amount is zero — then the
     * ordinary read-only gate is the only check.
     * <p>
     * The hold stays until {@link #releaseReservation} — callers hold it until the
     * turn is charged ({@code TurnCostMeter}) so the spend is never unaccounted for
     * in between.
     */
    public CostReservationResult reserveCost(String tenantId, double maxUsd) {
        if (!costReservationEnabled || maxUsd <= 0.0) {
            return CostReservationResult.notNeeded();
        }
        if (!Double.isFinite(maxUsd)) {
            // Not a number, or too large for one: more than any budget, not nothing.
            maxUsd = Double.MAX_VALUE;
        }
        TenantQuota quota;
        try {
            quota = quotaFor(tenantId);
        } catch (QuotaAccountingUnavailableException e) {
            countReservation("unavailable");
            return CostReservationResult.refused(quotaUnreadable(tenantId, "cost"));
        }
        if (quota == null || !quota.enabled() || quota.maxMonthlyCostUsd() < 0) {
            return CostReservationResult.notNeeded();
        }
        CostReservationResult result;
        try {
            result = quotaStore.tryReserveCost(tenantId, maxUsd, quota.maxMonthlyCostUsd(), reservationTtlMillis());
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Reserving cost for tenant '%s' failed — refusing the call (fail closed)", tenantId);
            countReservation("unavailable");
            return CostReservationResult.refused(quotaUnreadable(tenantId, "cost"));
        }
        if (result.granted()) {
            countReservation("reserved");
            meterRegistry.counter("eddi.tenant.cost.reservation.usd", "direction", "held").increment(maxUsd);
        } else if (result.check().accountingUnavailable()) {
            countReservation("unavailable");
            recordDenial(result.check(), tenantId, "cost");
        } else {
            countReservation("refused");
            recordDenial(result.check(), tenantId, "cost");
        }
        return result;
    }

    /**
     * Gives back {@code amountUsd} of a hold. Never throws: a release that fails is
     * counted and the hold falls away at its TTL, which is the safe side (the
     * budget is under-used for a few minutes, never overspent).
     */
    public void releaseReservation(String tenantId, long generation, double amountUsd) {
        if (!(amountUsd > 0.0) || !Double.isFinite(amountUsd)) {
            return;
        }
        try {
            quotaStore.releaseCost(tenantId, generation, amountUsd);
            meterRegistry.counter("eddi.tenant.cost.reservation.usd", "direction", "released").increment(amountUsd);
        } catch (RuntimeException e) {
            countReservation("release_failed");
            LOGGER.warnf("Releasing a $%.6f cost hold for tenant '%s' failed (%s); it expires after %s", amountUsd, tenantId, e.getMessage(),
                    costReservationTtl);
        }
    }

    /**
     * Reserves {@code maxUsd} for one call and records the hold on the turn's
     * {@code holds}, so it is shrunk and released with the turn.
     *
     * @return the check to act on: allowed (held, or nothing needed), or the
     *         refusal — over budget, or the store could not answer
     */
    public QuotaCheckResult holdForCall(String tenantId, TenantCostHolds holds, double maxUsd) {
        CostReservationResult result = reserveCost(tenantId, maxUsd);
        if (result.granted() && holds != null) {
            holds.add(result.reservation().generation(), result.reservation().amountUsd());
        } else if (result.granted()) {
            // No place to record it: give it straight back rather than leak it.
            releaseReservation(tenantId, result.reservation().generation(), result.reservation().amountUsd());
        }
        return result.check();
    }

    /** Lowers the turn's holds to {@code keepUsd} and gives the rest back. */
    public void shrinkHolds(String tenantId, TenantCostHolds holds, double keepUsd) {
        if (holds == null || !costReservationEnabled) {
            return;
        }
        for (TenantCostHolds.Hold hold : holds.shrinkTo(keepUsd)) {
            releaseReservation(tenantId, hold.generation(), hold.amountUsd());
        }
    }

    /** Gives back everything the turn holds — after its cost has been charged. */
    public void releaseHolds(String tenantId, TenantCostHolds holds) {
        if (holds == null) {
            return;
        }
        for (TenantCostHolds.Hold hold : holds.drain()) {
            releaseReservation(tenantId, hold.generation(), hold.amountUsd());
        }
    }

    private long reservationTtlMillis() {
        return costReservationTtl != null && !costReservationTtl.isNegative() && !costReservationTtl.isZero()
                ? costReservationTtl.toMillis()
                : Duration.ofMinutes(10).toMillis();
    }

    private void countReservation(String outcome) {
        meterRegistry.counter("eddi.tenant.cost.reservation", "outcome", outcome).increment();
    }

    /**
     * The {@code type} tags {@link #recordDenial} uses for a store that cannot
     * answer — one per gate, the deploy gate's {@code agent} included.
     */
    private static final List<String> UNAVAILABLE_TYPES = List.of("conversation", "api_call", "agent", "cost");

    /**
     * Registers {@code eddi.tenant.quota.unavailable} at 0 for the default tenant.
     * <p>
     * A counter created by its first increment is first scraped at 1, and
     * Prometheus' {@code increase()} cannot see an increment it never saw the
     * counter without — so the very first store outage, the one alert
     * {@code EddiQuotaStoreUnavailable} exists for, never fired. Other tenants'
     * series still appear on their first refusal; the docs say so.
     */
    private void registerUnavailableCounters() {
        for (String type : UNAVAILABLE_TYPES) {
            meterRegistry.counter("eddi.tenant.quota.unavailable", "tenant", defaultTenantId, "type", type);
        }
    }

    /**
     * Count a refused request on the metric that describes what actually happened.
     * <p>
     * A store that cannot answer refuses the request for safety, which is right,
     * but it is not a quota breach. Counting it on {@code eddi.tenant.quota.denied}
     * made an accounting outage indistinguishable from a tenant burning through its
     * allowance — the graph an operator uses to decide whether to raise a limit
     * spiked for a database problem — and the WARN level buried an infrastructure
     * fault among ordinary rate-limit noise. {@code eddi.tenant.quota.unavailable}
     * carries the same {tenant, type} tags, so a dashboard can show them side by
     * side.
     */
    private void recordDenial(QuotaCheckResult result, String tenantId, String type) {
        if (result.accountingUnavailable()) {
            meterRegistry.counter("eddi.tenant.quota.unavailable", "tenant", tenantId, "type", type).increment();
            LOGGER.error(result.reason());
            return;
        }
        meterRegistry.counter("eddi.tenant.quota.denied", "tenant", tenantId, "type", type).increment();
        LOGGER.warn(result.reason());
    }

    // ─── Usage Reporting ───

    /**
     * Get usage snapshot for a tenant.
     */
    public UsageSnapshot getUsage(String tenantId) {
        return quotaStore.getUsage(tenantId);
    }

    /**
     * Reset all usage counters for a tenant.
     */
    public void resetUsage(String tenantId) {
        quotaStore.resetUsage(tenantId);
    }
}
