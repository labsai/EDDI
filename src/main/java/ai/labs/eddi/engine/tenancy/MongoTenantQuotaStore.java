/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy;

import static ai.labs.eddi.engine.tenancy.ITenantQuotaStore.accountingUnavailable;

import java.util.HashMap;
import java.util.Map;
import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.tenancy.model.TenantQuota;
import ai.labs.eddi.engine.tenancy.model.UsageSnapshot;
import ai.labs.eddi.utils.LogSanitizer;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * MongoDB-backed tenant quota store. Uses {@code findOneAndUpdate} for atomic
 * counter operations — safe for multi-instance deployments.
 * <p>
 * Collections:
 * <ul>
 * <li>{@code tenant_quotas} — quota configuration (limits, enabled flag)</li>
 * <li>{@code tenant_usage} — usage counters in wall-clock-aligned windows
 * (daily conversations, per-minute API calls, monthly cost)</li>
 * <li>{@code tenant_charge_ids} — ids of charges already counted, moved out of
 * {@code tenant_usage} in batches, see {@link #tryAddCostOnce}</li>
 * </ul>
 * <p>
 * <strong>Document identity:</strong> {@code tenant_usage} holds exactly ONE
 * document per tenant, carrying all three counters (daily conversations,
 * per-minute API calls, monthly cost), guarded by a unique index on
 * {@code tenantId}. Every write that may insert therefore filters on
 * {@code tenantId} and nothing else — see {@link #ensureUsageDocument(String)}.
 * Mixing a window predicate ({@code dayStart} / {@code minuteStart} /
 * {@code costMonth}) into an upsert filter would make the filter miss the
 * existing document and attempt a second insert, which the unique index rejects
 * with an E11000 duplicate-key error.
 *
 * @since 6.0.0
 */
@DefaultBean
@ApplicationScoped
public class MongoTenantQuotaStore implements ITenantQuotaStore {

    private static final Logger LOGGER = Logger.getLogger(MongoTenantQuotaStore.class);
    private static final String QUOTAS_COLLECTION = "tenant_quotas";
    private static final String USAGE_COLLECTION = "tenant_usage";

    private static final String FIELD_TENANT_ID = "tenantId";
    private static final String FIELD_CONVERSATIONS_TODAY = "conversationsToday";
    private static final String FIELD_DAY_START = "dayStart";
    private static final String FIELD_API_CALLS_THIS_MINUTE = "apiCallsThisMinute";
    private static final String FIELD_MINUTE_START = "minuteStart";
    private static final String FIELD_MONTHLY_COST = "monthlyCostUsd";
    private static final String FIELD_COST_MONTH = "costMonth";
    /** The ids of the charges {@link #tryAddCostOnce} added last. */
    private static final String FIELD_CHARGES = "chargeIds";
    /** How often ids were moved out of {@link #FIELD_CHARGES}. */
    private static final String FIELD_CHARGE_MOVES = "chargeMoves";
    /** About {@link #MAX_IDS_IN_USAGE} ids, of no use to a reader. */
    private static final Bson WITHOUT_CHARGES = Projections.exclude(FIELD_CHARGES);
    private static final String FIELD_RESERVED_USD = "reservedUsd";
    private static final String FIELD_RESERVED_SINCE = "reservedSince";
    private static final String FIELD_RESERVED_LAST_AT = "reservedLastAt";

    /** Agents being deployed: {@code [{token, agentId, expiresAt}]}. */
    private static final String FIELD_AGENT_SLOTS = "agentSlots";
    private static final String FIELD_SLOT_TOKEN = "token";
    private static final String FIELD_SLOT_AGENT = "agentId";
    private static final String FIELD_SLOT_EXPIRES = "expiresAt";

    static final String CHARGE_IDS_COLLECTION = "tenant_charge_ids";
    private static final String FIELD_BATCH_IDS = "ids";
    private static final String FIELD_BATCH_EXPIRES = "expiresAt";
    /** Past this many ids in the usage document the oldest are moved out. */
    static final int MAX_IDS_IN_USAGE = 1_000;
    /** How many ids one move takes. */
    static final int IDS_PER_MOVE = 500;
    /** How long after a failed attempt an index is tried again. */
    static final Duration INDEX_RETRY = Duration.ofMinutes(1);

    private final MongoCollection<Document> quotas;
    private final MongoCollection<Document> usage;
    private final MongoCollection<Document> movedChargeIds;
    /** Whether {@code tenant_usage} is known to hold one document per tenant. */
    private volatile boolean usageUnique;
    private volatile long nextIndexAttemptAt;
    private volatile boolean movedIdsIndexed;

    /**
     * The source of "now" for every rolling window.
     * <p>
     * A field rather than {@code Instant.now()} at each use because the windows are
     * wall-clock aligned — {@code truncatedTo(MINUTES)}, {@code truncatedTo(DAYS)},
     * {@code YearMonth.now()} — so a test that increments a counter twice is
     * asserting that both calls landed in the same window, and nothing made that
     * true. Two calls milliseconds apart straddle a minute boundary roughly once
     * every six hundred runs, and the counter reads 1 where the test expects 2.
     * That is not a rare correctness question, it is a rare scheduling one, and it
     * failed CI.
     * <p>
     * Production always gets {@link Clock#systemUTC()}. Only tests pass anything
     * else.
     */
    private final Clock clock;

    @Inject
    public MongoTenantQuotaStore(MongoDatabase database,
            @ConfigProperty(name = "eddi.tenant.default-id", defaultValue = "default") String defaultTenantId,
            @ConfigProperty(name = "eddi.tenant.quota.enabled", defaultValue = "false") boolean enabled,
            @ConfigProperty(name = "eddi.tenant.quota.max-conversations-per-day", defaultValue = "-1") int maxConvPerDay,
            @ConfigProperty(name = "eddi.tenant.quota.max-agents-per-tenant", defaultValue = "-1") int maxAgents,
            @ConfigProperty(name = "eddi.tenant.quota.max-api-calls-per-minute", defaultValue = "-1") int maxApiCalls,
            @ConfigProperty(name = "eddi.tenant.quota.max-monthly-cost-usd", defaultValue = "-1") double maxCost) {

        this.quotas = database.getCollection(QUOTAS_COLLECTION);
        this.usage = database.getCollection(USAGE_COLLECTION);
        this.movedChargeIds = database.getCollection(CHARGE_IDS_COLLECTION);
        this.clock = Clock.systemUTC();

        ensureUniqueTenantIdIndex(quotas, QUOTAS_COLLECTION);
        usageIsUnique();

        // Bootstrap default tenant quota if none exists (parity with
        // InMemoryTenantQuotaStore).
        // Uses $setOnInsert so an existing quota is never overwritten, even under
        // races.
        Document existing = quotas.findOneAndUpdate(
                Filters.eq("tenantId", defaultTenantId),
                Updates.combine(
                        Updates.setOnInsert("tenantId", defaultTenantId),
                        Updates.setOnInsert("maxConversationsPerDay", maxConvPerDay),
                        Updates.setOnInsert("maxAgentsPerTenant", maxAgents),
                        Updates.setOnInsert("maxApiCallsPerMinute", maxApiCalls),
                        Updates.setOnInsert("maxMonthlyCostUsd", maxCost),
                        Updates.setOnInsert("enabled", enabled)),
                new FindOneAndUpdateOptions().upsert(true));
        LOGGER.infof("Ensured default tenant quota exists: tenantId=%s, enabled=%s, maxConv=%d, maxAgents=%d, maxApi=%d, maxCost=%.2f",
                defaultTenantId, enabled, maxConvPerDay, maxAgents, maxApiCalls, maxCost);
        // findOneAndUpdate returns the document as it was BEFORE the upsert, so a
        // non-null result means the row already existed and $setOnInsert did
        // nothing. See TenantQuotaBootstrapCheck for why an operator has to be told
        // rather than silently overridden.
        if (existing != null) {
            TenantQuotaBootstrapCheck.warnIfStoredQuotaDiffersFromConfig(toQuota(existing),
                    new TenantQuota(defaultTenantId, maxConvPerDay, maxAgents, maxApiCalls, maxCost, enabled));
        }
    }

    /**
     * Test-only constructor — no CDI injection, no bootstrap.
     */
    MongoTenantQuotaStore(MongoDatabase database) {
        this(database, Clock.systemUTC());
    }

    /**
     * Test-only constructor taking the clock, so a test can pin "now".
     * <p>
     * A fixed clock is the difference between asserting that two increments landed
     * in one window and hoping they did. Tests that need a window to expire set the
     * stored {@code dayStart}/{@code minuteStart} to a stale value directly, which
     * is both deterministic and closer to what the rollover path actually reads.
     */
    public MongoTenantQuotaStore(MongoDatabase database, Clock clock) {
        this.quotas = database.getCollection(QUOTAS_COLLECTION);
        this.usage = database.getCollection(USAGE_COLLECTION);
        this.movedChargeIds = database.getCollection(CHARGE_IDS_COLLECTION);
        this.clock = clock;

        ensureUniqueTenantIdIndex(quotas, QUOTAS_COLLECTION);
        usageIsUnique();
    }

    /**
     * Creates the unique {@code tenantId} index, tolerating failure.
     * <p>
     * A deployment that ran an earlier build with quotas enabled may already hold
     * duplicate {@code tenantId} rows (they were produced by upserts whose filter
     * pinned a rolling window, so they could miss the existing document). Index
     * creation then fails, and an unguarded {@code createIndex} would take down
     * bean construction — and with it application startup. Every write that can
     * insert filters on {@code tenantId} alone, so for the limits the index is a
     * safety net, not a precondition: log loudly and carry on. Only
     * {@link #tryAddCostOnce} cannot do without it.
     *
     * @return whether the index is there
     */
    private static boolean ensureUniqueTenantIdIndex(MongoCollection<Document> collection, String collectionName) {
        try {
            collection.createIndex(new Document(FIELD_TENANT_ID, 1), new IndexOptions().unique(true));
            return true;
        } catch (RuntimeException e) {
            LOGGER.errorf("Could not create the unique tenantId index on '%s'. The collection most likely contains "
                    + "duplicate tenantId documents written by an earlier build; remove the duplicates. "
                    + "Quota limits continue to work without the index. %s", collectionName, LogSanitizer.sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * Whether {@code tenant_usage} holds one document per tenant for certain. With
     * two, a charge posted again would find the one that does not know it. A failed
     * index build is tried again every {@link #INDEX_RETRY}.
     */
    private boolean usageIsUnique() {
        if (usageUnique) {
            return true;
        }
        synchronized (this) {
            long now = clock.millis();
            if (!usageUnique && now >= nextIndexAttemptAt) {
                nextIndexAttemptAt = now + INDEX_RETRY.toMillis();
                usageUnique = ensureUniqueTenantIdIndex(usage, USAGE_COLLECTION);
                if (!usageUnique) {
                    LOGGER.errorf("Charges of background model calls cannot be added to a tenant's monthly cost until '%s' has its "
                            + "unique tenantId index: they wait in the spend outbox. The index is tried again every %d s; no restart is "
                            + "needed.", USAGE_COLLECTION, INDEX_RETRY.toSeconds());
                }
            }
            return usageUnique;
        }
    }

    // ─── Quota Configuration ───

    /**
     * Fails closed and <em>honestly</em> on a driver error, exactly like the three
     * mutators below.
     * <p>
     * This is the first store call every gate in {@code TenantQuotaService} makes,
     * so on a real outage it is the one that throws — the mutators are never
     * reached. Left unwrapped, a {@code MongoTimeoutException} travelled through
     * {@code TenantQuotaService} (which does not catch) into
     * {@code ConversationService}'s generic handler and out as an opaque 500, with
     * no tick on {@code eddi.tenant.quota.unavailable} and nothing on the dashboard
     * panel that promises it. Wrapping only the write half therefore covered just
     * the partial outage where reads succeed and writes fail.
     * <p>
     * A {@code null} return cannot carry the outage: it already means "no quota
     * configured for this tenant", which the service treats as unlimited. Hence the
     * exception — see {@link QuotaAccountingUnavailableException}.
     */
    @Override
    public TenantQuota getQuota(String tenantId) {
        try {
            Document doc = quotas.find(Filters.eq("tenantId", tenantId)).first();
            return doc != null ? toQuota(doc) : null;
        } catch (MongoException e) {
            LOGGER.errorf("Failed to read quota for tenant '%s': %s",
                    LogSanitizer.sanitize(tenantId), LogSanitizer.sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    @Override
    public void setQuota(TenantQuota quota) {
        quotas.findOneAndUpdate(
                Filters.eq("tenantId", quota.tenantId()),
                Updates.combine(
                        Updates.set("tenantId", quota.tenantId()),
                        Updates.set("maxConversationsPerDay", quota.maxConversationsPerDay()),
                        Updates.set("maxAgentsPerTenant", quota.maxAgentsPerTenant()),
                        Updates.set("maxApiCallsPerMinute", quota.maxApiCallsPerMinute()),
                        Updates.set("maxMonthlyCostUsd", quota.maxMonthlyCostUsd()),
                        Updates.set("enabled", quota.enabled())),
                new FindOneAndUpdateOptions().upsert(true));
    }

    /**
     * Atomic against any other writer: the update is filtered on every stored field
     * of the document that was compared, so a write in between matches nothing. A
     * field the stored document lacks (an older document read with its default) is
     * matched as absent.
     */
    @Override
    public boolean compareAndSetQuota(TenantQuota expected, TenantQuota next) {
        try {
            Document current = quotas.find(Filters.eq("tenantId", next.tenantId())).first();
            if (expected == null) {
                if (current != null) {
                    return false;
                }
                // Keyed on tenantId alone, like every other write here that may insert: a
                // writer that lost the race matches the winner's document, changes nothing
                // ($setOnInsert) and reports false. Only an actual insert is a success.
                return quotas.updateOne(Filters.eq("tenantId", next.tenantId()), Updates.combine(
                        Updates.setOnInsert("tenantId", next.tenantId()),
                        Updates.setOnInsert("maxConversationsPerDay", next.maxConversationsPerDay()),
                        Updates.setOnInsert("maxAgentsPerTenant", next.maxAgentsPerTenant()),
                        Updates.setOnInsert("maxApiCallsPerMinute", next.maxApiCallsPerMinute()),
                        Updates.setOnInsert("maxMonthlyCostUsd", next.maxMonthlyCostUsd()),
                        Updates.setOnInsert("enabled", next.enabled())),
                        new UpdateOptions().upsert(true)).getUpsertedId() != null;
            }
            if (current == null || !expected.equals(toQuota(current))) {
                return false;
            }
            List<Bson> filters = new ArrayList<>();
            filters.add(Filters.eq("_id", current.get("_id")));
            for (String field : List.of("maxConversationsPerDay", "maxAgentsPerTenant", "maxApiCallsPerMinute", "maxMonthlyCostUsd", "enabled")) {
                filters.add(current.containsKey(field) ? Filters.eq(field, current.get(field)) : Filters.exists(field, false));
            }
            return quotas.updateOne(Filters.and(filters), Updates.combine(
                    Updates.set("maxConversationsPerDay", next.maxConversationsPerDay()),
                    Updates.set("maxAgentsPerTenant", next.maxAgentsPerTenant()),
                    Updates.set("maxApiCallsPerMinute", next.maxApiCallsPerMinute()),
                    Updates.set("maxMonthlyCostUsd", next.maxMonthlyCostUsd()),
                    Updates.set("enabled", next.enabled()))).getMatchedCount() == 1;
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return false;
            }
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        } catch (MongoException e) {
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    @Override
    public List<TenantQuota> listQuotas() {
        List<TenantQuota> result = new ArrayList<>();
        try {
            for (Document doc : quotas.find()) {
                result.add(toQuota(doc));
            }
        } catch (MongoException e) {
            LOGGER.errorf("Failed to list quotas: %s", LogSanitizer.sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(NOT_READ, e);
        }
        return result;
    }

    @Override
    public void deleteQuota(String tenantId) {
        try {
            quotas.deleteOne(Filters.eq("tenantId", tenantId));
            usage.deleteOne(Filters.eq("tenantId", tenantId));
        } catch (MongoException e) {
            LOGGER.errorf("Failed to delete quota for tenant '%s': %s", LogSanitizer.sanitize(tenantId), LogSanitizer.sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(NOT_CHANGED, e);
        }
    }

    // ─── Atomic Usage Operations ───
    //
    // All three mutating operations share the same three-step shape:
    //
    // 1. FAST PATH — one conditional findOneAndUpdate (window current AND under
    // limit) with NO upsert. In steady state this is the only round trip.
    // 2. MATERIALISE — ensureUsageDocument(), the ONLY write that may insert. Its
    // filter is `tenantId` alone, so it can never miss the existing document and
    // attempt a duplicate insert against the unique index.
    // 3. ROLL + RETRY — reset the expired window (conditional, no upsert), then
    // re-run the fast-path update.
    //
    // Steps 2-3 only run when the fast path misses: first call for a tenant,
    // window rollover, or an actual limit breach.
    //
    // Note: there is a minor TOCTOU race at window boundaries in multi-instance
    // deployments — between the roll and the retry another instance may also
    // roll. Document-level atomicity in MongoDB means at most one roll wins, so
    // the consequence is at worst a single false denial per window transition,
    // never over- or under-counting. Not a data corruption risk.

    /**
     * The three mutators below each wrap their body rather than letting a
     * {@link MongoException} escape.
     * <p>
     * An escaping driver exception is not a quota answer at all: it travelled
     * through {@code TenantQuotaService.acquireConversationSlot} (which does not
     * catch) into {@code ConversationService}'s generic handler and out as a 500
     * with a stack trace, while the same outage on PostgreSQL produced 503
     * {@code quota_accounting_unavailable}, a {@code Retry-After} and a tick on
     * {@code eddi.tenant.quota.unavailable}. Since {@code eddi.datastore.type}
     * defaults to mongodb, the documented behaviour applied to neither the default
     * deployment nor its dashboard panel.
     * <p>
     * Failing closed is unchanged — the request is still refused. Only its
     * <em>description</em> changes, from "the server broke" to "quota accounting is
     * down".
     */
    @Override
    public QuotaCheckResult tryIncrementConversations(String tenantId, int limit) {
        try {
            return incrementConversationsWithinLimit(tenantId, limit);
        } catch (MongoException e) {
            LOGGER.errorf("Failed to increment conversations for tenant '%s': %s",
                    LogSanitizer.sanitize(tenantId), LogSanitizer.sanitize(e.getMessage()));
            return accountingUnavailable();
        }
    }

    private QuotaCheckResult incrementConversationsWithinLimit(String tenantId, int limit) {
        if (limit < 0) {
            return QuotaCheckResult.OK;
        }

        long dayStart = clock.instant().truncatedTo(ChronoUnit.DAYS).toEpochMilli();

        if (tryConsumeSlot(tenantId, FIELD_CONVERSATIONS_TODAY, FIELD_DAY_START, dayStart, limit)) {
            return QuotaCheckResult.OK;
        }

        ensureUsageDocument(tenantId);
        rollWindowIfExpired(tenantId, FIELD_CONVERSATIONS_TODAY, FIELD_DAY_START, dayStart);

        if (tryConsumeSlot(tenantId, FIELD_CONVERSATIONS_TODAY, FIELD_DAY_START, dayStart, limit)) {
            return QuotaCheckResult.OK;
        }
        return QuotaCheckResult.denied("Daily conversation limit reached (" + limit + ")");
    }

    /** See {@link #tryIncrementConversations} for why the body is wrapped. */
    @Override
    public QuotaCheckResult tryIncrementApiCalls(String tenantId, int limit) {
        try {
            return incrementApiCallsWithinLimit(tenantId, limit);
        } catch (MongoException e) {
            LOGGER.errorf("Failed to increment API calls for tenant '%s': %s",
                    LogSanitizer.sanitize(tenantId), LogSanitizer.sanitize(e.getMessage()));
            return accountingUnavailable();
        }
    }

    private QuotaCheckResult incrementApiCallsWithinLimit(String tenantId, int limit) {
        if (limit < 0) {
            return QuotaCheckResult.OK;
        }

        long minuteStart = clock.instant().truncatedTo(ChronoUnit.MINUTES).toEpochMilli();

        if (tryConsumeSlot(tenantId, FIELD_API_CALLS_THIS_MINUTE, FIELD_MINUTE_START, minuteStart, limit)) {
            return QuotaCheckResult.OK;
        }

        ensureUsageDocument(tenantId);
        rollWindowIfExpired(tenantId, FIELD_API_CALLS_THIS_MINUTE, FIELD_MINUTE_START, minuteStart);

        if (tryConsumeSlot(tenantId, FIELD_API_CALLS_THIS_MINUTE, FIELD_MINUTE_START, minuteStart, limit)) {
            return QuotaCheckResult.OK;
        }
        return QuotaCheckResult.denied("API rate limit reached (" + limit + "/min)");
    }

    /**
     * See {@link #tryIncrementConversations} for why the body is wrapped. Cost
     * accounting fails closed for the same reason the PostgreSQL store does: a
     * budget that cannot be read must not be treated as a budget with room left.
     * <p>
     * The refusal carries {@link ITenantQuotaStore#ACCOUNTING_UNAVAILABLE} like
     * every other outage path. It used to carry a wording of its own, which reached
     * the client verbatim — {@code ConversationService} puts {@code reason()} into
     * the {@code QuotaAccountingUnavailableException} the 503 body is built from —
     * so one outage produced two different {@code message} strings depending on
     * which gate happened to fail first. That is precisely the parity
     * {@code ACCOUNTING_UNAVAILABLE} was extracted to hold.
     */
    @Override
    public QuotaCheckResult tryAddCost(String tenantId, double cost, double limit) {
        try {
            return addCostWithinBudget(tenantId, cost, limit);
        } catch (MongoException e) {
            LOGGER.errorf("Failed to add cost for tenant '%s': %s",
                    LogSanitizer.sanitize(tenantId), LogSanitizer.sanitize(e.getMessage()));
            return ITenantQuotaStore.accountingUnavailable();
        }
    }

    /**
     * The usage document holds the ids of the latest charges beside the amount, so
     * one update writes both. Past {@link #MAX_IDS_IN_USAGE} the oldest
     * {@link #IDS_PER_MOVE} are copied to one document of {@code tenant_charge_ids}
     * and then removed from the usage document, which keeps that document small.
     * <p>
     * A posting reads {@code chargeMoves}, looks for the id among the moved ones,
     * and adds the amount only while {@code chargeMoves} is unchanged and the usage
     * document does not hold the id. An id that was moved in between therefore
     * makes the update miss, and the posting looks again. A move that stops halfway
     * leaves ids in both places, which changes nothing: every id copied was
     * counted.
     */
    @Override
    public CostPosting tryAddCostOnce(String tenantId, String chargeId, YearMonth month, double cost, double limit) {
        try {
            if (ITenantQuotaStore.tooLate(month, clock.instant())) {
                return CostPosting.PERIOD_CLOSED;
            }
            if (!usageIsUnique()) {
                return CostPosting.UNAVAILABLE;
            }
            return addCostOnce(tenantId, chargeId, month.toString(), cost, limit);
        } catch (MongoException e) {
            LOGGER.errorf("Failed to add a charge for tenant '%s': %s",
                    LogSanitizer.sanitize(tenantId), LogSanitizer.sanitize(e.getMessage()));
            return CostPosting.UNAVAILABLE;
        }
    }

    /** How often a posting is tried when others change the document meanwhile. */
    private static final int POSTING_ATTEMPTS = 8;

    private CostPosting addCostOnce(String tenantId, String chargeId, String monthKey, double cost, double limit) {
        for (int attempt = 0; attempt < POSTING_ATTEMPTS; attempt++) {
            Document counter = usage.withReadPreference(ReadPreference.primary()).find(Filters.eq(FIELD_TENANT_ID, tenantId))
                    .projection(Projections.fields(Projections.include(FIELD_CHARGE_MOVES), Projections.slice(FIELD_CHARGES, MAX_IDS_IN_USAGE, 1)))
                    .first();
            Bson unmoved = sameMoves(counter);
            if (counter != null && !counter.getList(FIELD_CHARGES, String.class, List.of()).isEmpty()) {
                moveOldestChargeIds(tenantId, unmoved);
                continue;
            }
            if (movedChargeIds.withReadPreference(ReadPreference.primary())
                    .countDocuments(Filters.and(Filters.eq(FIELD_BATCH_IDS, chargeId), Filters.eq(FIELD_TENANT_ID, tenantId))) > 0) {
                return CostPosting.ALREADY_RECORDED;
            }
            Document updated = usage.findOneAndUpdate(
                    Filters.and(
                            Filters.eq(FIELD_TENANT_ID, tenantId),
                            Filters.eq(FIELD_COST_MONTH, monthKey),
                            unmoved,
                            Filters.ne(FIELD_CHARGES, chargeId)),
                    Updates.combine(
                            Updates.inc(FIELD_MONTHLY_COST, cost),
                            Updates.push(FIELD_CHARGES, chargeId)),
                    updatedUsage());
            if (updated != null) {
                return limit >= 0 && updated.get(FIELD_MONTHLY_COST) instanceof Number total && total.doubleValue() >= limit
                        ? CostPosting.RECORDED_OVER_BUDGET
                        : CostPosting.RECORDED;
            }
            if (usage.countDocuments(Filters.and(Filters.eq(FIELD_TENANT_ID, tenantId), Filters.eq(FIELD_CHARGES, chargeId))) > 0) {
                return CostPosting.ALREADY_RECORDED;
            }
            if (usage.countDocuments(Filters.and(Filters.eq(FIELD_TENANT_ID, tenantId), Filters.gt(FIELD_COST_MONTH, monthKey))) > 0) {
                return CostPosting.PERIOD_CLOSED;
            }
            ensureUsageDocument(tenantId);
            usage.updateOne(
                    Filters.and(
                            Filters.eq(FIELD_TENANT_ID, tenantId),
                            monthBefore(monthKey)),
                    Updates.combine(
                            Updates.set(FIELD_MONTHLY_COST, 0.0),
                            Updates.set(FIELD_COST_MONTH, monthKey)));
        }
        // The document kept changing or was deleted (deleteQuota); posted again later.
        return CostPosting.UNAVAILABLE;
    }

    /**
     * Matches the usage document while no ids have been moved since it was read.
     */
    private static Bson sameMoves(Document counter) {
        Object moves = counter != null ? counter.get(FIELD_CHARGE_MOVES) : null;
        return moves != null ? Filters.eq(FIELD_CHARGE_MOVES, moves) : Filters.exists(FIELD_CHARGE_MOVES, false);
    }

    /**
     * Copies the oldest ids first and removes them only then, and only when no
     * other node has moved them meanwhile.
     */
    private void moveOldestChargeIds(String tenantId, Bson unmoved) {
        Bson same = Filters.and(Filters.eq(FIELD_TENANT_ID, tenantId), unmoved);
        Document counter = usage.withReadPreference(ReadPreference.primary()).find(same)
                .projection(Projections.fields(Projections.include(FIELD_COST_MONTH), Projections.slice(FIELD_CHARGES, IDS_PER_MOVE))).first();
        if (counter == null || counter.getString(FIELD_COST_MONTH) == null) {
            return;
        }
        ensureMovedIdsIndexes();
        List<String> ids = counter.getList(FIELD_CHARGES, String.class, List.of());
        // None of them is from a later month than the counter's.
        Date expiresAt = Date.from(ITenantQuotaStore.chargeIdsExpireAt(YearMonth.parse(counter.getString(FIELD_COST_MONTH))));
        movedChargeIds.insertOne(new Document(FIELD_TENANT_ID, tenantId).append(FIELD_BATCH_IDS, ids).append(FIELD_BATCH_EXPIRES, expiresAt));
        usage.updateOne(same, Updates.combine(Updates.pullAll(FIELD_CHARGES, ids), Updates.inc(FIELD_CHARGE_MOVES, 1L)));
    }

    /** Without them the lookups scan and nothing expires; tried at every move. */
    private void ensureMovedIdsIndexes() {
        if (movedIdsIndexed) {
            return;
        }
        try {
            movedChargeIds.createIndex(Indexes.ascending(FIELD_BATCH_IDS), new IndexOptions().name("idx_tenant_charge_ids"));
            movedChargeIds.createIndex(Indexes.ascending(FIELD_BATCH_EXPIRES),
                    new IndexOptions().name("idx_tenant_charge_ids_ttl").expireAfter(0L, TimeUnit.SECONDS));
            movedIdsIndexed = true;
        } catch (MongoException e) {
            LOGGER.warnf("Could not create the %s indexes; tried again when more ids are moved: %s", CHARGE_IDS_COLLECTION,
                    LogSanitizer.sanitize(e.getMessage()));
        }
    }

    private QuotaCheckResult addCostWithinBudget(String tenantId, double cost, double limit) {
        String monthKey = YearMonth.now(clock.withZone(ZoneOffset.UTC)).toString();

        // Fast path: the document already carries the current month.
        Document result = addCostWithinMonth(tenantId, monthKey, cost);

        if (result == null) {
            ensureUsageDocument(tenantId);
            usage.updateOne(
                    Filters.and(
                            Filters.eq(FIELD_TENANT_ID, tenantId),
                            monthBefore(monthKey)),
                    Updates.combine(
                            Updates.set(FIELD_MONTHLY_COST, 0.0),
                            Updates.set(FIELD_COST_MONTH, monthKey)));
            result = addCostWithinMonth(tenantId, monthKey, cost);
        }

        if (result == null) {
            // The usage document was removed concurrently (deleteQuota).
            // Nothing to account against; do not deny the caller over a bookkeeping race.
            LOGGER.warnf("Could not record cost for tenant '%s' — usage document disappeared mid-update",
                    LogSanitizer.sanitize(tenantId));
            return QuotaCheckResult.OK;
        }

        Double stored = result.getDouble(FIELD_MONTHLY_COST);
        double totalCost = stored != null ? stored : cost;
        // >=, not >, to agree with TenantQuotaService.checkCostBudget (currentCost >=
        // limit) and InMemoryTenantQuotaStore. With > the pre-call gate denied at
        // exactly the limit while post-call accounting allowed.
        if (limit >= 0 && totalCost >= limit) {
            return QuotaCheckResult.denied(
                    "Monthly cost budget exceeded ($%.2f / $%.2f)".formatted(totalCost, limit));
        }
        return QuotaCheckResult.OK;
    }

    /**
     * Materialises the single {@code tenant_usage} document for a tenant.
     * <p>
     * This is the ONLY write in this class that is allowed to insert, and its
     * filter is deliberately the unique-index key ({@code tenantId}) and nothing
     * else. All counters are seeded together so that whichever operation runs first
     * for a tenant, the other two find their fields present rather than triggering
     * a second insert.
     */
    private void ensureUsageDocument(String tenantId) {
        long now = clock.instant().toEpochMilli();
        usage.updateOne(
                Filters.eq(FIELD_TENANT_ID, tenantId),
                Updates.combine(
                        Updates.setOnInsert(FIELD_TENANT_ID, tenantId),
                        Updates.setOnInsert(FIELD_CONVERSATIONS_TODAY, 0),
                        Updates.setOnInsert(FIELD_DAY_START,
                                Instant.ofEpochMilli(now).truncatedTo(ChronoUnit.DAYS).toEpochMilli()),
                        Updates.setOnInsert(FIELD_API_CALLS_THIS_MINUTE, 0),
                        Updates.setOnInsert(FIELD_MINUTE_START,
                                Instant.ofEpochMilli(now).truncatedTo(ChronoUnit.MINUTES).toEpochMilli()),
                        Updates.setOnInsert(FIELD_MONTHLY_COST, 0.0)),
                new UpdateOptions().upsert(true));
    }

    /**
     * Conditional increment: succeeds only when the tenant's window is current and
     * the counter is still below the limit. Never inserts, so it can never collide
     * with the unique index.
     */
    private boolean tryConsumeSlot(String tenantId, String counterField, String windowField,
                                   long windowStart, int limit) {
        Document updated = usage.findOneAndUpdate(
                Filters.and(
                        Filters.eq(FIELD_TENANT_ID, tenantId),
                        Filters.gte(windowField, windowStart),
                        Filters.lt(counterField, limit)),
                Updates.inc(counterField, 1),
                updatedUsage());
        return updated != null;
    }

    /**
     * Resets an expired rolling window to zero. Also repairs legacy documents that
     * predate single-document accounting and are missing the window field entirely.
     */
    private void rollWindowIfExpired(String tenantId, String counterField, String windowField, long windowStart) {
        usage.updateOne(
                Filters.and(
                        Filters.eq(FIELD_TENANT_ID, tenantId),
                        Filters.or(
                                Filters.exists(windowField, false),
                                Filters.lt(windowField, windowStart))),
                Updates.combine(
                        Updates.set(counterField, 0),
                        Updates.set(windowField, windowStart)));
    }

    /**
     * The usage documents whose month must be rolled to {@code monthKey}: an
     * earlier one, or none at all (freshly materialised). Never a later one: a call
     * that read its clock just before the month turned, or a node whose clock lags,
     * would zero what others already spent in the new month. Such a call counts
     * into the later month instead, as the day and minute windows do.
     * {@code yyyy-MM} sorts as text.
     */
    private static Bson monthBefore(String monthKey) {
        return Filters.or(Filters.eq(FIELD_COST_MONTH, null), Filters.lt(FIELD_COST_MONTH, monthKey));
    }

    /**
     * Adds cost only if the stored month is this one or later, see
     * {@link #monthBefore}. Never inserts.
     */
    private static FindOneAndUpdateOptions updatedUsage() {
        return new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER).projection(WITHOUT_CHARGES);
    }

    private Document addCostWithinMonth(String tenantId, String monthKey, double cost) {
        return usage.findOneAndUpdate(
                Filters.and(
                        Filters.eq(FIELD_TENANT_ID, tenantId),
                        Filters.gte(FIELD_COST_MONTH, monthKey)),
                Updates.inc(FIELD_MONTHLY_COST, cost),
                updatedUsage());
    }

    // ─── Cost reservations ───

    /**
     * The held total as an aggregation expression: 0 when its newest hold is older
     * than {@code staleBefore} (every hold in it is unreleased past the TTL), else
     * the stored value. Not the epoch alone: overlapping turns keep the total held
     * longer than any one turn, and expiring by epoch dropped holds still running.
     */
    private static Document effectiveReserved(long staleBefore) {
        Document since = new Document("$ifNull", List.of("$" + FIELD_RESERVED_SINCE, 0L));
        Document newest = new Document("$max", List.of(since, new Document("$ifNull", List.of("$" + FIELD_RESERVED_LAST_AT, 0L))));
        Document stale = new Document("$and", List.of(
                new Document("$gt", List.of(since, 0L)),
                new Document("$lt", List.of(newest, staleBefore))));
        return new Document("$cond", List.of(stale, 0.0, new Document("$ifNull", List.of("$" + FIELD_RESERVED_USD, 0.0))));
    }

    @Override
    public CostReservationResult tryReserveCost(String tenantId, double amountUsd, double limit, long ttlMillis) {
        try {
            String monthKey = YearMonth.now(clock.withZone(ZoneOffset.UTC)).toString();
            long now = clock.millis();
            Document held = reserveWithinBudget(tenantId, monthKey, amountUsd, limit, now, now - ttlMillis);
            if (held == null) {
                // Denied, or the usage document is missing / still on last month's cost:
                // materialise and roll it, then ask once more.
                try {
                    ensureUsageDocument(tenantId);
                } catch (MongoWriteException duplicate) {
                    // Another node materialised the document first: the unique index on
                    // tenantId rejected this upsert, and the document it wanted is there.
                    if (duplicate.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                        throw duplicate;
                    }
                }
                usage.updateOne(
                        Filters.and(Filters.eq(FIELD_TENANT_ID, tenantId), monthBefore(monthKey)),
                        Updates.combine(Updates.set(FIELD_MONTHLY_COST, 0.0), Updates.set(FIELD_COST_MONTH, monthKey)));
                held = reserveWithinBudget(tenantId, monthKey, amountUsd, limit, now, now - ttlMillis);
            }
            if (held == null) {
                return CostReservationResult.refused(QuotaCheckResult
                        .denied("Monthly cost budget ($%.2f) cannot take this call's reservation for tenant '%s'".formatted(limit, tenantId)));
            }
            Number since = held.get(FIELD_RESERVED_SINCE, Number.class);
            return CostReservationResult.granted(new CostReservation(amountUsd, since == null ? now : since.longValue()));
        } catch (MongoException e) {
            LOGGER.errorf("Failed to reserve cost for tenant '%s': %s", LogSanitizer.sanitize(tenantId), LogSanitizer.sanitize(e.getMessage()));
            return CostReservationResult.refused(accountingUnavailable());
        }
    }

    /**
     * One atomic step: the {@code $expr} filter checks {@code cost + held + amount
     * <= limit} against the stored document and the pipeline update adds the hold,
     * so two nodes can never both take the last of the budget.
     */
    private Document reserveWithinBudget(String tenantId, String monthKey, double amount, double limit, long now, long staleBefore) {
        Document effective = effectiveReserved(staleBefore);
        Document fits = new Document("$lte", List.of(
                new Document("$add", List.of(new Document("$ifNull", List.of("$" + FIELD_MONTHLY_COST, 0.0)), effective, amount)), limit));
        Document set = new Document("$set", new Document()
                .append(FIELD_RESERVED_SINCE, new Document("$cond", List.of(
                        new Document("$lte", List.of(effective, 0.0)), now, new Document("$ifNull", List.of("$" + FIELD_RESERVED_SINCE, now)))))
                .append(FIELD_RESERVED_USD, new Document("$add", List.of(effective, amount)))
                .append(FIELD_RESERVED_LAST_AT, now));
        return usage.findOneAndUpdate(
                Filters.and(Filters.eq(FIELD_TENANT_ID, tenantId), Filters.gte(FIELD_COST_MONTH, monthKey), Filters.expr(fits)),
                List.of(set),
                updatedUsage());
    }

    @Override
    public void releaseCost(String tenantId, long generation, double amountUsd) {
        try {
            Document lowered = new Document("$set", new Document(FIELD_RESERVED_USD, new Document("$max", List.of(0.0,
                    new Document("$subtract", List.of(new Document("$ifNull", List.of("$" + FIELD_RESERVED_USD, 0.0)), amountUsd))))));
            Document drained = new Document("$set", new Document(FIELD_RESERVED_SINCE, new Document("$cond", List.of(
                    new Document("$lte", List.of("$" + FIELD_RESERVED_USD, 1e-9)), 0L, "$" + FIELD_RESERVED_SINCE))));
            usage.updateOne(Filters.and(Filters.eq(FIELD_TENANT_ID, tenantId), Filters.eq(FIELD_RESERVED_SINCE, generation)),
                    List.of(lowered, drained));
        } catch (MongoException e) {
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    // ─── Agent slots ───

    @Override
    public Map<String, String> reserveAgentSlot(String tenantId, String agentId, String token, Duration ttl) {
        try {
            long now = clock.millis();
            Document before = appendAgentSlot(tenantId, agentId, token, now, now + ttl.toMillis());
            if (before == null) {
                try {
                    ensureUsageDocument(tenantId);
                } catch (MongoWriteException duplicate) {
                    // Another node materialised the document first, see tryReserveCost.
                    if (duplicate.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                        throw duplicate;
                    }
                }
                before = appendAgentSlot(tenantId, agentId, token, now, now + ttl.toMillis());
            }
            if (before == null) {
                throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE);
            }
            return unexpiredSlots(before, now);
        } catch (MongoException e) {
            LOGGER.errorf("Failed to reserve an agent slot for tenant '%s': %s", LogSanitizer.sanitize(tenantId),
                    LogSanitizer.sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    private static Map<String, String> unexpiredSlots(Document usageDocument, long now) {
        Map<String, String> slots = new HashMap<>();
        for (Document slot : usageDocument.getList(FIELD_AGENT_SLOTS, Document.class, List.of())) {
            if (slot.get(FIELD_SLOT_EXPIRES, Number.class).longValue() > now) {
                slots.put(slot.getString(FIELD_SLOT_TOKEN), slot.getString(FIELD_SLOT_AGENT));
            }
        }
        return slots;
    }

    @Override
    public boolean renewAgentSlot(String tenantId, String token, Duration ttl) {
        try {
            long now = clock.millis();
            Document before = usage.findOneAndUpdate(
                    Filters.and(Filters.eq(FIELD_TENANT_ID, tenantId),
                            Filters.elemMatch(FIELD_AGENT_SLOTS,
                                    Filters.and(Filters.eq(FIELD_SLOT_TOKEN, token), Filters.gt(FIELD_SLOT_EXPIRES, now)))),
                    Updates.set(FIELD_AGENT_SLOTS + ".$." + FIELD_SLOT_EXPIRES, now + ttl.toMillis()),
                    new FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE).projection(Projections.include(FIELD_AGENT_SLOTS)));
            if (before == null) {
                return false;
            }
            if (unexpiredSlots(before, clock.millis()).containsKey(token)) {
                return true;
            }
            // It lapsed while the call was under way, so another deployment may not have
            // counted it.
            releaseAgentSlot(tenantId, token);
            return false;
        } catch (MongoException e) {
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    @Override
    public Map<String, String> agentSlots(String tenantId) {
        try {
            Document current = usage.withReadPreference(ReadPreference.primary()).find(Filters.eq(FIELD_TENANT_ID, tenantId))
                    .projection(Projections.include(FIELD_AGENT_SLOTS)).first();
            return current == null ? Map.of() : unexpiredSlots(current, clock.millis());
        } catch (MongoException e) {
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    /**
     * One atomic step on the tenant's single usage document: drops the expired
     * slots, appends this one and returns the document as it was before.
     */
    private Document appendAgentSlot(String tenantId, String agentId, String token, long now, long expiresAt) {
        Document unexpired = new Document("$filter", new Document("input", new Document("$ifNull", List.of("$" + FIELD_AGENT_SLOTS, List.of())))
                .append("as", "slot")
                .append("cond", new Document("$gt", List.of("$$slot." + FIELD_SLOT_EXPIRES, now))));
        // $literal: an id is data, never an expression.
        Document added = new Document(FIELD_SLOT_TOKEN, new Document("$literal", token))
                .append(FIELD_SLOT_AGENT, new Document("$literal", agentId))
                .append(FIELD_SLOT_EXPIRES, new Document("$literal", expiresAt));
        return usage.findOneAndUpdate(
                Filters.eq(FIELD_TENANT_ID, tenantId),
                List.of(new Document("$set", new Document(FIELD_AGENT_SLOTS,
                        new Document("$concatArrays", List.of(unexpired, List.of(added)))))),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE).projection(Projections.include(FIELD_AGENT_SLOTS)));
    }

    @Override
    public void releaseAgentSlot(String tenantId, String token) {
        try {
            usage.updateOne(Filters.eq(FIELD_TENANT_ID, tenantId), Updates.pull(FIELD_AGENT_SLOTS, new Document(FIELD_SLOT_TOKEN, token)));
        } catch (MongoException e) {
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    // ─── Usage Reporting ───

    @Override
    public UsageSnapshot getUsage(String tenantId) {
        Document doc;
        try {
            doc = usage.find(Filters.eq(FIELD_TENANT_ID, tenantId)).projection(WITHOUT_CHARGES).first();
        } catch (MongoException e) {
            LOGGER.errorf("Failed to read usage for tenant '%s': %s", LogSanitizer.sanitize(tenantId), LogSanitizer.sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(NOT_READ, e);
        }
        if (doc == null) {
            return UsageSnapshot.empty(tenantId);
        }
        return toSnapshot(tenantId, doc);
    }

    @Override
    public double getMonthlyCost(String tenantId) {
        Document doc;
        try {
            doc = usage.find(Filters.eq(FIELD_TENANT_ID, tenantId)).projection(WITHOUT_CHARGES).first();
        } catch (MongoException e) {
            // The pre-call cost gate reads this before every LLM task and tool call. A
            // driver exception escaping here failed the turn instead of serving the
            // fallback answer, while PostgreSQL answered the same outage by allowing the
            // call. Raise the outage the way getQuota does, so TenantQuotaService refuses
            // it as accounting-unavailable on every backend.
            LOGGER.errorf("Failed to read monthly cost for tenant '%s': %s",
                    LogSanitizer.sanitize(tenantId), LogSanitizer.sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
        if (doc == null) {
            return 0.0;
        }
        YearMonth currentMonth = YearMonth.now(clock.withZone(ZoneOffset.UTC));
        String monthKey = doc.getString(FIELD_COST_MONTH);
        if (monthKey == null || monthKey.compareTo(currentMonth.toString()) < 0) {
            return 0.0; // Stale month. A later one counts, see monthBefore.
        }
        return doc.getDouble(FIELD_MONTHLY_COST) != null ? doc.getDouble(FIELD_MONTHLY_COST) : 0.0;
    }

    @Override
    public void resetUsage(String tenantId) {
        // Not deleted: the document holds the ids of the charges counted so far.
        try {
            usage.updateMany(Filters.eq(FIELD_TENANT_ID, tenantId), Updates.combine(
                    Updates.set(FIELD_CONVERSATIONS_TODAY, 0),
                    Updates.set(FIELD_API_CALLS_THIS_MINUTE, 0),
                    Updates.set(FIELD_MONTHLY_COST, 0.0),
                    Updates.set(FIELD_RESERVED_USD, 0.0),
                    Updates.set(FIELD_RESERVED_SINCE, 0L),
                    Updates.set(FIELD_RESERVED_LAST_AT, 0L)));
        } catch (MongoException e) {
            LOGGER.errorf("Failed to reset usage for tenant '%s': %s", LogSanitizer.sanitize(tenantId), LogSanitizer.sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(NOT_CHANGED, e);
        }
        LOGGER.infof("Reset usage counters for tenant '%s'", LogSanitizer.sanitize(tenantId));
    }

    // ─── Mapping ───

    private TenantQuota toQuota(Document doc) {
        return new TenantQuota(
                doc.getString("tenantId"),
                doc.getInteger("maxConversationsPerDay", -1),
                doc.getInteger("maxAgentsPerTenant", -1),
                doc.getInteger("maxApiCallsPerMinute", -1),
                doc.getDouble("maxMonthlyCostUsd") != null ? doc.getDouble("maxMonthlyCostUsd") : -1.0,
                doc.getBoolean("enabled", false));
    }

    /**
     * Map a stored usage document to a snapshot, zeroing every counter whose window
     * has already expired.
     * <p>
     * {@link ITenantQuotaStore#getUsage} documents that the snapshot "reflects
     * current-window values only", and enforcement does roll the windows — but this
     * read did not, so the dashboard showed yesterday's {@code conversationsToday}
     * and the last active minute's {@code apiCallsThisMinute} until the next
     * increment happened to roll them. An operator saw a tenant "at its daily
     * limit" the morning after while the very next request would have been allowed.
     * The predicate is the same one {@code rollWindowIfExpired} uses, so read and
     * enforcement agree; the stored document is left untouched, because a read must
     * not write.
     */
    private UsageSnapshot toSnapshot(String tenantId, Document doc) {
        Instant now = clock.instant();
        Instant currentMinuteStart = now.truncatedTo(ChronoUnit.MINUTES);
        Instant currentDayStart = now.truncatedTo(ChronoUnit.DAYS);
        YearMonth currentMonth = YearMonth.now(clock.withZone(ZoneOffset.UTC));

        Instant minuteStart = doc.getLong("minuteStart") != null
                ? Instant.ofEpochMilli(doc.getLong("minuteStart"))
                : now;
        Instant dayStart = doc.getLong("dayStart") != null
                ? Instant.ofEpochMilli(doc.getLong("dayStart"))
                : now;
        YearMonth costMonth = doc.getString("costMonth") != null
                ? YearMonth.parse(doc.getString("costMonth"))
                : currentMonth;

        int conversationsToday = dayStart.isBefore(currentDayStart) ? 0 : doc.getInteger("conversationsToday", 0);
        int apiCallsThisMinute = minuteStart.isBefore(currentMinuteStart) ? 0 : doc.getInteger("apiCallsThisMinute", 0);
        double monthlyCost = costMonth.isBefore(currentMonth) || doc.getDouble("monthlyCostUsd") == null
                ? 0.0
                : doc.getDouble("monthlyCostUsd");

        Double reserved = doc.getDouble(FIELD_RESERVED_USD);
        return new UsageSnapshot(tenantId, conversationsToday, apiCallsThisMinute, monthlyCost,
                minuteStart, dayStart, costMonth, reserved != null ? reserved : 0.0);
    }
}
