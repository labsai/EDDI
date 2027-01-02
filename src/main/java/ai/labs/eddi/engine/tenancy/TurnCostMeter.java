/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy;

import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.org.OrgQuotaKeys;
import ai.labs.eddi.engine.pricing.SpendEvents;
import ai.labs.eddi.engine.pricing.SpendSinks;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Charges the priced spend of a settled conversation turn to the tenant's
 * monthly cost counter — the post-call half of the monthly cost budget, whose
 * pre-call half is {@link TenantQuotaService#checkCostBudget}.
 * <p>
 * <b>What is charged.</b> The step's {@link MemoryKeys#AUDIT_COST}: every LLM
 * call of the turn priced at its configured {@code inputPricePer1M} /
 * {@code outputPricePer1M} (or its cascade step / judge prices) plus tracked
 * tool cost. It is already a per-step running total over every LLM task of the
 * turn, so this meters per <em>step</em>, never per task.
 * <p>
 * <b>Exactly once.</b> A step can settle more than once: a HITL pause settles
 * it part-way and the resume continues accumulating into the same step. The
 * amount already charged is kept on the step under
 * {@link MemoryKeys#AUDIT_METERED_COST}, and only the difference is recorded.
 * The marker is written to the live memory from the pipeline's completion
 * callback, which runs before the turn is persisted, so it is durable with the
 * cost it describes.
 * <p>
 * <b>Never fails the turn.</b> The spend has already happened; a store that
 * cannot answer, or a budget crossed by this very turn, is logged and counted
 * on {@code eddi.tenant.cost.metering}, never thrown. Blocking the
 * <em>next</em> call is the pre-call gates' job.
 * <p>
 * <b>An outage is carried forward, not lost.</b> When the store cannot record a
 * charge, the amount moves to {@link MemoryKeys#AUDIT_PENDING_COST} on the
 * current step (and the step's marker advances, so the same cost is never
 * counted both as pending and as unmetered). The next settle of the
 * conversation — usually a later turn, i.e. a later step — charges the latest
 * pending amount together with its own cost, and records {@code 0.0} once that
 * succeeds. The pending amount has to travel forward on the newest step: a say
 * turn is persisted as a pure append, so a value written to an earlier step
 * would never reach the store.
 * <p>
 * Tenant resolution matches {@code checkCostBudget}'s callers exactly: the
 * single default tenant.
 */
@ApplicationScoped
public class TurnCostMeter {

    private static final Logger LOGGER = Logger.getLogger(TurnCostMeter.class);

    /** Counter of settle-time charges, tagged {@code outcome}. */
    static final String METRIC = "eddi.tenant.cost.metering";

    private final TenantQuotaService tenantQuotaService;
    private final MeterRegistry meterRegistry;

    /**
     * Receives every charge the tenant counter accepted (the attribution SPI). Code
     * built without CDI passes {@link SpendSinks#NONE}.
     */
    private final SpendSinks spendSinks;

    @Inject
    public TurnCostMeter(TenantQuotaService tenantQuotaService, MeterRegistry meterRegistry, SpendSinks spendSinks) {
        this.tenantQuotaService = tenantQuotaService;
        this.meterRegistry = meterRegistry;
        this.spendSinks = spendSinks;
    }

    /**
     * Charge the not-yet-metered part of the current step's cost, plus any charge
     * an earlier settle could not record, to the default tenant. Unpriced turns
     * with nothing pending touch neither the store nor the step.
     *
     * @return the amount charged (0 when nothing was)
     */
    public double meterSettledStep(IConversationMemory memory) {
        try {
            return meterAndRecord(memory);
        } finally {
            releaseHolds(memory);
        }
    }

    /**
     * Gives back what the turn held against the budget (the hard ceiling), after
     * the charge: charging first means the money is counted as spent before it
     * stops being counted as held, never in neither.
     */
    private void releaseHolds(IConversationMemory memory) {
        try {
            if (memory != null && memory.getTenantCostHolds() != null) {
                tenantQuotaService.releaseHolds(OrgQuotaKeys.current(tenantQuotaService.getDefaultTenantId()), memory.getTenantCostHolds());
            }
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Releasing the cost holds of conversation %s failed — they expire on their own",
                    sanitize(memory.getConversationId()));
        }
    }

    private double meterAndRecord(IConversationMemory memory) {
        try {
            var step = memory != null ? memory.getCurrentStep() : null;
            if (step == null) {
                return 0.0;
            }
            // getData is an exact-key lookup; getLatestData would prefix-match.
            double cost = valueOf(step.getData(MemoryKeys.AUDIT_COST));
            double alreadyMetered = valueOf(step.getData(MemoryKeys.AUDIT_METERED_COST));
            double delta = cost - alreadyMetered;
            // !(delta > 0), not delta <= 0: NaN fails every comparison.
            if (!Double.isFinite(delta) || !(delta > 0.0)) {
                delta = 0.0;
            }
            double pending = outstanding(memory, step);
            double charge = delta + pending;
            if (!(charge > 0.0)) {
                return 0.0;
            }

            String tenantId = OrgQuotaKeys.current(tenantQuotaService.getDefaultTenantId());
            QuotaCheckResult result = tenantQuotaService.recordCost(tenantId, charge);
            // Either way this step's cost is now accounted for: charged, or pending.
            step.storeData(new Data<>(MemoryKeys.AUDIT_METERED_COST, cost));
            if (result.accountingUnavailable()) {
                step.storeData(new Data<>(MemoryKeys.AUDIT_PENDING_COST, charge));
                // the dollars are carried, so their attribution is too
                long[] carriedSpend = outstandingSpend(memory, step);
                long[] unreported = SpendEvents.takeUnreported(memory);
                step.storeData(new Data<>(MemoryKeys.AUDIT_PENDING_SPEND, spendMap(carriedSpend[0] + unreported[0],
                        carriedSpend[1] + unreported[1], carriedSpend[2] + unreported[2])));
                count("unavailable");
                LOGGER.warnf("Could not charge $%.6f of conversation %s to tenant '%s' — quota accounting unavailable; "
                        + "carried to its next settle", charge, sanitize(memory.getConversationId()), sanitize(tenantId));
                return 0.0;
            }
            long[] carriedSpend = pending > 0.0 ? outstandingSpend(memory, step) : new long[3];
            if (pending > 0.0) {
                step.storeData(new Data<>(MemoryKeys.AUDIT_PENDING_COST, 0.0));
                step.storeData(new Data<>(MemoryKeys.AUDIT_PENDING_SPEND, spendMap(0, 0, 0)));
            }
            count(result.allowed() ? "recorded" : "over_budget");
            if (!result.allowed()) {
                // The refusals that follow name only the tenant; this names who used it up.
                LOGGER.warnf("The monthly cost budget of tenant '%s' is used up: the last charge was %s by agent %s (version %s), "
                        + "conversation %s", sanitize(tenantId), DocumentSpendGate.usd(charge), sanitize(memory.getAgentId()),
                        memory.getAgentVersion(),
                        sanitize(memory.getConversationId()));
            }
            spendSinks.fire(SpendEvents.forTurn(memory, tenantId, charge, carriedSpend));
            return charge;
        } catch (RuntimeException e) {
            count("error");
            LOGGER.errorf(e, "Metering the turn cost of conversation %s failed — the turn is unaffected",
                    sanitize(memory != null ? memory.getConversationId() : null));
            return 0.0;
        }
    }

    /**
     * The charge still owed from an earlier settle: this step's own
     * {@code audit:pending_cost} when it has one (a pause that settled during an
     * outage, or the value an undo or redo copied from the step it moved aside —
     * see {@code ConversationMemory.carryPendingCost}), otherwise the newest
     * earlier step's. {@code 0.0} is how a recovered charge is recorded, so the
     * newest value is always the current one.
     */
    private static double outstanding(IConversationMemory memory, IWritableConversationStep step) {
        IData<?> own = step.getData(MemoryKeys.AUDIT_PENDING_COST);
        if (own != null) {
            return finiteOrZero(valueOf(own));
        }
        var previous = memory.getPreviousSteps();
        if (previous == null) {
            return 0.0;
        }
        List<IData<Object>> perStep = previous.getExactDataPerStep(MemoryKeys.AUDIT_PENDING_COST);
        for (int i = perStep.size() - 1; i >= 0; i--) {
            if (perStep.get(i) != null) {
                return finiteOrZero(valueOf(perStep.get(i)));
            }
        }
        return 0.0;
    }

    /**
     * The attribution carried with the pending charge, newest value wins; zeros
     * when none.
     */
    private static long[] outstandingSpend(IConversationMemory memory, IWritableConversationStep step) {
        IData<?> own = step.getData(MemoryKeys.AUDIT_PENDING_SPEND);
        if (own == null && memory.getPreviousSteps() != null) {
            List<IData<Object>> perStep = memory.getPreviousSteps().getExactDataPerStep(MemoryKeys.AUDIT_PENDING_SPEND);
            for (int i = perStep.size() - 1; i >= 0 && own == null; i--) {
                own = perStep.get(i);
            }
        }
        if (own != null && own.getResult() instanceof Map<?, ?> map) {
            return new long[]{asLong(map.get("unpricedCalls")), asLong(map.get("inputTokens")), asLong(map.get("outputTokens"))};
        }
        return new long[3];
    }

    private static Map<String, Long> spendMap(long unpricedCalls, long inputTokens, long outputTokens) {
        return Map.of("unpricedCalls", unpricedCalls, "inputTokens", inputTokens, "outputTokens", outputTokens);
    }

    private static long asLong(Object value) {
        return value instanceof Number n ? Math.max(0L, n.longValue()) : 0L;
    }

    private static double finiteOrZero(double value) {
        return Double.isFinite(value) && value > 0.0 ? value : 0.0;
    }

    private void count(String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter(METRIC, "outcome", outcome).increment();
        }
    }

    private static double valueOf(IData<?> data) {
        return data != null && data.getResult() instanceof Number n ? n.doubleValue() : 0.0;
    }
}
