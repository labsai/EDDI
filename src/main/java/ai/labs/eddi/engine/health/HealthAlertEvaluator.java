/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.alerts.AlertEngine;
import ai.labs.eddi.engine.alerts.AlertRuleValidator;
import ai.labs.eddi.engine.alerts.AlertSettings;
import ai.labs.eddi.engine.alerts.IAlertRuleStore;
import ai.labs.eddi.engine.alerts.model.AlertCondition.HealthTrigger;
import ai.labs.eddi.engine.alerts.model.AlertMatch;
import ai.labs.eddi.engine.alerts.model.AlertRule;
import ai.labs.eddi.engine.alerts.model.AlertSource;
import ai.labs.eddi.engine.health.HealthPeriods.Window;
import ai.labs.eddi.engine.health.HealthPortfolioService.AgentRef;
import ai.labs.eddi.engine.health.HealthPortfolioService.Assessment;
import ai.labs.eddi.engine.health.model.HealthAlertState;
import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import ai.labs.eddi.engine.health.report.HealthReports.Measure;
import ai.labs.eddi.engine.health.report.HealthReports.Reason;
import ai.labs.eddi.engine.security.spaces.AccessScope;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Evaluates the {@code HEALTH} alert rules (plan §6.4) after each rollup pass —
 * never in a turn — and fires through the existing alert engine, so dedupe,
 * throttle, digest and delivery are those of every other alert. Health only
 * alerts, it never acts (plan decision 7).
 * <p>
 * Every agent a rule covers is judged over the last {@value #STATUS_DAYS} days
 * — the portfolio's default period, and with the same rules
 * ({@link HealthPortfolioService#assess}) — and three conditions are checked:
 * <ul>
 * <li><b>STATUS_CHANGE</b>: the status is one of the rule's statuses
 * ({@code WATCH}, {@code NEEDS_ATTENTION} by default) and differs from the one
 * the rule saw last. A rule that has not seen the agent yet reports a status in
 * its list once — so a new rule tells you what already needs attention.</li>
 * <li><b>BURN_RATE</b>: the agent-caused failure rate over the SLO's error
 * budget ({@code 1 − slo.agentTurnSuccess}) is at least {@value #BURN_FACTOR}×
 * in the long window (the last {@value #LONG_WINDOW_DAYS} UTC days, today
 * included) <em>and</em> in the short one (today), each with at least
 * {@code slo.minTurnsForBurnAlert} turns — the volume floor that keeps two
 * failures out of three turns from paging anyone. Whole days, because the
 * rollup keeps daily rows.</li>
 * <li><b>CRITICAL_TREND</b>: a critical measure of the profile got
 * significantly worse against the previous {@value #STATUS_DAYS} days, by at
 * least the status rules' effect floor.</li>
 * </ul>
 * Each condition fires when it <em>starts</em> (what the rule saw last is kept
 * per rule and agent in {@link IHealthAlertStateStore}), not again while it
 * lasts. The state moves on only for what was recorded: a condition whose fire
 * failed (or found no alert engine) stays "not seen", so the next pass fires it
 * again. An agent with a day of the windows still waiting for the rollup since
 * before this pass (a pass that ran out of time, a failed day) is not judged at
 * all until its rows are complete: a half-finished day would read as a drop in
 * traffic or a change of rates. Never throws: a failure is logged and the next
 * pass tries again.
 */
@ApplicationScoped
public class HealthAlertEvaluator {

    private static final Logger LOGGER = Logger.getLogger(HealthAlertEvaluator.class);

    static final int STATUS_DAYS = 7;
    static final int LONG_WINDOW_DAYS = 3;
    static final double BURN_FACTOR = 2.0;
    /** Rounding tolerance of the burn comparison: an exact 2x burn counts. */
    static final double BURN_EPSILON = 1e-9;
    /** States not refreshed this long belong to rules no longer evaluated. */
    static final Duration STATE_RETENTION = Duration.ofDays(30);
    /** Descriptors read per page while listing every agent. */
    static final int PAGE = 200;

    static final String CONDITION_BURN = "burn";
    static final String CONDITION_TREND = "trend:";

    private final IAlertRuleStore ruleStore;
    private final Instance<AlertEngine> engine;
    private final AlertSettings alertSettings;
    private final HealthPortfolioService portfolio;
    private final IHealthAlertStateStore stateStore;
    private final IDocumentDescriptorStore descriptorStore;
    private final IHealthDirtyDayStore dirtyStore;
    private final Clock clock;

    /**
     * The health profiles — the Apdex T an agent's rows must be counted under.
     * Field-injected and null-checked: tests build this class by hand.
     */
    @Inject
    Instance<HealthProfiles> profiles;

    @Inject
    public HealthAlertEvaluator(IAlertRuleStore ruleStore, Instance<AlertEngine> engine, AlertSettings alertSettings,
            HealthPortfolioService portfolio, IHealthAlertStateStore stateStore, IDocumentDescriptorStore descriptorStore,
            IHealthDirtyDayStore dirtyStore) {
        this(ruleStore, engine, alertSettings, portfolio, stateStore, descriptorStore, dirtyStore, Clock.systemUTC());
    }

    HealthAlertEvaluator(IAlertRuleStore ruleStore, Instance<AlertEngine> engine, AlertSettings alertSettings, HealthPortfolioService portfolio,
            IHealthAlertStateStore stateStore, IDocumentDescriptorStore descriptorStore, IHealthDirtyDayStore dirtyStore, Clock clock) {
        this.ruleStore = ruleStore;
        this.engine = engine;
        this.alertSettings = alertSettings;
        this.portfolio = portfolio;
        this.stateStore = stateStore;
        this.descriptorStore = descriptorStore;
        this.dirtyStore = dirtyStore;
        this.clock = clock;
    }

    /** One fire, for tests and logs. */
    record Fired(String ruleId, String agentId, String condition, AlertMatch match) {
    }

    /** Evaluates every enabled HEALTH rule; never throws. */
    public void evaluate() {
        evaluate(clock.instant());
    }

    /**
     * Evaluates every enabled HEALTH rule after the rollup pass that started at
     * {@code passStarted}; never throws.
     */
    public void evaluate(Instant passStarted) {
        try {
            evaluateRules(passStarted);
        } catch (RuntimeException e) {
            LOGGER.warnf("The Agent Health alert evaluation failed; the next rollup pass tries again: %s", sanitize(e.getMessage()));
        }
    }

    /** @return what fired */
    List<Fired> evaluateRules() {
        return evaluateRules(clock.instant());
    }

    /** @return what fired */
    List<Fired> evaluateRules(Instant passStarted) {
        List<Fired> fired = new ArrayList<>();
        if (alertSettings != null && !alertSettings.enabled()) {
            return fired;
        }
        List<AlertRule> rules = ruleStore.findEnabled().stream().filter(r -> r.enabled() && r.source() == AlertSource.HEALTH
                && r.condition() != null && r.condition().healthTriggers() != null && r.scope() != null).toList();
        if (rules.isEmpty()) {
            return fired;
        }
        Set<String> agentIds = new LinkedHashSet<>();
        boolean everyAgent = rules.stream().anyMatch(r -> r.scope().allAgents());
        if (everyAgent) {
            agentIds.addAll(allAgents());
        }
        rules.forEach(r -> agentIds.addAll(r.scope().agentIds()));
        if (agentIds.isEmpty()) {
            return fired;
        }
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        Window window = new Window(today.minusDays(STATUS_DAYS - 1L), today);
        agentIds.removeIf(agentId -> !rolledUp(agentId, window.baseline().from(), passStarted));
        if (agentIds.isEmpty()) {
            return fired;
        }
        Map<String, Assessment> assessed = new LinkedHashMap<>(
                portfolio.assess(agentIds.stream().map(id -> new AgentRef(id, null)).toList(), window));
        assessed.values().removeIf(a -> !countedUnderProfile(a));
        Instant now = clock.instant();
        // An assessment on degraded reads (outcomes or profiles unreadable, a backfill
        // pending) is not acted on: its agent keeps the state it had, so neither a
        // judgement on missing data nor the recovery from it pages anyone.
        assessed.values().removeIf(a -> {
            if (!a.complete()) {
                LOGGER.debugf("HEALTH alerts of agent %s wait for complete inputs", sanitize(a.agent().agentId()));
            }
            return !a.complete();
        });
        for (AlertRule rule : rules) {
            List<String> covered = rule.scope().allAgents()
                    ? List.copyOf(assessed.keySet())
                    : rule.scope().agentIds().stream().filter(assessed::containsKey).toList();
            if (covered.isEmpty()) {
                continue;
            }
            try {
                Map<String, HealthAlertState> before = stateStore.read(rule.id(), covered);
                List<HealthAlertState> after = new ArrayList<>();
                for (String agentId : covered) {
                    Assessment a = assessed.get(agentId);
                    after.add(evaluate(rule, a, before.get(agentId), today, now, fired));
                }
                stateStore.write(after);
            } catch (RuntimeException e) {
                // One rule's state store failure does not keep the other rules from running.
                LOGGER.warnf("The HEALTH alerts of rule %s failed; the next rollup pass tries again: %s", sanitize(rule.id()),
                        sanitize(e.getMessage()));
            }
        }
        try {
            stateStore.deleteEvaluatedBefore(now.minus(STATE_RETENTION));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not delete stale Agent Health alert states: %s", e.getMessage());
        }
        return fired;
    }

    /**
     * Whether the agent's daily rows from {@code from} on are complete: no day of
     * them was waiting for the rollup before this pass started, and none has failed
     * a rollup — a failed day is deferred, which moves its mark past the pass
     * start, but its rows are still stale. A day only marked during the pass is new
     * traffic, not a half-finished rollup. The lookup is bounded below by
     * {@code from}: an older pending day outside the window must not hide a newer
     * one inside it. A store that cannot answer counts as not complete — the next
     * pass asks again.
     */
    boolean rolledUp(String agentId, LocalDate from, Instant passStarted) {
        if (dirtyStore == null) {
            return true;
        }
        try {
            Optional<LocalDate> pending = dirtyStore.earliestPendingFrom(agentId, from, passStarted);
            if (pending.isPresent()) {
                LOGGER.debugf("HEALTH alerts of agent %s wait for the rollup of %s", sanitize(agentId), pending.get());
                return false;
            }
            return true;
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not read the pending rollup days of agent %s: %s", sanitize(agentId), e.getMessage());
            return false;
        }
    }

    /**
     * Whether every timed row of the assessment was counted under the Apdex
     * threshold T of the profile it was judged by. A profile change marks the days
     * for a recount under the new T, but a change late in a pass can land after the
     * pending check: the pass would then judge the new profile against rows still
     * counted under the old T — a uniform set the mixed-threshold detection does
     * not reject, and an alert already sent cannot be recalled. Such an agent waits
     * for the recount, as one with a pending day does. Without a way to know the
     * effective T the rows are taken as they are.
     */
    boolean countedUnderProfile(Assessment a) {
        Long t = a.profile() == null ? null : a.profile().apdexTMs();
        if (t == null && profiles != null && profiles.isResolvable()) {
            try {
                t = profiles.get().apdexTMs(a.agent().agentId());
            } catch (RuntimeException e) {
                return true;
            }
        }
        if (t == null || a.rows() == null) {
            return true;
        }
        for (HealthTurnAggregate row : a.rows()) {
            if (row.durationCount() > 0 && row.apdexTMs() != t) {
                LOGGER.debugf("HEALTH alerts of agent %s wait for the recount of its rows under the Apdex threshold %d ms",
                        sanitize(a.agent().agentId()), t);
                return false;
            }
        }
        return true;
    }

    /** One rule, one agent: fires what started and answers the new state. */
    HealthAlertState evaluate(AlertRule rule, Assessment a, HealthAlertState before, LocalDate today, Instant now, List<Fired> fired) {
        String agentId = a.agent().agentId();
        // A state older than the retention window is as good as swept, whether or not
        // a cleanup ran (a rule disabled for longer never reaches it): it is first
        // sight, never a stale status or a stale transition identity.
        if (before != null && before.evaluatedAt() != null && before.evaluatedAt().isBefore(now.minus(STATE_RETENTION))) {
            before = null;
        }
        List<HealthTrigger> triggers = rule.condition().healthTriggers();
        String status = a.verdict().status();
        List<String> active = new ArrayList<>();
        List<String> wasActive = before == null ? List.of() : before.active();
        // What this evaluation starts from: a retry after an interruption reads the
        // same
        // stored state, so its alerts carry the same transition identity and dedupe.
        // A rule seen for the first time (or whose state was swept and re-enabled)
        // starts from the evaluation day, never a constant: its first-observation event
        // must not collide with an older one.
        Instant start = before == null || before.evaluatedAt() == null ? today.atStartOfDay(ZoneOffset.UTC).toInstant() : before.evaluatedAt();
        String from = String.valueOf(start.toEpochMilli());
        // Whether an alert was not recorded: the state then keeps its starting point,
        // so the retry computes the same transition identity as this attempt (an
        // insert that succeeded before the failure is then a duplicate).
        boolean[] unrecorded = {false};
        // While outcomes are still being evaluated, the status and the effectiveness
        // measures are partial: what they say is neither alerted nor remembered, and
        // what the rule saw stays. The burn reads only daily rows and runs as always.
        boolean partial = a.outcomesPending();
        if (partial) {
            status = before == null ? null : before.status();
            wasActive.stream().filter(key -> key.startsWith(CONDITION_TREND)).forEach(active::add);
        }

        if (!partial && triggers.contains(HealthTrigger.STATUS_CHANGE)) {
            List<String> statuses = rule.condition().healthStatuses() == null
                    ? AlertRuleValidator.HEALTH_STATUSES
                    : rule.condition().healthStatuses();
            String previous = before == null ? null : before.status();
            // Entering a watched status, or a worse one among them; a recovery within
            // them (NEEDS_ATTENTION to WATCH) is recorded but does not page.
            boolean worse = previous == null || !statuses.contains(previous)
                    || HealthStatusRules.Verdict.rank(status) > HealthStatusRules.Verdict.rank(previous);
            if (status != null && statuses.contains(status) && !status.equals(previous) && worse) {
                List<String> matched = new ArrayList<>();
                matched.add("status " + (previous == null ? "" : previous + " → ") + status);
                a.verdict().reasons().stream().filter(r -> !"INFO".equals(r.severity())).limit(2).map(Reason::text).forEach(matched::add);
                if (!fire(rule, AlertMatch.health(matched, status, previous, null), agentId, "status:" + status, from, fired)) {
                    // Not recorded: keep what the rule saw, so the next pass fires again.
                    status = previous;
                    unrecorded[0] = true;
                }
            }
        }
        if (triggers.contains(HealthTrigger.BURN_RATE)) {
            Burn burn = burn(a.rows(), today, a.profile());
            if (burn.active()) {
                if (wasActive.contains(CONDITION_BURN) || fire(rule,
                        AlertMatch.health(List.of(burn.describe(a.profile())), a.verdict().status(), null, "agentFailureRate"), agentId,
                        CONDITION_BURN, from, fired)) {
                    active.add(CONDITION_BURN);
                } else {
                    unrecorded[0] = true;
                }
            } else if (burn.holdsActive() && wasActive.contains(CONDITION_BURN)) {
                // Only today has too few turns to tell while the long window still burns: an
                // ongoing burn stays active, so it does not page again once today has enough
                // turns (after midnight UTC). A recovered long window, or one that lacks
                // turns itself, ends it.
                active.add(CONDITION_BURN);
            }
        }
        if (!partial && triggers.contains(HealthTrigger.CRITICAL_TREND)) {
            for (Measure m : a.measures()) {
                if (!m.critical() || a.profile().ignored(m.id()) != null || !HealthStatusRules.worsened(m)) {
                    continue;
                }
                String key = CONDITION_TREND + m.id();
                if (wasActive.contains(key)) {
                    active.add(key);
                    continue;
                }
                String text = HealthStatusRules.reason(m, HealthStatusRules.AMBER, true, null).text();
                if (fire(rule, AlertMatch.health(List.of("critical measure worse: " + text), a.verdict().status(), null, m.id()), agentId, key,
                        from, fired)) {
                    active.add(key);
                } else {
                    unrecorded[0] = true;
                }
            }
        }
        return new HealthAlertState(rule.id(), agentId, status, active, unrecorded[0] ? start : now);
    }

    /**
     * Fires through the engine.
     *
     * @return whether the alert was recorded (or deduplicated against one that was)
     *         — {@code false} when the engine failed or is not there, so the caller
     *         leaves the condition unseen and the next pass tries again
     */
    private boolean fire(AlertRule rule, AlertMatch match, String agentId, String condition, String from,
                         List<Fired> fired) {
        if (engine == null || !engine.isResolvable()) {
            LOGGER.debugf("No alert engine; the HEALTH alert of rule %s for agent %s waits for the next pass", sanitize(rule.id()),
                    sanitize(agentId));
            return false;
        }
        try {
            engine.get().fireHealth(rule, match, agentId, condition, from);
            fired.add(new Fired(rule.id(), agentId, condition, match));
            return true;
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not record the HEALTH alert of rule %s for agent %s (retried next pass): %s", sanitize(rule.id()),
                    sanitize(agentId), sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * The error-budget burn of the long and the short window: turns and
     * agent-caused failures of each, the budget ({@code 1 − SLO}) and the volume
     * floor.
     */
    record Burn(long longTurns, long longFailed, long shortTurns, long shortFailed, double budget, int floor) {

        Double longBurn() {
            return longTurns <= 0 || budget <= 0 ? null : ((double) longFailed / longTurns) / budget;
        }

        Double shortBurn() {
            return shortTurns <= 0 || budget <= 0 ? null : ((double) shortFailed / shortTurns) / budget;
        }

        boolean active() {
            Double l = longBurn();
            Double s = shortBurn();
            // With a tolerance: 2 failures in 100 turns against an SLO of 0.99 is exactly
            // 2x, but 1 - 0.99 is a hair above 0.01 in floating point.
            return longTurns >= floor && shortTurns >= floor && l != null && s != null && l >= BURN_FACTOR - BURN_EPSILON
                    && s >= BURN_FACTOR - BURN_EPSILON;
        }

        /**
         * Too few turns to tell — today's after midnight UTC, typically. Unknown is not
         * "ended": a burn already alerted stays active instead of alerting again once
         * the day has enough turns.
         */
        boolean undecided() {
            return longTurns < floor || shortTurns < floor;
        }

        /**
         * Only the short window lacks turns, and the long window is decided and still
         * burning: the one case where an alerted burn is carried forward.
         */
        boolean holdsActive() {
            Double l = longBurn();
            return shortTurns < floor && longTurns >= floor && l != null && l >= BURN_FACTOR - BURN_EPSILON;
        }

        String describe(EffectiveHealthProfile profile) {
            return String.format(Locale.ROOT,
                    "error budget burning %.1fx over the last %d days and %.1fx today (SLO %s of turns without an agent-caused failure; "
                            + "%d and %d turns)",
                    longBurn(), LONG_WINDOW_DAYS, shortBurn(), HealthStatusRules.format("ratio", profile.agentTurnSuccess()), longTurns,
                    shortTurns);
        }
    }

    static Burn burn(List<HealthTurnAggregate> rows, LocalDate today, EffectiveHealthProfile profile) {
        LocalDate longFrom = today.minusDays(LONG_WINDOW_DAYS - 1L);
        long longTurns = 0;
        long longFailed = 0;
        long shortTurns = 0;
        long shortFailed = 0;
        for (HealthTurnAggregate row : rows) {
            if (row.day().isBefore(longFrom) || row.day().isAfter(today)) {
                continue;
            }
            longTurns += row.turns();
            longFailed += row.agentFailedTurns();
            if (row.day().equals(today)) {
                shortTurns += row.turns();
                shortFailed += row.agentFailedTurns();
            }
        }
        return new Burn(longTurns, longFailed, shortTurns, shortFailed, 1 - profile.agentTurnSuccess(), profile.minTurnsForBurnAlert());
    }

    /** Every agent of the deployment, at most {@link HealthAccess#MAX_AGENTS}. */
    List<String> allAgents() {
        List<String> agents = new ArrayList<>();
        try {
            for (int index = 0; agents.size() < HealthAccess.MAX_AGENTS; index++) {
                List<DocumentDescriptor> page = descriptorStore.readDescriptors(HealthAccess.AGENT_DESCRIPTOR_TYPE, "", index, PAGE, false,
                        AccessScope.unrestricted());
                for (DocumentDescriptor descriptor : page) {
                    IResourceStore.IResourceId id = descriptor.getResource() == null
                            ? null
                            : RestUtilities.extractResourceId(descriptor.getResource());
                    if (id != null && id.getId() != null) {
                        agents.add(id.getId());
                    }
                }
                if (page.size() < PAGE) {
                    break;
                }
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            return agents;
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.warnf("Could not list the agents for the HEALTH alerts: %s", sanitize(e.getMessage()));
        }
        return agents;
    }
}
