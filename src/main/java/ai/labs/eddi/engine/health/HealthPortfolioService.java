/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.HealthMeasures.OutcomeStats;
import ai.labs.eddi.engine.health.HealthMeasures.PeriodData;
import ai.labs.eddi.engine.health.HealthMeasures.Totals;
import ai.labs.eddi.engine.health.HealthPeriods.Window;
import ai.labs.eddi.engine.health.HealthStatusRules.Verdict;
import ai.labs.eddi.engine.health.model.HealthOutcomeCount;
import ai.labs.eddi.engine.health.model.HealthPortfolioSessions;
import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import ai.labs.eddi.engine.health.model.HealthUsage;
import ai.labs.eddi.engine.health.report.HealthReports.Measure;
import ai.labs.eddi.engine.health.report.HealthReports.PlatformIncident;
import ai.labs.eddi.engine.health.report.HealthReports.Portfolio;
import ai.labs.eddi.engine.health.report.HealthReports.PortfolioItem;
import ai.labs.eddi.engine.health.report.HealthReports.Reason;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The portfolio — every agent the caller may view, with its status, top reason,
 * traffic, a few key measures and the platform incidents of the period.
 * <p>
 * <b>Status</b> (H4) is computed per agent by the same rules as the agent's own
 * report ({@link HealthStatusRules}), over the reliability, effectiveness and
 * efficiency measures under the agent's effective health profile — from the
 * daily rows and the session outcomes, each read for all agents at once. The
 * quality section never counts towards a status, so the portfolio reads no
 * ratings. Its reasons carry no change marker (markers are read per agent, by
 * the report).
 * <p>
 * <b>Ordering by attention</b>: the status's severity ({@code NEEDS_ATTENTION},
 * {@code WATCH}, {@code HEALTHY}, then {@code NOT_ENOUGH_DATA}); then the size
 * of the largest significant change for the worse
 * ({@link HealthMeasures#worsening}); then traffic; then name.
 * <p>
 * <b>Paging</b>: {@code nextCursor} is an offset into this order. The agents
 * are judged once per agent set and period and the result is kept for
 * {@code eddi.health.cache-ttl} (at most {@value #MAX_COMPUTED_ROWS} rows over
 * all kept portfolios), so the pages, sorts and status filters of one listing
 * order the same judgement while it lasts instead of judging every agent again;
 * once it has expired, an agent whose numbers changed can move, so a page may
 * repeat or skip one. A portfolio judged on inputs that could not all be read
 * (an incomplete assessment) is shown but not kept: the next page judges again.
 * <p>
 * <b>Platform incidents</b> are days on which one platform failure class
 * ({@code TRANSIENT}, {@code RATE_LIMITED}, {@code TIMEOUT}) hit at least
 * {@value HealthDefaults#INCIDENT_MIN_AGENTS} of the listed agents at once — an
 * agent counts as hit when it had at least
 * {@value HealthDefaults#INCIDENT_MIN_TURNS} turns that day, at least
 * {@value HealthDefaults#INCIDENT_MIN_FAILURES} failed attempts of the class,
 * and at least 5 % of its turns touched by the platform. Consecutive days of
 * the same class merge into one incident. Daily granularity, because that is
 * what the rollup keeps. Only the agents the caller may view are looked at, so
 * the count never reveals other agents.
 */
@ApplicationScoped
public class HealthPortfolioService {

    /** The key measures of a portfolio row. */
    static final List<String> KEY_MEASURES = List.of("agentFailureRate", "apdex", "costPerSession");

    /** An agent the caller may view. */
    public record AgentRef(String agentId, String agentName) {
    }

    /**
     * One agent judged over a window.
     *
     * @param measures
     *            every measure the status counts from (all sections but quality)
     * @param rows
     *            the agent's daily rows of the window and its baseline, in the
     *            origins its preset counts
     * @param traffic
     *            what {@code sort=traffic} orders by: the sessions, or the turns of
     *            the daily rows when sessions cannot be counted
     * @param complete
     *            whether every input could be read: the outcome counts (when the
     *            window has any) and the stored profiles. A read-only view shows an
     *            incomplete assessment as it is; whatever acts on it (the
     *            {@code HEALTH} alerts) skips it
     * @param outcomesPending
     *            whether outcomes are still being evaluated for the window (a
     *            backfill, or a feed more than about an hour behind): the status
     *            and the effectiveness measures are partial, the daily rows are not
     */
    public record Assessment(AgentRef agent, EffectiveHealthProfile profile, Verdict verdict, List<Measure> measures, List<Measure> keyMeasures,
            Long sessions, Double sessionsDelta, HealthHint hint, long traffic, List<HealthTurnAggregate> rows, boolean complete,
            boolean outcomesPending) {
    }

    /**
     * Rows of computed portfolios kept at once, over all of them: each holds one
     * row per agent of its set (up to {@link HealthAccess#MAX_AGENTS}), not the
     * agents' daily rows. Bounded by rows, not by portfolios, because the window is
     * the caller's choice: many windows over a large agent set must not add up to
     * many times its size. Ten full portfolios, or many more small ones.
     */
    static final long MAX_COMPUTED_ROWS = 10L * HealthAccess.MAX_AGENTS;

    private final HealthReportService reports;
    /**
     * The computed portfolio per agent set and window ({@link #computed}); built on
     * first use, {@code null} inside until then.
     */
    private volatile HealthQueryCache computedCache;

    @Inject
    public HealthPortfolioService(HealthReportService reports) {
        this.reports = reports;
    }

    private record Row(PortfolioItem item, Verdict verdict, long traffic) {
    }

    /**
     * Everything of a portfolio that does not depend on the request's sort, status
     * filter or page: one row per agent, and the platform incidents.
     *
     * @param complete
     *            whether every agent's assessment read all its inputs; an
     *            incomplete portfolio is not cached
     */
    private record Computed(List<Row> rows, List<PlatformIncident> incidents, boolean complete) {
    }

    /**
     * What a computed portfolio is keyed by: the viewable agents, the window, and
     * this node's profile generation
     * ({@link HealthReportService#profilesGeneration}), so a profile saved here is
     * judged by the next page at once.
     */
    private record ComputedKey(List<AgentRef> agents, Window window, long profilesGeneration) {
    }

    /**
     * Judges every agent over the window: status, reasons, measures — what the
     * portfolio lists and what the {@code HEALTH} alerts compare.
     */
    public Map<String, Assessment> assess(List<AgentRef> agents, Window window) {
        Window baseline = window.baseline();
        List<String> ids = agents.stream().map(AgentRef::agentId).toList();
        Map<String, List<HealthTurnAggregate>> rowsByAgent = HealthReportService
                .byAgent(ids.isEmpty() ? List.of() : reports.dailyRows(ids, baseline.from(), window.to()));
        Map<String, HealthPortfolioSessions> traffic = ids.isEmpty() ? Map.of() : reports.portfolioSessions(ids, window);
        Map<String, List<HealthOutcomeCount>> outcomesNow = ids.isEmpty() ? Map.of() : reports.outcomeCountsByAgent(ids, window);
        Map<String, List<HealthOutcomeCount>> outcomesBefore = ids.isEmpty() ? Map.of() : reports.outcomeCountsByAgent(ids, baseline);
        Map<String, EffectiveHealthProfile> profiles = reports.profiles(ids, rowsByAgent);
        boolean profilesRead = profiles != null;
        if (!profilesRead) {
            // Every agent under its preset (below); the assessment says it is incomplete.
            profiles = Map.of();
        }
        double nowExposure = reports.exposureDays(window);
        // While outcomes are still being evaluated (a backfill), session counts are
        // partial: their change is not presented as real.
        HealthHint pendingHint = reports.outcomesPendingHint(window);
        // A null count for a window the outcomes cover is a store that could not
        // answer.
        boolean outcomesRead = ids.isEmpty()
                || (outcomesNow != null || !reports.outcomesCountable(window)) && (outcomesBefore != null || !reports.outcomesCountable(baseline));
        boolean complete = profilesRead && outcomesRead;
        double beforeExposure = baseline.days();
        double minCoverage = reports.minOutcomeCoverage();

        Map<String, Assessment> out = new LinkedHashMap<>();
        for (AgentRef agent : agents) {
            List<HealthTurnAggregate> agentRows = rowsByAgent.getOrDefault(agent.agentId(), List.of());
            EffectiveHealthProfile profile = profiles.get(agent.agentId());
            if (profile == null) {
                profile = EffectiveHealthProfile.ofPreset(HealthReportService.preset(agentRows));
            }
            String preset = profile.preset();
            Set<String> origins = Set.copyOf(HealthPeriods.defaultOrigins(preset));
            boolean task = HealthDefaults.PRESET_TASK.equals(preset);
            HealthPortfolioSessions agentTraffic = traffic.getOrDefault(agent.agentId(), HealthPortfolioSessions.NONE);
            Long sessions = task ? agentTraffic.allNow() : agentTraffic.interactiveNow();
            Long sessionsBefore = task ? agentTraffic.allBefore() : agentTraffic.interactiveBefore();
            List<HealthTurnAggregate> selected = agentRows.stream().filter(r -> origins.contains(r.origin())).toList();
            List<HealthTurnAggregate> now = selected.stream().filter(r -> window.contains(r.day())).toList();
            List<HealthTurnAggregate> before = selected.stream().filter(r -> baseline.contains(r.day())).toList();
            OutcomeStats nowOutcomes = outcomes(outcomesNow, agent.agentId(), origins, minCoverage, pendingHint);
            OutcomeStats beforeOutcomes = outcomes(outcomesBefore, agent.agentId(), origins, minCoverage, null);
            // Sessions that cannot be counted are null usage, as in the report: cost per
            // session then says why it has no value, and cost itself still comes from
            // the daily rows.
            Totals nowTotals = Totals.of(now);
            PeriodData current = new PeriodData(nowTotals, sessions == null ? null : new HealthUsage(sessions, 0, 0, 0, 0), null, nowExposure,
                    nowOutcomes);
            PeriodData previous = new PeriodData(Totals.of(before), sessionsBefore == null ? null : new HealthUsage(sessionsBefore, 0, 0, 0, 0),
                    null, beforeExposure, beforeOutcomes);
            Map<String, Object> sections = HealthMeasures.sections(current, previous, true, profile);
            Verdict verdict = HealthStatusRules.evaluate(sections, profile, List.of());
            List<Measure> measures = HealthStatusRules.statusMeasures(sections);
            List<Measure> key = new ArrayList<>();
            for (String id : KEY_MEASURES) {
                measures.stream().filter(m -> id.equals(m.id())).findFirst().ifPresent(key::add);
            }
            // Relative to the baseline at the window's exposure (today is not over yet).
            Double delta = null;
            if (sessions != null && sessionsBefore != null && pendingHint == null) {
                double expected = sessionsBefore * (nowExposure / beforeExposure);
                delta = expected > 0 ? (sessions - expected) / expected : null;
            }
            HealthHint hint = sessions == null ? HealthMeasures.USAGE_UNAVAILABLE : pendingHint;
            long trafficKey = sessions != null ? sessions : nowTotals.turns();
            out.put(agent.agentId(), new Assessment(agent, profile, verdict, measures, key, sessions, delta, hint, trafficKey, selected, complete,
                    pendingHint != null));
        }
        return out;
    }

    /**
     * An agent's outcome counts in its preset's origins, or {@code null} when the
     * outcomes could not be counted at all.
     */
    private static OutcomeStats outcomes(Map<String, List<HealthOutcomeCount>> byAgent, String agentId, Set<String> origins, double minCoverage,
                                         HealthHint pending) {
        if (byAgent == null) {
            return null;
        }
        List<HealthOutcomeCount> counts = byAgent.getOrDefault(agentId, List.of()).stream().filter(c -> origins.contains(c.group())).toList();
        return OutcomeStats.of(counts, minCoverage).withPending(pending);
    }

    /**
     * One page of the portfolio. The agents are judged once per agent set and
     * window and kept for {@code eddi.health.cache-ttl} ({@link #computed}), so the
     * next page, another sort or another status filter of the same agents and
     * period orders the kept rows instead of judging every agent again.
     */
    public Portfolio portfolio(List<AgentRef> agents, Window window, String sort, List<String> statuses, int limit, int offset) {
        Computed computed = computed(agents, window);
        List<Row> listed = new ArrayList<>(computed.rows());
        List<PlatformIncident> incidents = computed.incidents();
        if (statuses != null && !statuses.isEmpty()) {
            listed.removeIf(r -> r.item().status() == null || !statuses.contains(r.item().status()));
        }
        listed.sort(comparator(sort));
        int from = Math.min(offset, listed.size());
        int to = Math.min(from + limit, listed.size());
        List<PortfolioItem> page = listed.subList(from, to).stream().map(Row::item).toList();
        String next = to < listed.size() ? String.valueOf(to) : null;
        return new Portfolio(page, incidents, next);
    }

    /**
     * The computed portfolio of the agent set over the window, cached per (agents,
     * window) — the agents with their names, in the order given, so two callers who
     * may view the same agents share one entry and a caller who may view other
     * agents never reads it. Single-flight: concurrent requests for the same key
     * wait for one computation. An incomplete result is handed to those requests
     * and not kept. Never cached for the {@code HEALTH} alerts, which call
     * {@link #assess} directly.
     */
    private Computed computed(List<AgentRef> agents, Window window) {
        HealthQueryCache cache = computedCache();
        return cache.get(new ComputedKey(List.copyOf(agents), window, reports.profilesGeneration()), () -> compute(agents, window),
                Computed::complete);
    }

    /** The weight of a kept portfolio: its rows. */
    static int weight(Object computed) {
        return computed instanceof Computed c ? c.rows().size() : 1;
    }

    private HealthQueryCache computedCache() {
        HealthQueryCache cache = computedCache;
        if (cache == null) {
            synchronized (this) {
                cache = computedCache;
                if (cache == null) {
                    cache = HealthQueryCache.weighed(reports.cacheTtl(), reports.clock(), MAX_COMPUTED_ROWS, HealthPortfolioService::weight);
                    computedCache = cache;
                }
            }
        }
        return cache;
    }

    private Computed compute(List<AgentRef> agents, Window window) {
        Map<String, Assessment> assessed = assess(agents, window);
        Map<LocalDate, Map<String, Set<String>>> hits = new TreeMap<>();
        for (Assessment a : assessed.values()) {
            collectHits(a.agent().agentId(), a.rows(), window, hits);
        }
        List<PlatformIncident> incidents = new ArrayList<>();
        Set<String> affected = incidents(hits, incidents);
        List<Row> listed = new ArrayList<>();
        for (Assessment a : assessed.values()) {
            Verdict v = a.verdict();
            Reason top = v.reasons().isEmpty() ? null : v.reasons().get(0);
            listed.add(new Row(new PortfolioItem(a.agent().agentId(), a.agent().agentName(), v.status(), a.profile().preset(), top, a.sessions(),
                    a.sessionsDelta(), a.keyMeasures(), affected.contains(a.agent().agentId()), HealthHint.textOf(a.hint()),
                    HealthHint.messagesOf(a.hint())), v, a.traffic()));
        }
        boolean complete = assessed.values().stream().allMatch(Assessment::complete);
        return new Computed(List.copyOf(listed), List.copyOf(incidents), complete);
    }

    private static Comparator<Row> comparator(String sort) {
        Comparator<Row> byName = Comparator.comparing(r -> r.item().agentName() == null ? "" : r.item().agentName().toLowerCase(Locale.ROOT));
        Comparator<Row> byTraffic = Comparator.comparingLong(Row::traffic).reversed();
        // The agent id breaks every remaining tie: two agents of one name and equal
        // numbers keep one order across pages, so the offset cursor neither repeats
        // nor skips one of them.
        Comparator<Row> byId = Comparator.comparing(r -> r.item().agentId());
        return switch (sort) {
            case "name" -> byName.thenComparing(byId);
            case "traffic" -> byTraffic.thenComparing(byName).thenComparing(byId);
            default -> Comparator.comparingInt((Row r) -> r.verdict().rank()).reversed()
                    .thenComparing(Comparator.comparingDouble((Row r) -> r.verdict().worsening()).reversed()).thenComparing(byTraffic)
                    .thenComparing(byName).thenComparing(byId);
        };
    }

    /** Notes, per day and platform class, whether the agent was hit. */
    static void collectHits(String agentId, List<HealthTurnAggregate> rows, Window window, Map<LocalDate, Map<String, Set<String>>> hits) {
        Map<LocalDate, List<HealthTurnAggregate>> byDay = new TreeMap<>();
        for (HealthTurnAggregate row : rows) {
            if (window.contains(row.day())) {
                byDay.computeIfAbsent(row.day(), k -> new ArrayList<>()).add(row);
            }
        }
        byDay.forEach((day, dayRows) -> {
            Totals t = Totals.of(dayRows);
            if (t.turns() < HealthDefaults.INCIDENT_MIN_TURNS || t.platformAffectedTurns() < HealthDefaults.INCIDENT_MIN_SHARE * t.turns()) {
                return;
            }
            t.failuresByClass().forEach((cls, count) -> {
                if (HealthAttribution.isPlatformClass(cls) && count >= HealthDefaults.INCIDENT_MIN_FAILURES) {
                    hits.computeIfAbsent(day, k -> new TreeMap<>()).computeIfAbsent(cls, k -> new HashSet<>()).add(agentId);
                }
            });
        });
    }

    /**
     * Turns the hits into incidents (consecutive days of one class merged) and
     * answers the agents hit on an incident day.
     */
    static Set<String> incidents(Map<LocalDate, Map<String, Set<String>>> hits, List<PlatformIncident> out) {
        Set<String> affected = new HashSet<>();
        Map<String, LocalDate[]> open = new HashMap<>();
        Map<String, Integer> openAgents = new HashMap<>();
        Map<LocalDate, Map<String, Set<String>>> sorted = new TreeMap<>(hits);
        LocalDate last = null;
        for (Map.Entry<LocalDate, Map<String, Set<String>>> day : sorted.entrySet()) {
            for (String cls : List.copyOf(open.keySet())) {
                LocalDate[] range = open.get(cls);
                Set<String> today = day.getValue().get(cls);
                boolean continues = range[1].plusDays(1).equals(day.getKey()) && today != null && today.size() >= HealthDefaults.INCIDENT_MIN_AGENTS;
                if (!continues) {
                    out.add(new PlatformIncident(range[0].toString(), range[1].toString(), cls, openAgents.get(cls)));
                    open.remove(cls);
                    openAgents.remove(cls);
                }
            }
            day.getValue().forEach((cls, agents) -> {
                if (agents.size() < HealthDefaults.INCIDENT_MIN_AGENTS) {
                    return;
                }
                affected.addAll(agents);
                LocalDate[] range = open.get(cls);
                if (range == null) {
                    open.put(cls, new LocalDate[]{day.getKey(), day.getKey()});
                    openAgents.put(cls, agents.size());
                } else {
                    range[1] = day.getKey();
                    openAgents.merge(cls, agents.size(), Math::max);
                }
            });
            last = day.getKey();
        }
        if (last != null) {
            open.forEach((cls, range) -> out.add(new PlatformIncident(range[0].toString(), range[1].toString(), cls, openAgents.get(cls))));
        }
        out.sort(Comparator.comparing(PlatformIncident::from).thenComparing(PlatformIncident::failureClass));
        return affected;
    }
}
