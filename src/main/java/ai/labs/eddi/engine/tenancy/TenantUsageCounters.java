/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy;

import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.UsageSnapshot;

import java.time.Duration;
import java.util.stream.Collectors;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

/**
 * Mutable per-tenant usage counters. Package-private — used only by
 * {@link InMemoryTenantQuotaStore} under its per-tenant lock.
 * <p>
 * All fields are plain (non-atomic) because callers synchronize externally.
 * This makes the atomic check+increment semantics explicit at the store level
 * rather than hiding them behind AtomicInteger's CAS operations.
 * <p>
 * <strong>Windows are wall-clock aligned</strong> —
 * {@code truncatedTo(MINUTES)}, {@code truncatedTo(DAYS)}, {@code YearMonth} —
 * which is what the two DB-backed stores have always used. These counters used
 * to run their windows from the first hit instead (first call + 60s, first call
 * + 24h), so identical configuration enforced a different limit depending on
 * which backend was selected, and neither of the two matched the "sliding
 * window" the model documented. Calendar alignment is the one semantics a
 * multi-instance deployment can agree on without shared state.
 */
class TenantUsageCounters {

    private int conversationsToday;
    private int apiCallsThisMinute;
    private double monthlyCostUsd;
    private Instant minuteWindowStart;
    private Instant dayStart;
    private YearMonth costMonth;
    /** The charge ids {@link #addCostOnce} took, with their month. */
    private final Map<String, YearMonth> chargeIds = new HashMap<>();
    /** Agents being deployed, by reservation token. */
    private final Map<String, AgentSlot> agentSlots = new HashMap<>();
    private double reservedUsd;
    /** Epoch millis the held total started (0 = nothing held). */
    private long reservedSince;
    /**
     * Epoch millis of the most recent hold. The held total is dropped only once
     * THIS is older than the TTL — i.e. every hold in it is — not once the shared
     * epoch is: on a busy tenant overlapping turns keep the total above zero far
     * longer than any one turn, and dropping by epoch discarded holds of calls
     * still running.
     */
    private long reservedLastAt;

    /**
     * Source of "now". Production always gets {@link Clock#systemUTC()}; a test
     * pins it so a window boundary is something it can step across deliberately
     * rather than occasionally trip over. Same reasoning as the DB-backed stores.
     */
    private final Clock clock;

    TenantUsageCounters() {
        this(Clock.systemUTC());
    }

    TenantUsageCounters(Clock clock) {
        this.clock = clock;
        Instant now = clock.instant();
        this.minuteWindowStart = now.truncatedTo(ChronoUnit.MINUTES);
        this.dayStart = now.truncatedTo(ChronoUnit.DAYS);
        this.costMonth = YearMonth.now(clock.withZone(ZoneOffset.UTC));
    }

    private record AgentSlot(String agentId, Instant expiresAt) {
    }

    /** The reservations made before this one; see {@link ITenantQuotaStore}. */
    Map<String, String> reserveAgentSlot(String agentId, String token, Duration ttl) {
        Map<String, String> earlier = agentSlots();
        agentSlots.put(token, new AgentSlot(agentId, clock.instant().plus(ttl)));
        return earlier;
    }

    /** Extends an unexpired reservation; false when there is none any more. */
    boolean renewAgentSlot(String token, Duration ttl) {
        dropExpiredAgentSlots();
        return agentSlots.computeIfPresent(token, (key, slot) -> new AgentSlot(slot.agentId(), clock.instant().plus(ttl))) != null;
    }

    /** The unexpired reservations, token to agent id. */
    Map<String, String> agentSlots() {
        dropExpiredAgentSlots();
        return agentSlots.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, slot -> slot.getValue().agentId()));
    }

    private void dropExpiredAgentSlots() {
        Instant now = clock.instant();
        agentSlots.values().removeIf(slot -> !slot.expiresAt().isAfter(now));
    }

    void releaseAgentSlot(String token) {
        agentSlots.remove(token);
    }

    int getConversationsToday() {
        return conversationsToday;
    }

    int getApiCallsThisMinute() {
        return apiCallsThisMinute;
    }

    double getMonthlyCostUsd() {
        return monthlyCostUsd;
    }

    void incrementConversations() {
        conversationsToday++;
    }

    void incrementApiCalls() {
        apiCallsThisMinute++;
    }

    void addCost(double cost) {
        monthlyCostUsd += cost;
    }

    /**
     * Adds {@code cost} to {@code month} once per {@code chargeId}. Call
     * {@link #resetExpiredWindows} first. A later month than the counter's (another
     * clock is ahead) starts that month.
     */
    CostPosting addCostOnce(String chargeId, YearMonth month, double cost) {
        if (ITenantQuotaStore.tooLate(month, clock.instant())) {
            return CostPosting.PERIOD_CLOSED;
        }
        if (chargeIds.containsKey(chargeId)) {
            return CostPosting.ALREADY_RECORDED;
        }
        if (month.isBefore(costMonth)) {
            return CostPosting.PERIOD_CLOSED;
        }
        if (month.isAfter(costMonth)) {
            startMonth(month);
        }
        chargeIds.put(chargeId, month);
        monthlyCostUsd += cost;
        return CostPosting.RECORDED;
    }

    private void startMonth(YearMonth month) {
        monthlyCostUsd = 0.0;
        costMonth = month;
        Instant now = clock.instant();
        chargeIds.values().removeIf(charged -> now.isAfter(ITenantQuotaStore.chargeIdsExpireAt(charged)));
    }

    /**
     * Holds {@code amount} if {@code cost + held + amount <= limit}; returns the
     * epoch of the hold, or -1 when it does not fit. A held total whose newest hold
     * is older than {@code ttlMillis} (so every hold in it is) is dropped first.
     */
    long tryReserve(double amount, double limit, long ttlMillis) {
        long now = clock.millis();
        if (reservedSince > 0 && Math.max(reservedSince, reservedLastAt) < now - ttlMillis) {
            reservedUsd = 0.0;
            reservedSince = 0;
        }
        if (monthlyCostUsd + reservedUsd + amount > limit) {
            return -1;
        }
        if (reservedUsd <= 0.0) {
            reservedSince = now;
        }
        reservedUsd += amount;
        reservedLastAt = now;
        return reservedSince;
    }

    void release(long generation, double amount) {
        if (generation != reservedSince || reservedSince == 0) {
            return;
        }
        reservedUsd = Math.max(0.0, reservedUsd - amount);
        if (reservedUsd <= 1e-9) {
            reservedUsd = 0.0;
            reservedSince = 0;
        }
    }

    double getReservedUsd() {
        return reservedUsd;
    }

    /**
     * Reset expired time windows. Must be called inside the same synchronized block
     * as the check+increment to ensure atomicity.
     * <p>
     * Resets: per-minute API call counter, daily conversation counter, and monthly
     * cost accumulator — all on calendar boundaries in UTC, matching the DB-backed
     * stores. A month that a charge from a clock further ahead has already started
     * is kept.
     */
    void resetExpiredWindows() {
        Instant now = clock.instant();
        Instant currentMinuteStart = now.truncatedTo(ChronoUnit.MINUTES);
        if (minuteWindowStart.isBefore(currentMinuteStart)) {
            apiCallsThisMinute = 0;
            minuteWindowStart = currentMinuteStart;
        }
        Instant currentDayStart = now.truncatedTo(ChronoUnit.DAYS);
        if (dayStart.isBefore(currentDayStart)) {
            conversationsToday = 0;
            dayStart = currentDayStart;
        }
        YearMonth currentMonth = YearMonth.now(clock.withZone(ZoneOffset.UTC));
        if (costMonth.isBefore(currentMonth)) {
            startMonth(currentMonth);
        }
    }

    /** The charge ids stay, see {@link ITenantQuotaStore#resetUsage}. */
    void resetAll() {
        conversationsToday = 0;
        apiCallsThisMinute = 0;
        monthlyCostUsd = 0.0;
        reservedUsd = 0.0;
        reservedSince = 0;
        reservedLastAt = 0;
        Instant now = clock.instant();
        minuteWindowStart = now.truncatedTo(ChronoUnit.MINUTES);
        dayStart = now.truncatedTo(ChronoUnit.DAYS);
        costMonth = YearMonth.now(clock.withZone(ZoneOffset.UTC));
    }

    /**
     * Create an immutable snapshot of current counters.
     *
     * @param tenantId
     *            the tenant identifier (callers know this from the map lookup)
     */
    UsageSnapshot toSnapshot(String tenantId) {
        return new UsageSnapshot(tenantId, conversationsToday, apiCallsThisMinute,
                monthlyCostUsd, minuteWindowStart, dayStart, costMonth, reservedUsd);
    }
}
