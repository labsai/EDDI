/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy;

import java.util.Map;
import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.tenancy.model.TenantQuota;
import ai.labs.eddi.engine.tenancy.model.UsageSnapshot;

import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/**
 * Store interface for tenant quota configurations and atomic usage tracking.
 * <p>
 * <strong>Atomicity contract:</strong> The {@code tryIncrement*} and
 * {@code tryAddCost} methods MUST be implemented atomically — the check (is the
 * counter within the limit?) and the record (increment the counter) MUST happen
 * as a single indivisible operation. This eliminates the TOCTOU
 * (Time-Of-Check-Time-Of-Use) race that exists when check and record are
 * separate calls.
 * <p>
 * <strong>Cluster safety:</strong> In-memory implementations achieve atomicity
 * via Java synchronization. DB-backed implementations MUST use storage-level
 * atomicity (e.g., {@code UPDATE ... WHERE count < limit RETURNING count} in
 * PostgreSQL, or {@code findOneAndUpdate} with a conditional filter in
 * MongoDB). Java-level synchronization is NOT sufficient for multi-instance
 * deployments.
 */
public interface ITenantQuotaStore {

    /**
     * Denial reason every implementation uses when the store itself could not
     * answer — as opposed to the tenant genuinely being over a limit.
     * <p>
     * Paired with {@link QuotaCheckResult#unavailable}, which is what makes the
     * difference visible to the caller: an over-limit denial is 429 with
     * {@code Retry-After: 60} and belongs on {@code eddi.tenant.quota.denied}, an
     * outage is 503 {@code quota_accounting_unavailable} and belongs on
     * {@code eddi.tenant.quota.unavailable}. Shared here rather than owned by one
     * store because the distinction has to hold on <em>every</em> backend — it
     * shipped PostgreSQL-only, while {@code eddi.datastore.type} defaults to
     * mongodb, so the documented behaviour did not apply to the default deployment.
     */
    String ACCOUNTING_UNAVAILABLE = "Quota accounting unavailable — denying request for safety";

    /** For an administrator whose read of quota data failed. */
    String NOT_READ = "The quota data could not be read, because the database did not answer. Check the connection to the database, then try "
            + "again.";

    /** For an administrator whose change of quota data was not confirmed. */
    String NOT_CHANGED = "The database did not confirm the change of the quota data. Check the connection to the database, read the data again, "
            + "and repeat the change if it was not made.";

    /**
     * Refuse the request, flagged as an accounting outage rather than a limit
     * breach.
     * <p>
     * {@link QuotaCheckResult#denied} would still route it through the ordinary
     * over-quota path: {@code TenantQuotaService} increments
     * {@code eddi.tenant.quota.denied} and the REST layer answers 429 with
     * {@code Retry-After: 60}. Only the reason string differed, so a store outage
     * looked exactly like a tenant burning through its allowance — to the dashboard
     * and to the client.
     *
     * @return a denied result flagged {@code accountingUnavailable}
     */
    static QuotaCheckResult accountingUnavailable() {
        return QuotaCheckResult.unavailable(ACCOUNTING_UNAVAILABLE);
    }

    // ─── Quota Configuration ───

    /**
     * Get quota configuration for a tenant.
     * <p>
     * This is the first store call every gate in {@link TenantQuotaService} makes,
     * so on a real outage it is the one that fails — the {@code tryIncrement*}
     * methods below are never reached. It must therefore fail closed exactly as
     * they do, and it cannot say so in its return value: {@code null} already means
     * "this tenant has no quota row", which the service treats as unlimited. A
     * store that could not be reached throws
     * {@link QuotaAccountingUnavailableException} instead. Returning null for a
     * driver failure silently disabled enforcement for every tenant, while the
     * write half of the very same outage refused the request with a 503.
     *
     * @param tenantId
     *            tenant identifier
     * @return the quota config, or null if the tenant has none configured
     * @throws QuotaAccountingUnavailableException
     *             if the store could not be reached
     */
    TenantQuota getQuota(String tenantId);

    /**
     * Create or update quota configuration for a tenant.
     *
     * @param quota
     *            the quota configuration to store
     */
    void setQuota(TenantQuota quota);

    /**
     * Replaces a tenant's quota only while the stored one still equals
     * {@code expected} — {@code null} meaning no quota is stored for the tenant.
     * The write a spend-control change makes
     * ({@code docs/spend-control-changes.md}): a limit raised over MCP and approved
     * by an administrator must not overwrite a limit someone lowered in the
     * meantime. The real stores override this atomically; this default is a
     * read-compare-write for test doubles.
     *
     * @return whether the quota was written
     */
    default boolean compareAndSetQuota(TenantQuota expected, TenantQuota next) {
        if (!Objects.equals(getQuota(next.tenantId()), expected)) {
            return false;
        }
        setQuota(next);
        return true;
    }

    /**
     * List all configured tenant quotas.
     *
     * @return list of all quotas
     * @throws QuotaAccountingUnavailableException
     *             if the store could not be reached
     */
    List<TenantQuota> listQuotas();

    /**
     * Delete quota configuration for a tenant.
     * <p>
     * <strong>No REST surface and no production caller today</strong> —
     * {@code IRestTenantQuota} exposes list/get/update but no DELETE, so this is
     * reached only from tests and from embedded use. Whether to publish a DELETE
     * endpoint is an open question (a tenant with no quota row is treated as
     * <em>unlimited</em>, so deleting the bootstrapped default tenant's row
     * silently turns enforcement off), which is why the method is documented rather
     * than removed or wired up on the reviewer's behalf.
     *
     * @param tenantId
     *            tenant identifier
     * @throws QuotaAccountingUnavailableException
     *             if the store did not confirm the deletion
     */
    void deleteQuota(String tenantId);

    // ─── Atomic Usage Operations ───

    /**
     * Atomically check the daily conversation limit and increment the counter if
     * within budget. Resets the daily window if expired before checking.
     *
     * @param tenantId
     *            tenant identifier
     * @param limit
     *            max conversations per day (-1 = unlimited)
     * @return {@link QuotaCheckResult#OK} if the slot was acquired, or a denied
     *         result with reason if the limit was reached
     */
    QuotaCheckResult tryIncrementConversations(String tenantId, int limit);

    /**
     * Atomically check the per-minute API call limit and increment the counter if
     * within budget. Resets the minute window if expired before checking.
     *
     * @param tenantId
     *            tenant identifier
     * @param limit
     *            max API calls per minute (-1 = unlimited)
     * @return {@link QuotaCheckResult#OK} if the slot was acquired, or a denied
     *         result with reason if the limit was reached
     */
    QuotaCheckResult tryIncrementApiCalls(String tenantId, int limit);

    /**
     * Atomically add a cost amount and check the monthly budget. The cost is
     * <strong>always added</strong>, even if the budget is exceeded — this is
     * post-call accounting (the LLM call already happened). This differs from
     * {@code tryIncrement*} methods which never increment past the limit.
     * <p>
     * The returned result indicates whether the budget has been exceeded after
     * adding the cost, which can be used to block <em>subsequent</em> calls.
     *
     * @param tenantId
     *            tenant identifier
     * @param cost
     *            the cost to add (USD)
     * @param limit
     *            max monthly cost (-1 = unlimited)
     * @return {@link QuotaCheckResult#OK} if within budget after adding cost, or a
     *         denied result if the budget was exceeded
     */
    QuotaCheckResult tryAddCost(String tenantId, double cost, double limit);

    /** How long after its month has ended a charge can still be posted. */
    Duration LATE_CHARGES = Duration.ofDays(30);

    /**
     * How much longer than that its id is kept: far more than two nodes' clocks can
     * differ or a posting can take.
     */
    Duration CHARGE_ID_MARGIN = Duration.ofDays(10);

    /** Whether no counter takes a charge of {@code month} any more. */
    static boolean tooLate(YearMonth month, Instant now) {
        return now.isAfter(endOf(month).plus(LATE_CHARGES));
    }

    /**
     * When the ids of the charges of {@code month} may be forgotten. By then
     * {@link #tooLate} refuses those charges, so none of them can be added again,
     * however long it waited and whoever posts it.
     */
    static Instant chargeIdsExpireAt(YearMonth month) {
        return endOf(month).plus(LATE_CHARGES).plus(CHARGE_ID_MARGIN);
    }

    private static Instant endOf(YearMonth month) {
        return month.plusMonths(1).atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    /**
     * {@link #tryAddCost} for a charge that may be posted again: adds {@code cost}
     * to the counter of {@code month} exactly once per {@code chargeId}. The id and
     * the amount are written atomically. A counter still in an earlier month is
     * rolled to {@code month}; one already in a later month is left alone, and so
     * is every counter once {@link #tooLate}. The id is kept until
     * {@link #chargeIdsExpireAt}, and a {@link #resetUsage} does not forget it.
     */
    CostPosting tryAddCostOnce(String tenantId, String chargeId, YearMonth month, double cost, double limit);

    /**
     * Atomically holds {@code amountUsd} of the monthly budget for a call that has
     * not been charged yet, when {@code monthlyCost + everything already held +
     * amountUsd <= limit} — the check and the hold are one indivisible operation,
     * so concurrent callers (on any node) can never hold more than the budget has
     * left. Unlike {@link #tryAddCost}, nothing is added to the month's cost: the
     * hold is given back with {@link #releaseCost} once the actual cost is charged.
     * <p>
     * Holds that are never released (the node died) must not pin the budget
     * forever: the held total is dropped once its NEWEST hold is older than
     * {@code ttlMillis} (so every hold in it is; never by the age of the shared
     * epoch, which overlapping turns keep alive far longer than any one call), and
     * {@link #releaseCost} for a dropped epoch is a no-op.
     * <p>
     * Not supported by a store that does not override it: it refuses, flagged as an
     * outage (fail closed).
     *
     * @param limit
     *            the monthly limit; not negative
     * @param ttlMillis
     *            how long an unreleased hold may pin the budget
     */
    default CostReservationResult tryReserveCost(String tenantId, double amountUsd, double limit, long ttlMillis) {
        return CostReservationResult.refused(accountingUnavailable());
    }

    /**
     * Gives back {@code amountUsd} of a hold made by {@link #tryReserveCost}.
     * Idempotent in effect for a dropped epoch; never lets the held total go
     * negative.
     *
     * @param generation
     *            {@link CostReservation#generation()} of the hold being released
     * @throws QuotaAccountingUnavailableException
     *             if the store could not be reached; the TTL then frees the hold
     */
    default void releaseCost(String tenantId, long generation, double amountUsd) {
        // nothing held by a store without reservation support
    }

    // ─── Agent slots ───

    /**
     * Announces that {@code agentId} is about to be deployed, and answers which
     * agents were announced before it. Both are one indivisible step, on every
     * node: of two concurrent callers, the later one always sees the earlier one.
     * That order is what makes the agent limit exact — a caller that then counts
     * the deployed agents counts every earlier deployment either as deployed or as
     * reserved.
     * <p>
     * Checks no limit itself. Expired reservations are dropped.
     *
     * @param token
     *            unique to this reservation; {@link #releaseAgentSlot} takes it
     * @param ttl
     *            how long the reservation counts when it is never released (the
     *            node died)
     * @return the unexpired reservations made earlier, token to agent id; may name
     *         {@code agentId} itself
     * @throws QuotaAccountingUnavailableException
     *             if the store could not be reached, or does not support it (fail
     *             closed)
     */
    default Map<String, String> reserveAgentSlot(String tenantId, String agentId, String token, Duration ttl) {
        throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE);
    }

    /**
     * Extends the reservation made with {@code token} to {@code ttl} from now, but
     * only while it still counts. One that has expired is never brought back: other
     * deployments may have been admitted without it.
     *
     * @return whether the reservation still counts
     * @throws QuotaAccountingUnavailableException
     *             if the store could not be reached
     */
    default boolean renewAgentSlot(String tenantId, String token, Duration ttl) {
        throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE);
    }

    /**
     * The unexpired reservations of a tenant, token to agent id, as every node sees
     * them at this moment.
     *
     * @throws QuotaAccountingUnavailableException
     *             if the store could not be reached
     */
    default Map<String, String> agentSlots(String tenantId) {
        throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE);
    }

    /**
     * Gives back the reservation made with {@code token}. Repeating it does
     * nothing.
     *
     * @throws QuotaAccountingUnavailableException
     *             if the store could not be reached; the TTL then frees the slot
     */
    default void releaseAgentSlot(String tenantId, String token) {
        // nothing reserved by a store without support
    }

    // ─── Usage Reporting ───

    /**
     * Get a point-in-time snapshot of usage counters for a tenant.
     * <p>
     * <strong>Window handling:</strong> the counter of an expired time window reads
     * as zero, so the returned snapshot reflects current-window values only. The
     * in-memory store also resets the expired windows in place; the MongoDB and
     * PostgreSQL stores leave the stored row untouched (a read must not write).
     *
     * @param tenantId
     *            tenant identifier
     * @return current usage snapshot (never null — returns zeros for unknown
     *         tenants)
     * @throws QuotaAccountingUnavailableException
     *             if the store could not be reached
     */
    UsageSnapshot getUsage(String tenantId);

    /**
     * Get the current monthly cost for a tenant without allocating a full
     * {@link UsageSnapshot}. Intended for hot-path pre-call budget checks.
     * <p>
     * <strong>Window handling:</strong> a monthly cost from an earlier month reads
     * as {@code 0.0}. The in-memory store also resets expired windows in place; the
     * MongoDB and PostgreSQL stores do not write on a read.
     * <p>
     * Like {@link #getQuota}, this cannot report an outage in its return value —
     * {@code 0.0} reads as "nothing spent" and lets every call through — so a store
     * that could not be reached throws {@link QuotaAccountingUnavailableException},
     * which {@link TenantQuotaService#checkCostBudget} turns into a refusal flagged
     * {@code accountingUnavailable} (fail closed). Every backend must do this the
     * same way: the stores once disagreed, PostgreSQL returning {@code 0.0} (fail
     * open) and MongoDB letting the driver exception fail the turn.
     *
     * @param tenantId
     *            tenant identifier
     * @return accumulated monthly cost in USD (0.0 for unknown tenants)
     * @throws QuotaAccountingUnavailableException
     *             if the store could not be reached
     */
    double getMonthlyCost(String tenantId);

    /**
     * Reset all usage counters for a tenant (admin operation). Charges counted
     * before stay known: posted again, they are not added to the new total.
     *
     * @param tenantId
     *            tenant identifier
     * @throws QuotaAccountingUnavailableException
     *             if the store did not confirm the reset
     */
    void resetUsage(String tenantId);
}
