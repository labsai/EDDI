/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.spend;

import ai.labs.eddi.engine.org.OrgQuotaKeys;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.memory.TenantCostHolds;
import ai.labs.eddi.engine.pricing.SpendOwner;
import ai.labs.eddi.engine.pricing.SystemSpendMeter;
import ai.labs.eddi.engine.pricing.SpendCharge;
import ai.labs.eddi.engine.pricing.SpendOutbox;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.OptionalDouble;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Admits and records model spend made on behalf of a document owner (a summary
 * job, the modality bridge): the <b>cumulative daily ceilings</b> per user and
 * per team space, on top of the tenant budget.
 * <p>
 * <b>Admission order</b> ({@link #admit}): the tenant's monthly budget
 * ({@link TenantQuotaService}), then the user's daily ceiling, then the team's.
 * The per-document ceiling ({@code documents.summary.maxCostPerDocument}) is
 * the caller's, checked after this. The first ceiling that refuses is reported
 * with the spend so far and the ceiling. Admission fails closed: a budget or
 * bucket that cannot be read refuses.
 * <p>
 * The daily ceilings are a pre-flight check, not a reservation: two calls
 * admitted at the same moment can together pass a ceiling by what they then
 * spend. The tenant budget is held instead, when the deployment has cost
 * reservations on and the caller passes its holds
 * ({@link #admit(SpendOwner, double, TenantCostHolds)}). An owner with neither
 * a user nor a team space is refused while any daily ceiling is set. The
 * ceilings bound cumulative spend over a day; the per-document ceiling and the
 * per-user job limits bound what is in flight.
 * <p>
 * <b>Recording</b> ({@link #record}) is called by the owner variant of
 * {@link SystemSpendMeter} ({@code charge(SpendOwner, …)}) — callers charge
 * through the meter, which also charges the tenant and the spend sinks. Each
 * charge is one atomic increment of the user's and the team's bucket for the
 * current UTC day.
 */
@ApplicationScoped
public class DocumentSpendGate {

    private static final Logger LOGGER = Logger.getLogger(DocumentSpendGate.class);

    /** Why an admission was refused. */
    public enum Refusal {
        /** The tenant's monthly budget would be exceeded. */
        TENANT_BUDGET,
        /** The user's daily document ceiling would be exceeded. */
        USER_DAILY_CEILING,
        /** The team space's daily document ceiling would be exceeded. */
        TEAM_DAILY_CEILING,
        /** A budget or counter could not be read; refused for safety. */
        ACCOUNTING_UNAVAILABLE,
        /**
         * A daily ceiling is configured but the owner names neither a user nor a team
         * space, so no daily counter could bound the work.
         */
        NO_ACCOUNTABLE_SUBJECT
    }

    /**
     * The answer to {@link #admit}.
     *
     * @param admitted
     *            whether the work may start
     * @param refusal
     *            why not, or null when admitted
     * @param spentUsd
     *            for a daily ceiling: what the subject has spent today; NaN
     *            otherwise
     * @param ceilingUsd
     *            for a daily ceiling: the ceiling; NaN otherwise
     * @param estimateUsd
     *            the estimate that was checked
     * @param message
     *            one sentence naming the ceiling and both numbers, or null when
     *            admitted; contains no user or team identifier
     */
    public record Admission(boolean admitted, Refusal refusal, double spentUsd, double ceilingUsd, double estimateUsd, String message) {

        static Admission granted(double estimateUsd) {
            return new Admission(true, null, Double.NaN, Double.NaN, estimateUsd, null);
        }

        static Admission refused(Refusal refusal, double spentUsd, double ceilingUsd, double estimateUsd, String message) {
            return new Admission(false, refusal, spentUsd, ceilingUsd, estimateUsd, message);
        }
    }

    private final TenantQuotaService tenantQuotaService;
    private final IDocumentSpendStore store;
    private final Supplier<DocumentSpendLimits> limits;
    private final Clock clock;
    private final SpendOutbox outbox;

    @Inject
    public DocumentSpendGate(TenantQuotaService tenantQuotaService, IDocumentSpendStore store, DocumentSettings settings, SpendOutbox outbox) {
        this(tenantQuotaService, store, settings::spendLimits, Clock.systemUTC(), outbox);
    }

    /** Explicit limits and clock, an outbox in memory only (tests). */
    public DocumentSpendGate(TenantQuotaService tenantQuotaService, IDocumentSpendStore store, Supplier<DocumentSpendLimits> limits, Clock clock) {
        this(tenantQuotaService, store, limits, clock, new SpendOutbox(tenantQuotaService, store, null, null, clock));
    }

    /** Everything explicit (tests). */
    public DocumentSpendGate(TenantQuotaService tenantQuotaService, IDocumentSpendStore store, Supplier<DocumentSpendLimits> limits, Clock clock,
            SpendOutbox outbox) {
        this.outbox = outbox;
        this.tenantQuotaService = tenantQuotaService;
        this.store = store;
        this.limits = limits;
        this.clock = clock;
    }

    /**
     * Whether work estimated at {@code estimateUsd} may start for {@code owner}. An
     * unpriced model's estimate is 0: it passes every ceiling not yet reached (no
     * price is invented), and its calls are counted when charged.
     * <p>
     * A pre-flight check of the tenant budget: it does not see the holds of the
     * tenant's hard ceiling. A caller in a deployment with cost reservations on
     * admits through {@link #admit(SpendOwner, double, TenantCostHolds)} instead.
     *
     * @param estimateUsd
     *            the caller's estimate; a non-finite or negative value counts as 0
     */
    public Admission admit(SpendOwner owner, double estimateUsd) {
        return admit(owner, estimateUsd, null);
    }

    /**
     * {@link #admit(SpendOwner, double)}, holding the estimate against the tenant's
     * hard ceiling when the deployment has cost reservations on
     * ({@link TenantQuotaService#costReservationEnabled()}): the hold is taken with
     * {@link TenantQuotaService#holdForCall} and recorded on {@code holds}, so work
     * admitted at the same moment on any node cannot together pass the tenant's
     * limit. A refusal gives back the hold this call took. The caller keeps the
     * holds until the work's cost is charged
     * ({@code SystemSpendMeter.charge(SpendOwner, …)}) and then gives them back
     * with {@link #releaseHolds}.
     *
     * @param holds
     *            where a hold is recorded; {@code null} for the pre-flight check
     *            only
     */
    public Admission admit(SpendOwner owner, double estimateUsd, TenantCostHolds holds) {
        double estimate = Double.isFinite(estimateUsd) && estimateUsd > 0.0 ? estimateUsd : 0.0;
        double heldBefore = holds != null ? holds.heldUsd() : 0.0;
        Admission tenant = admitTenant(owner, estimate, holds, heldBefore);
        if (tenant != null) {
            return tenant;
        }
        Admission daily = admitDaily(owner, estimate);
        if (daily != null && !daily.admitted()) {
            giveBack(owner, holds, heldBefore);
            return daily;
        }
        return Admission.granted(estimate);
    }

    /**
     * Gives back what {@code holds} holds against the owner's tenant, once the
     * admitted work has been charged. Never throws.
     */
    public void releaseHolds(SpendOwner owner, TenantCostHolds holds) {
        if (tenantQuotaService == null || holds == null) {
            return;
        }
        try {
            tenantQuotaService.releaseHolds(tenantOf(owner), holds);
        } catch (RuntimeException e) {
            LOGGER.warnf("Releasing the document work's cost holds failed; they expire on their own: %s", sanitize(e.getMessage()));
        }
    }

    /** The daily ceilings: a refusal, or null when they admit. */
    private Admission admitDaily(SpendOwner owner, double estimate) {
        DocumentSpendLimits current;
        try {
            current = limits.get();
        } catch (RuntimeException e) {
            // A malformed eddi.documents.spend.* value: fail closed, like an unreadable
            // counter.
            LOGGER.warnf("Document spend admission failed closed: the daily ceilings could not be read: %s", sanitize(e.getMessage()));
            return Admission.refused(Refusal.ACCOUNTING_UNAVAILABLE, Double.NaN, Double.NaN, estimate,
                    "Document work was not started: the daily document spend ceilings could not be read.");
        }
        boolean ceilingSet = current.maxPerUserPerDayUsd().isPresent() || current.maxPerTeamPerDayUsd().isPresent();
        if (owner == null || isBlank(owner.userId()) && isBlank(owner.teamSpaceId())) {
            // No bucket to count it in: a configured ceiling (0 included) could not bound
            // it, so it is refused rather than left to the tenant budget alone
            return ceilingSet
                    ? Admission.refused(Refusal.NO_ACCOUNTABLE_SUBJECT, Double.NaN, Double.NaN, estimate,
                            "Document work was not started: a daily document spend ceiling is set, and this work names no user or "
                                    + "team space to count it against.")
                    : null;
        }
        long today = today();
        Admission user = admitDaily(SubjectKind.USER, owner.userId(), current.maxPerUserPerDayUsd(), today, estimate);
        if (user != null) {
            return user;
        }
        return admitDaily(SubjectKind.TEAM, owner.teamSpaceId(), current.maxPerTeamPerDayUsd(), today, estimate);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private String tenantOf(SpendOwner owner) {
        return owner != null && owner.tenantId() != null ? owner.tenantId() : OrgQuotaKeys.current(tenantQuotaService.getDefaultTenantId());
    }

    /** Gives back what this admission held beyond {@code heldBefore}. */
    private void giveBack(SpendOwner owner, TenantCostHolds holds, double heldBefore) {
        if (tenantQuotaService == null || holds == null || holds.heldUsd() <= heldBefore) {
            return;
        }
        try {
            tenantQuotaService.shrinkHolds(tenantOf(owner), holds, heldBefore);
        } catch (RuntimeException e) {
            LOGGER.warnf("Giving back a refused document admission's cost hold failed; it expires on its own: %s", sanitize(e.getMessage()));
        }
    }

    /** A refusal by the tenant budget, or null when it admits. */
    private Admission admitTenant(SpendOwner owner, double estimate, TenantCostHolds holds, double heldBefore) {
        if (tenantQuotaService == null) {
            return null;
        }
        QuotaCheckResult result;
        try {
            String tenantId = tenantOf(owner);
            if (holds != null && tenantQuotaService.costReservationEnabled()) {
                result = tenantQuotaService.holdForCall(tenantId, holds, estimate);
                if (result != null && result.allowed() && holds.heldUsd() <= heldBefore) {
                    // Nothing needed holding (a zero estimate, no enabled budget): the
                    // read-only gate is the check, as for a call with reservations off
                    result = tenantQuotaService.checkCostBudget(tenantId, estimate);
                }
            } else {
                result = tenantQuotaService.checkCostBudget(tenantId, estimate);
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Document spend admission failed closed on the tenant budget: %s", sanitize(e.getMessage()));
            return Admission.refused(Refusal.ACCOUNTING_UNAVAILABLE, Double.NaN, Double.NaN, estimate,
                    "Document work was not started: the tenant's cost budget could not be read.");
        }
        if (result == null || result.allowed()) {
            return null;
        }
        if (result.accountingUnavailable()) {
            return Admission.refused(Refusal.ACCOUNTING_UNAVAILABLE, Double.NaN, Double.NaN, estimate,
                    "Document work was not started: the tenant's cost budget could not be read.");
        }
        return Admission.refused(Refusal.TENANT_BUDGET, Double.NaN, Double.NaN, estimate,
                "Document work was not started: the tenant's monthly cost budget is exhausted (estimate " + usd(estimate) + ").");
    }

    /** A refusal by one daily ceiling, or null when it admits or is not set. */
    private Admission admitDaily(SubjectKind kind, String subject, OptionalDouble ceiling, long today, double estimate) {
        if (ceiling.isEmpty() || subject == null || subject.isBlank()) {
            return null;
        }
        double limit = ceiling.getAsDouble();
        double spent;
        try {
            spent = store.spent(kind, subject, today);
        } catch (RuntimeException e) {
            LOGGER.debugf("Document spend admission failed closed on the %s counter: %s", kind, sanitize(e.getMessage()));
            return Admission.refused(Refusal.ACCOUNTING_UNAVAILABLE, Double.NaN, limit, estimate,
                    "Document work was not started: today's document spend could not be read.");
        }
        if (spent >= limit || spent + estimate > limit) {
            String who = kind == SubjectKind.USER ? "this user" : "this team";
            return Admission.refused(kind == SubjectKind.USER ? Refusal.USER_DAILY_CEILING : Refusal.TEAM_DAILY_CEILING, spent, limit, estimate,
                    "Document work was not started: today's document spend for " + who + " is " + usd(spent) + " of the " + usd(limit)
                            + " daily ceiling, and this work is estimated at " + usd(estimate) + ".");
        }
        return null;
    }

    /**
     * Adds one charge of {@code usd} to the owner's user and team buckets for today
     * (UTC). Never throws: the work already ran. A charge a counter cannot take now
     * is kept by the {@link SpendOutbox} and added to this day's bucket later.
     */
    public void record(SpendOwner owner, double usd) {
        if (owner == null) {
            return;
        }
        Instant now = clock.instant();
        int retentionDays = retentionDays();
        recordOne(SpendCharge.Target.USER_DAY, owner.userId(), now, usd, retentionDays);
        recordOne(SpendCharge.Target.TEAM_DAY, owner.teamSpaceId(), now, usd, retentionDays);
    }

    private void recordOne(SpendCharge.Target target, String subject, Instant now, double usd, int retentionDays) {
        if (!isBlank(subject)) {
            double amount = Double.isFinite(usd) && usd > 0.0 ? usd : 0.0;
            outbox.post(SpendCharge.daily(target, subject, epochDay(now), now, amount, retentionDays));
        }
    }

    /** The configured retention, or the default when it cannot be read. */
    private int retentionDays() {
        try {
            return limits.get().retentionDays();
        } catch (RuntimeException e) {
            LOGGER.warnf("Document spend retention could not be read; using %d days: %s", DocumentSpendLimits.DEFAULT_RETENTION_DAYS,
                    sanitize(e.getMessage()));
            return DocumentSpendLimits.DEFAULT_RETENTION_DAYS;
        }
    }

    /** Today, as a UTC epoch day. */
    long today() {
        return epochDay(clock.instant());
    }

    private static long epochDay(Instant at) {
        return LocalDate.ofInstant(at, ZoneOffset.UTC).toEpochDay();
    }

    /** {@code $0.25}; below a cent, four decimals ({@code $0.0030}). */
    public static String usd(double value) {
        return String.format(Locale.ROOT, value != 0.0 && Math.abs(value) < 0.01 ? "$%.4f" : "$%.2f", value);
    }
}
