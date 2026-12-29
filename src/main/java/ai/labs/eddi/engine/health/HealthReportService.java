/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.engine.agenttests.IAgentTestRunStore;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import ai.labs.eddi.engine.health.HealthMeasures.OutcomeStats;
import ai.labs.eddi.engine.health.HealthMeasures.PeriodData;
import ai.labs.eddi.engine.health.HealthMeasures.RatingStats;
import ai.labs.eddi.engine.health.HealthMeasures.Totals;
import ai.labs.eddi.engine.health.HealthPeriods.Window;
import ai.labs.eddi.engine.health.model.HealthEventCount;
import ai.labs.eddi.engine.health.HealthStatusRules.Verdict;
import ai.labs.eddi.engine.health.model.HealthMarker;
import ai.labs.eddi.engine.health.model.HealthOutcomeCount;
import ai.labs.eddi.engine.health.model.HealthPortfolioSessions;
import ai.labs.eddi.engine.health.model.HealthProfile;
import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import ai.labs.eddi.engine.health.model.HealthUsage;
import ai.labs.eddi.engine.health.model.HealthUsagePoint;
import ai.labs.eddi.engine.health.model.HealthUsageQuery;
import ai.labs.eddi.engine.health.report.HealthMessageCode;
import ai.labs.eddi.engine.health.report.HealthReports.AgentHealth;
import ai.labs.eddi.engine.health.report.HealthReports.Check;
import ai.labs.eddi.engine.health.report.HealthReports.CompareSide;
import ai.labs.eddi.engine.health.report.HealthReports.DateRange;
import ai.labs.eddi.engine.health.report.HealthReports.EffectivenessSection;
import ai.labs.eddi.engine.health.report.HealthReports.HealthCompare;
import ai.labs.eddi.engine.health.report.HealthReports.HealthSeries;
import ai.labs.eddi.engine.health.report.HealthReports.Marker;
import ai.labs.eddi.engine.health.report.HealthReports.Measure;
import ai.labs.eddi.engine.health.report.HealthReports.Period;
import ai.labs.eddi.engine.health.report.HealthReports.Reason;
import ai.labs.eddi.engine.health.report.HealthReports.Section;
import ai.labs.eddi.engine.health.report.HealthReports.Series;
import ai.labs.eddi.engine.health.report.HealthReports.SeriesPoint;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import ai.labs.eddi.engine.ratings.model.RatingFilter;
import ai.labs.eddi.engine.ratings.model.RatingGroupBy;
import ai.labs.eddi.engine.ratings.model.RatingKind;
import ai.labs.eddi.engine.ratings.model.RatingSummary;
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
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Builds the Agent Health views of one agent — the report, the series and the
 * version compare — from the stores. Access is the caller's concern
 * ({@code RestAgentHealth} checks it); this service only reads.
 * <p>
 * Where each number comes from:
 * <ul>
 * <li>reliability, efficiency and guardrails — the daily rows
 * ({@code healthdaily}), so a period costs one indexed read of at most days ×
 * versions × origins rows, and the baseline reaches back past the turn-row
 * retention;</li>
 * <li>sessions, engagement, distinct and returning users — the turn rows,
 * counted in the database ({@link IHealthTurnStore#usage}): distinct counts do
 * not add up across days. A period (or baseline) older than the turn-row
 * retention has none;</li>
 * <li>ratings — the rating store's summary, only for callers who may read
 * ratings;</li>
 * <li>sessions, effectiveness and cost per resolved session — the session
 * outcome rows, counted in the database ({@link IHealthOutcomeStore#counts}) by
 * the day each session ended. Like the turn rows they are kept for the turn-row
 * retention.</li>
 * </ul>
 */
@ApplicationScoped
public class HealthReportService {

    private static final Logger LOGGER = Logger.getLogger(HealthReportService.class);

    /** Change markers returned with one series, at most. */
    static final int MAX_MARKERS = 200;
    /** Agent test runs read per page for the golden-suite check. */
    static final int TEST_RUNS_SCANNED = 50;
    /**
     * Agent test runs looked at for the golden-suite check, at most — runs are
     * pruned to {@code eddi.agent-tests.max-runs-per-agent} (50 by default), so
     * this bound is only reached when that setting is raised past it.
     */
    static final int TEST_RUNS_MAX = 1_000;
    /** The default window of the older version in a compare. */
    public static final int DEFAULT_COMPARE_DAYS = 14;

    private final IHealthTurnStore turnStore;
    private final IHealthDailyStore dailyStore;
    private final IHealthDirtyDayStore dirtyStore;
    private final IHealthMarkerStore markerStore;
    private final IConversationRatingStore ratingStore;
    private final IAgentTestRunStore testRunStore;
    private final IDeploymentStore deploymentStore;
    private final HealthSettings settings;
    private final Clock clock;
    private final HealthQueryCache cache;
    /** The session outcomes; {@code null} when built by hand without them. */
    private IHealthOutcomeStore outcomeStore;

    /**
     * The business events and the declared event types (H5). Field-injected and
     * null-checked: tests build this class by hand ({@link #withEvents}).
     */
    @Inject
    Instance<IHealthEventStore> eventStoreInstance;
    @Inject
    Instance<HealthConfigPolicy> configPolicyInstance;
    private IHealthEventStore eventStore;
    private HealthConfigPolicy configPolicy;

    /** With the business events — for tests. */
    HealthReportService withEvents(IHealthEventStore eventStore, HealthConfigPolicy configPolicy) {
        this.eventStore = eventStore;
        this.configPolicy = configPolicy;
        return this;
    }

    private IHealthEventStore events() {
        if (eventStore == null && eventStoreInstance != null && eventStoreInstance.isResolvable()) {
            eventStore = eventStoreInstance.get();
        }
        return eventStore;
    }

    private HealthConfigPolicy configs() {
        if (configPolicy == null && configPolicyInstance != null && configPolicyInstance.isResolvable()) {
            configPolicy = configPolicyInstance.get();
        }
        return configPolicy;
    }

    /** How far before a window the returning-user look-back reaches, at most. */
    static final int RETURNING_LOOKBACK_DAYS = 30;

    @Inject
    public HealthReportService(IHealthTurnStore turnStore, IHealthDailyStore dailyStore, IHealthDirtyDayStore dirtyStore,
            IHealthMarkerStore markerStore, IConversationRatingStore ratingStore, IAgentTestRunStore testRunStore,
            IDeploymentStore deploymentStore, HealthSettings settings, IHealthOutcomeStore outcomeStore) {
        this(turnStore, dailyStore, dirtyStore, markerStore, ratingStore, testRunStore, deploymentStore, settings, Clock.systemUTC());
        this.outcomeStore = outcomeStore;
    }

    /** With the session outcomes — for tests. */
    HealthReportService withOutcomes(IHealthOutcomeStore outcomeStore) {
        this.outcomeStore = outcomeStore;
        return this;
    }

    /** The health profiles (H4); {@code null} applies the presets' defaults. */
    private HealthProfiles profiles;

    @Inject
    void profiles(HealthProfiles profiles) {
        this.profiles = profiles;
    }

    /** With health profiles — for tests. */
    HealthReportService withProfiles(HealthProfiles profiles) {
        this.profiles = profiles;
        return this;
    }

    /**
     * The agent's effective health profile: its stored one over its preset, the
     * preset picked from the rows' traffic when the profile names none.
     */
    public EffectiveHealthProfile profile(String agentId, List<HealthTurnAggregate> rows) {
        String auto = preset(rows);
        return profiles == null ? EffectiveHealthProfile.ofPreset(auto) : profiles.effective(agentId, auto);
    }

    /**
     * The preset picked from the agent's traffic of the last 30 days — what a
     * profile without a preset uses.
     */
    public String autoPreset(String agentId) {
        return preset(daily(agentId, today().minusDays(29), today()));
    }

    /**
     * The effective profiles of many agents — for the portfolio; {@code null} when
     * the stored profiles cannot be read.
     */
    Map<String, EffectiveHealthProfile> profiles(List<String> agentIds, Map<String, List<HealthTurnAggregate>> rowsByAgent) {
        Map<String, EffectiveHealthProfile> out = new LinkedHashMap<>();
        Map<String, HealthProfile> stored = Map.of();
        if (profiles != null) {
            try {
                stored = profiles.storedAll(agentIds);
            } catch (RuntimeException e) {
                // The caller judges every agent under its preset then, and knows the
                // judgement is not the stored profile's (HEALTH alerts skip it).
                LOGGER.debugf("Could not read the health profiles of the portfolio; using presets: %s", e.getMessage());
                return null;
            }
        }
        for (String agentId : agentIds) {
            String auto = preset(rowsByAgent.getOrDefault(agentId, List.of()));
            out.put(agentId, EffectiveHealthProfile.of(stored.get(agentId), auto, today()));
        }
        return out;
    }

    HealthReportService(IHealthTurnStore turnStore, IHealthDailyStore dailyStore, IHealthDirtyDayStore dirtyStore, IHealthMarkerStore markerStore,
            IConversationRatingStore ratingStore, IAgentTestRunStore testRunStore, IDeploymentStore deploymentStore, HealthSettings settings,
            Clock clock) {
        this.turnStore = turnStore;
        this.dailyStore = dailyStore;
        this.dirtyStore = dirtyStore;
        this.markerStore = markerStore;
        this.ratingStore = ratingStore;
        this.testRunStore = testRunStore;
        this.deploymentStore = deploymentStore;
        this.settings = settings;
        this.clock = clock;
        this.cache = new HealthQueryCache(settings.cacheTtl(), clock);
    }

    /** {@code eddi.health.cache-ttl}, for the portfolio's own cache. */
    Duration cacheTtl() {
        return settings.cacheTtl();
    }

    /** The clock the views and their caches go by. */
    Clock clock() {
        return clock;
    }

    /**
     * {@link HealthProfiles#generation}, or 0 without profiles: what the portfolio
     * cache keys on, so a profile saved on this node is not judged by a stale
     * entry.
     */
    long profilesGeneration() {
        return profiles == null ? 0 : profiles.generation();
    }

    /** Today, UTC. */
    public LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    /** The first day whose turn rows are still kept. */
    LocalDate oldestTurnDay() {
        return today().minusDays(settings.factsRetentionDays());
    }

    /**
     * What a request asked for, resolved.
     *
     * @param origins
     *            the origins asked for, or {@code null} for the preset's default
     */
    public record Scope(String agentId, Window window, Integer version, List<String> origins, List<String> markerTenants) {

        /** With the default marker tenant only. */
        public Scope(String agentId, Window window, Integer version, List<String> origins) {
            this(agentId, window, version, origins, List.of(HealthMarker.DEFAULT_TENANT));
        }
    }

    /**
     * How many days of data a window holds: its days, less what of today has not
     * happened yet when it ends today. Count measures compare their baseline at
     * this exposure, so a window ending this morning is not "significantly" behind
     * a full previous period.
     */
    double exposureDays(Window window) {
        if (!window.to().equals(today())) {
            return window.days();
        }
        Instant now = clock.instant();
        double elapsed = Duration.between(today().atStartOfDay(ZoneOffset.UTC).toInstant(), now).toMillis() / 86_400_000.0;
        return window.days() - 1 + Math.max(1.0 / 24, Math.min(1.0, elapsed));
    }

    // ------------------------------------------------------------------ report

    /** {@code GET /agents/{agentId}/health}. */
    public AgentHealth report(Scope scope, String agentName, boolean qualityAllowed) {
        return report(scope, agentName, qualityAllowed, null);
    }

    /**
     * @param shown
     *            {@code null} for the full report; else the sections of an owner
     *            report link (see {@link #sharedReport})
     */
    private AgentHealth report(Scope scope, String agentName, boolean qualityAllowed, List<String> shown) {
        Window window = scope.window();
        Window baseline = window.baseline();
        List<HealthTurnAggregate> rows = daily(scope.agentId(), baseline.from(), window.to());
        EffectiveHealthProfile profile = profile(scope.agentId(), rows);
        String preset = profile.preset();
        List<String> origins = scope.origins() != null ? scope.origins() : HealthPeriods.defaultOrigins(preset);
        Predicate<HealthTurnAggregate> selected = selected(scope.version(), origins);

        PeriodData current = periodData(scope.agentId(), window, scope.version(), origins, rows, selected, qualityAllowed);
        PeriodData before = periodData(scope.agentId(), baseline, scope.version(), origins, rows, selected, qualityAllowed);
        Map<String, Object> sections = HealthMeasures.sections(current, before, !qualityAllowed, profile);
        sections.put(HealthDefaults.BUSINESS, new Section(false, business(scope.agentId(), window, scope.version(), origins)));
        if (shown != null) {
            sections = publicSections(sections, shown);
        }
        Verdict verdict = HealthStatusRules.evaluate(sections, profile,
                markers(scope.agentId(), window, scope.markerTenants(), firstTurnOrigins(scope.origins())));
        List<Reason> reasons = verdict.reasons();
        List<Check> checks = List.of(goldenSuite(scope.agentId()));
        if (shown != null) {
            reasons = reasons.stream().map(r -> new Reason(r.measureId(), r.severity(), r.text(), null, r.code(), r.params()))
                    .toList();
            checks = shown.contains(HealthDefaults.RELIABILITY) ? checks : List.of();
        }

        return new AgentHealth(scope.agentId(), agentName, period(window), new DateRange(baseline.from().toString(), baseline.to().toString()),
                scope.version(), origins, verdict.status(), reasons, preset, clock.instant().toString(), dataThrough(scope.agentId()).toString(),
                sections, checks);
    }

    /**
     * The report an owner report link shows (H4b): only the link's
     * {@code sections}, and a status and reasons judged over those sections alone -
     * a status over all of them would tell the owner about sections the link leaves
     * out. Free text is left out: no measure carries a hint (an override's reason
     * is an admin's note, not the owner's to read), no reason names a change
     * marker, and the golden-suite check shows only with reliability.
     */
    public AgentHealth sharedReport(Scope scope, String agentName, List<String> sections) {
        return report(scope, agentName, sections.contains(HealthDefaults.QUALITY), List.copyOf(sections));
    }

    /** The given sections only, in their order, without free-text hints. */
    static Map<String, Object> publicSections(Map<String, Object> all, List<String> shown) {
        Map<String, Object> out = new LinkedHashMap<>();
        all.forEach((section, content) -> {
            if (shown.contains(section)) {
                out.put(section, withoutHints(content));
            }
        });
        return out;
    }

    private static Object withoutHints(Object content) {
        if (content instanceof Section s) {
            return new Section(s.restricted(), withoutHintsOf(s.measures()));
        }
        if (content instanceof EffectivenessSection e) {
            return new EffectivenessSection(e.restricted(), e.coverage(), withoutHintsOf(e.measures()));
        }
        return content;
    }

    private static List<Measure> withoutHintsOf(List<Measure> measures) {
        if (measures == null) {
            return null;
        }
        return measures.stream().map(m -> new Measure(m.id(), m.label(), m.kind(), m.critical(), m.unit(), m.value(), m.n(), m.interval(),
                m.baseline(), m.delta(), m.significant(), m.tested(), m.band(), m.thresholds(), m.breakdown(), null, null)).toList();
    }

    /**
     * The business measures ({@link HealthBusinessMeasures}): one per event type
     * the agent's current version declares, empty when it declares none.
     */
    List<Measure> business(String agentId, Window window, Integer version, List<String> origins) {
        HealthConfigPolicy policy = configs();
        if (policy == null) {
            return List.of();
        }
        Map<String, String> declared = policy.current(agentId).outcomeEvents();
        if (declared.isEmpty()) {
            return List.of();
        }
        Window baseline = window.baseline();
        List<HealthEventCount> now = eventCounts(new HealthUsageQuery(agentId, window.from(), window.to(), version, origins), false);
        List<HealthEventCount> before = baseline.from().isBefore(oldestTurnDay())
                ? null
                : eventCounts(new HealthUsageQuery(agentId, baseline.from(), baseline.to(), version, origins), false);
        double ratio = exposureDays(baseline) > 0 ? exposureDays(window) / exposureDays(baseline) : 1.0;
        HealthHint hint = window.from().isBefore(oldestTurnDay()) ? HealthBusinessMeasures.RETENTION : null;
        return HealthBusinessMeasures.measures(declared, now, before, ratio, hint);
    }

    /** Matched business-event counts, cached; null when unavailable. */
    List<HealthEventCount> eventCounts(HealthUsageQuery query, boolean perDay) {
        IHealthEventStore store = events();
        if (store == null || query.from().isBefore(oldestTurnDay())) {
            return null;
        }
        try {
            return cache.get(List.of("events", query, perDay), () -> store.counts(query, perDay));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not count the business events of agent %s for Agent Health: %s", sanitize(query.agentId()),
                    sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * The origins a request counts: those asked for, else the default of the
     * agent's preset — for the session views. The preset is read from the same rows
     * as the report's and the series' (window and baseline), so a drill-down lists
     * the sessions the report counts.
     */
    public List<String> effectiveOrigins(String agentId, Window window, List<String> requested) {
        if (requested != null) {
            return requested;
        }
        return HealthPeriods.defaultOrigins(profile(agentId, daily(agentId, window.baseline().from(), window.to())).preset());
    }

    /**
     * {@code support} when the agent has interactive traffic in the rows — or no
     * traffic at all — else {@code task}: an agent driven only by schedules,
     * webhooks, A2A or groups (plan §4.6).
     */
    static String preset(List<HealthTurnAggregate> rows) {
        boolean any = false;
        for (HealthTurnAggregate row : rows) {
            if (HealthOrigins.AGENT_TEST.equals(row.origin()) || row.turns() == 0) {
                continue;
            }
            any = true;
            if (HealthOrigins.INTERACTIVE.contains(row.origin())) {
                return HealthDefaults.PRESET_SUPPORT;
            }
        }
        return any ? HealthDefaults.PRESET_TASK : HealthDefaults.PRESET_SUPPORT;
    }

    private static Predicate<HealthTurnAggregate> selected(Integer version, List<String> origins) {
        Set<String> wanted = Set.copyOf(origins);
        return row -> wanted.contains(row.origin()) && (version == null || version.equals(row.agentVersion()));
    }

    private PeriodData periodData(String agentId, Window window, Integer version, List<String> origins, List<HealthTurnAggregate> rows,
                                  Predicate<HealthTurnAggregate> selected, boolean qualityAllowed) {
        Totals totals = Totals.of(rows.stream().filter(selected).filter(r -> window.contains(r.day())).toList());
        HealthUsage usage = usage(agentId, window, version, origins);
        RatingStats ratings = qualityAllowed ? ratings(agentId, window, version, origins) : null;
        return new PeriodData(totals, usage, ratings, exposureDays(window), outcomes(agentId, window, version, origins));
    }

    /**
     * The sessions that ended in a window, or null when they cannot be counted —
     * the window reaches past the retention, the agent has no outcome store, or it
     * could not be read.
     */
    OutcomeStats outcomes(String agentId, Window window, Integer version, List<String> origins) {
        List<HealthOutcomeCount> counts = outcomeCounts(new HealthUsageQuery(agentId, window.from(), window.to(), version, origins), false, "none");
        return counts == null ? null : OutcomeStats.of(counts, settings.minOutcomeCoverage()).withPending(outcomesPendingHint(window));
    }

    static final String OUTCOMES_PROGRESS_UNREADABLE = "Outcome evaluation progress could not be read";

    /**
     * The hint the outcome-based measures carry while the outcome evaluation has
     * not reached the window's end — after an upgrade it backfills the turn-row
     * retention a batch per pass — or {@code null} when it has (within an hour and
     * two rollup intervals, which a held-back failure or a pass in progress can
     * take). When the watermark cannot be read, the hint says so rather than
     * reporting the evaluation as caught up.
     */
    HealthHint outcomesPendingHint(Window window) {
        if (outcomeStore == null) {
            return null;
        }
        Instant watermark;
        try {
            watermark = cache.get(List.of("outcomeWatermark"), () -> outcomeStore.watermark().orElse(Instant.EPOCH));
        } catch (RuntimeException e) {
            // An unreadable watermark is not "caught up": the outcome measures say so.
            return HealthHint.of(HealthMessageCode.OUTCOMES_PROGRESS_UNREADABLE, OUTCOMES_PROGRESS_UNREADABLE);
        }
        Instant now = clock.instant();
        Instant end = window.to().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant needed = (end.isBefore(now) ? end : now).minus(Duration.ofHours(1)).minus(settings.rollupInterval().multipliedBy(2));
        if (!watermark.isBefore(needed)) {
            return null;
        }
        if (Instant.EPOCH.equals(watermark)) {
            return HealthHint.of(HealthMessageCode.OUTCOMES_PENDING, "Outcomes are still being evaluated");
        }
        String through = LocalDate.ofInstant(watermark, ZoneOffset.UTC).toString();
        return HealthHint.of(HealthMessageCode.OUTCOMES_PENDING_THROUGH, Map.of("through", through),
                "Outcomes are still being evaluated (through " + through + ")");
    }

    /** Outcome counts, cached; null when unavailable. */
    private List<HealthOutcomeCount> outcomeCounts(HealthUsageQuery query, boolean perDay, String groupBy) {
        if (outcomeStore == null || query.from().isBefore(oldestTurnDay())) {
            return null;
        }
        try {
            return cache.get(List.of("outcomes", query, perDay, groupBy == null ? "none" : groupBy),
                    () -> outcomeStore.counts(query, perDay, groupBy));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not count the session outcomes of agent %s for Agent Health: %s", sanitize(query.agentId()),
                    sanitize(e.getMessage()));
            return null;
        }
    }

    /** An agent's daily rows, cached for {@code eddi.health.cache-ttl}. */
    private List<HealthTurnAggregate> daily(String agentId, LocalDate from, LocalDate to) {
        return cache.get(List.of("daily", agentId, from, to), () -> dailyStore.find(agentId, from, to));
    }

    /**
     * People and sessions of a window, or null when it reaches past the turn
     * retention.
     */
    HealthUsage usage(String agentId, Window window, Integer version, List<String> origins) {
        LocalDate oldest = oldestTurnDay();
        if (window.from().isBefore(oldest)) {
            return null;
        }
        // The same length of look-back for every window (clipped to the retention),
        // so a current period is not judged "more returning" than its baseline just
        // because it had more history behind it.
        LocalDate lookback = window.from().minusDays(RETURNING_LOOKBACK_DAYS);
        LocalDate from = lookback.isBefore(oldest) ? oldest : lookback;
        HealthUsageQuery query = new HealthUsageQuery(agentId, window.from(), window.to(), version, origins);
        return cache.get(List.of("usage", query, from), () -> turnStore.usage(query, from));
    }

    /**
     * Ratings of a window: conversation ratings (score) and reply ratings (thumbs).
     * Agent-test conversations rate on the {@code test} environment, so unless the
     * caller asked for {@code agent-test} only production ratings count. Ratings
     * have no origin; the origin filter does not narrow them further.
     */
    RatingStats ratings(String agentId, Window window, Integer version, List<String> origins) {
        return cache.get(List.of("ratings", agentId, window, version == null ? "" : version, origins.contains(HealthOrigins.AGENT_TEST)),
                () -> readRatings(agentId, window, version, origins));
    }

    private RatingStats readRatings(String agentId, Window window, Integer version, List<String> origins) {
        try {
            Instant from = window.from().atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant to = window.to().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            String environment = origins.contains(HealthOrigins.AGENT_TEST) ? null : Deployment.Environment.production.name();
            RatingSummary conversations = first(ratingStore.summarize(
                    new RatingFilter(agentId, version, environment, from, to, null, null, RatingKind.CONVERSATION, null, null), RatingGroupBy.NONE));
            RatingSummary replies = first(ratingStore.summarize(
                    new RatingFilter(agentId, version, environment, from, to, null, null, RatingKind.MESSAGE, null, null), RatingGroupBy.NONE));
            long up = replies == null || replies.distribution() == null ? 0 : replies.distribution().thumbsUp();
            long down = replies == null || replies.distribution() == null ? 0 : replies.distribution().thumbsDown();
            return new RatingStats(conversations == null ? 0 : conversations.count(), conversations == null ? null : conversations.avgNormalized(),
                    up, down);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the ratings of agent %s for Agent Health: %s", sanitize(agentId), sanitize(e.getMessage()));
            return null;
        }
    }

    private static RatingSummary first(List<RatingSummary> summaries) {
        return summaries == null || summaries.isEmpty() ? null : summaries.get(0);
    }

    /**
     * The last day the rollup has fully processed for the agent: the day before the
     * earliest day that has waited longer than one rollup interval, else today. A
     * day marked a moment ago (any active agent's today) is merely waiting for the
     * next pass, not behind.
     */
    LocalDate dataThrough(String agentId) {
        try {
            Instant overdue = clock.instant().minus(settings.rollupInterval());
            return dirtyStore.earliestPending(agentId, overdue).map(d -> d.minusDays(1)).filter(d -> d.isBefore(today())).orElse(today());
        } catch (RuntimeException e) {
            return today().minusDays(1);
        }
    }

    /**
     * The golden-suite check: the newest finished agent-test run of the version
     * deployed to production (else of any version, when none is deployed).
     * {@code PASS} / {@code FAIL}; {@code UNKNOWN} when no run finished — an
     * {@code ERROR}, {@code ABORTED} or {@code CANCELLED} run says nothing about
     * the agent. {@code stale} after {@link HealthDefaults#GOLDEN_STALE_AFTER}.
     */
    Check goldenSuite(String agentId) {
        Integer deployed;
        try {
            deployed = deployedVersion(agentId);
        } catch (Exception e) {
            // Not "nothing deployed": a run of another version must not stand in for the
            // deployed one's.
            LOGGER.debugf("Could not read the deployments of %s: %s", sanitize(agentId), e.getMessage());
            return new Check("goldenSuite", "Golden conversations", "UNKNOWN", null, false, null);
        }
        try {
            // Paged until an eligible run: the newest runs may all belong to another
            // version, or have errored, so filtering one page would miss an older match.
            // index is a page number: the store multiplies it by the page size
            for (int index = 0; (long) index * TEST_RUNS_SCANNED < TEST_RUNS_MAX; index++) {
                List<AgentTestRun> page = testRunStore.listByAgent(agentId, index, TEST_RUNS_SCANNED);
                for (AgentTestRun run : page) {
                    if (deployed != null && !deployed.equals(run.agentVersion())) {
                        continue;
                    }
                    if (run.status() != AgentTestRun.Status.PASSED && run.status() != AgentTestRun.Status.FAILED) {
                        continue;
                    }
                    Long finished = run.finishedAt() != null ? run.finishedAt() : run.startedAt();
                    Instant at = finished == null ? null : Instant.ofEpochMilli(finished);
                    boolean stale = at == null || at.isBefore(clock.instant().minus(HealthDefaults.GOLDEN_STALE_AFTER));
                    return new Check("goldenSuite", "Golden conversations", run.status() == AgentTestRun.Status.PASSED ? "PASS" : "FAIL",
                            at == null ? null : at.toString(), stale, run.agentVersion());
                }
                // Empty, not short: the store omits runs it cannot read, so a short page
                // is not the last one.
                if (page.isEmpty()) {
                    break;
                }
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not read the agent test runs of %s: %s", sanitize(agentId), e.getMessage());
        }
        return new Check("goldenSuite", "Golden conversations", "UNKNOWN", null, false, deployed);
    }

    /**
     * The highest version deployed to production, or null when none is.
     *
     * @throws Exception
     *             when the deployments cannot be read — which is not "none
     *             deployed"
     */
    Integer deployedVersion(String agentId) throws Exception {
        Integer best = null;
        for (DeploymentInfo info : deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)) {
            if (agentId.equals(info.getAgentId()) && info.getEnvironment() == Deployment.Environment.production && info.getAgentVersion() != null
                    && (best == null || info.getAgentVersion() > best)) {
                best = info.getAgentVersion();
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ series

    /** The measure ids a series accepts: every known one. */
    public static boolean knownMeasure(String id) {
        return HealthDefaults.of(id) != null;
    }

    /**
     * {@code GET /agents/{agentId}/health/series}: one point per day for each
     * measure (and group). A day without data is a point with {@code value: null}
     * and {@code n: 0}. Rating measures exist per day only ungrouped; outcome
     * measures count the sessions that ended on the day; returning users have no
     * daily points.
     */
    public HealthSeries series(Scope scope, List<String> measures, String groupBy, boolean qualityAllowed) {
        Window window = scope.window();
        // The preset from the same rows as the report's (window and baseline), so one
        // window gets one default origin set whichever endpoint is asked; the points
        // come from the window's rows only.
        List<HealthTurnAggregate> observed = daily(scope.agentId(), window.baseline().from(), window.to());
        String preset = profile(scope.agentId(), observed).preset();
        List<String> origins = scope.origins() != null ? scope.origins() : HealthPeriods.defaultOrigins(preset);
        List<HealthTurnAggregate> chosen = observed.stream().filter(r -> window.contains(r.day())).filter(selected(scope.version(), origins))
                .toList();

        Map<String, Map<LocalDate, List<HealthTurnAggregate>>> rowsByGroup = new TreeMap<>(Comparator.nullsFirst(Comparator.naturalOrder()));
        Map<String, Map<LocalDate, HealthUsagePoint>> usageByGroup = new HashMap<>();
        for (HealthTurnAggregate row : chosen) {
            rowsByGroup.computeIfAbsent(groupOf(row, groupBy), k -> new TreeMap<>()).computeIfAbsent(row.day(), k -> new ArrayList<>()).add(row);
        }
        boolean needsUsage = measures.stream().anyMatch(HealthReportService::usesUsage);
        if (needsUsage && !window.from().isBefore(oldestTurnDay())) {
            HealthUsageQuery usageQuery = new HealthUsageQuery(scope.agentId(), window.from(), window.to(), scope.version(), origins);
            for (HealthUsagePoint point : cache.get(List.of("dailyUsage", usageQuery, groupBy == null ? "none" : groupBy),
                    () -> turnStore.dailyUsage(usageQuery, groupBy))) {
                usageByGroup.computeIfAbsent(point.group(), k -> new HashMap<>()).put(point.day(), point);
                rowsByGroup.computeIfAbsent(point.group(), k -> new TreeMap<>());
            }
        }
        if (rowsByGroup.isEmpty()) {
            rowsByGroup.put(null, new TreeMap<>());
        }
        Map<String, Map<LocalDate, List<HealthOutcomeCount>>> outcomesByGroup = new HashMap<>();
        boolean outcomesAvailable = false;
        if (measures.stream().anyMatch(HealthReportService::usesOutcomes)) {
            List<HealthOutcomeCount> counts = outcomeCounts(
                    new HealthUsageQuery(scope.agentId(), window.from(), window.to(), scope.version(), origins), true, groupBy);
            if (counts != null) {
                outcomesAvailable = true;
                for (HealthOutcomeCount c : counts) {
                    outcomesByGroup.computeIfAbsent(c.group(), k -> new HashMap<>()).computeIfAbsent(c.day(), k -> new ArrayList<>()).add(c);
                    rowsByGroup.computeIfAbsent(c.group(), k -> new TreeMap<>());
                }
            }
        }
        HealthHint pendingHint = outcomesAvailable ? outcomesPendingHint(window) : null;
        boolean grouped = groupBy != null && !"none".equals(groupBy);
        Map<LocalDate, RatingStats> ratingsByDay = !grouped && qualityAllowed && measures.stream().anyMatch(HealthReportService::usesRatings)
                ? dailyRatings(scope.agentId(), window, scope.version(), origins)
                : Map.of();
        boolean usageAvailable = !window.from().isBefore(oldestTurnDay());

        List<Series> series = new ArrayList<>();
        for (String measure : measures) {
            String unit = HealthDefaults.of(measure).unit();
            boolean restricted = HealthDefaults.QUALITY.equals(HealthDefaults.of(measure).section()) && !qualityAllowed;
            for (Map.Entry<String, Map<LocalDate, List<HealthTurnAggregate>>> group : rowsByGroup.entrySet()) {
                Map<LocalDate, HealthUsagePoint> usage = usageByGroup.getOrDefault(group.getKey(), Map.of());
                Map<LocalDate, List<HealthOutcomeCount>> outcomeDays = outcomesByGroup.getOrDefault(group.getKey(), Map.of());
                List<SeriesPoint> points = new ArrayList<>(window.days());
                for (LocalDate day = window.from(); !day.isAfter(window.to()); day = day.plusDays(1)) {
                    if (restricted) {
                        points.add(new SeriesPoint(day.toString(), null, 0));
                        continue;
                    }
                    List<HealthTurnAggregate> dayRows = group.getValue().getOrDefault(day, List.of());
                    HealthUsagePoint u = usage.get(day);
                    HealthUsage dayUsage = !usageAvailable
                            ? null
                            : u == null ? HealthUsage.EMPTY : new HealthUsage(u.sessions(), u.engagedSessions(), u.turns(), u.distinctUsers(), 0);
                    // A failed rating read (null) is unavailable, never a measured zero.
                    RatingStats ratings = grouped || ratingsByDay == null
                            ? null
                            : ratingsByDay.getOrDefault(day, qualityAllowed ? RatingStats.EMPTY : null);
                    List<HealthOutcomeCount> dayOutcomes = outcomeDays.getOrDefault(day, List.of());
                    OutcomeStats outcomes = outcomesAvailable
                            ? OutcomeStats.of(dayOutcomes, settings.minOutcomeCoverage()).withPending(pendingHint)
                            : null;
                    Measure m = HealthMeasures.pointOf(measure, new PeriodData(Totals.of(dayRows), dayUsage, ratings, 1.0, outcomes));
                    points.add(point(measure, day, m, dayRows, u, dayOutcomes));
                }
                series.add(new Series(measure, grouped ? group.getKey() : null, unit, points));
            }
        }
        return new HealthSeries(scope.agentId(), period(window), series,
                markers(scope.agentId(), window, scope.markerTenants(), firstTurnOrigins(scope.origins())));
    }

    /**
     * One series point. A day with no turn rows and no sessions is {@code value:
     * null, n: 0} — counts included, so "no traffic" never reads as a measured 0 —
     * and returning users have no daily value.
     */
    private static SeriesPoint point(String measure, LocalDate day, Measure m, List<HealthTurnAggregate> rows, HealthUsagePoint usage,
                                     List<HealthOutcomeCount> outcomes) {
        boolean empty = rows.isEmpty() && (usage == null || usage.sessions() == 0) && (outcomes == null || outcomes.isEmpty());
        if (m == null || "returningUserShare".equals(measure) || empty && !usesRatings(measure)) {
            return new SeriesPoint(day.toString(), null, 0);
        }
        return new SeriesPoint(day.toString(), m.value(), m.value() == null ? 0 : m.n());
    }

    private static String groupOf(HealthTurnAggregate row, String groupBy) {
        if ("version".equals(groupBy)) {
            return row.agentVersion() == null ? null : String.valueOf(row.agentVersion());
        }
        if ("origin".equals(groupBy)) {
            return row.origin();
        }
        return null;
    }

    private static boolean usesUsage(String measure) {
        return Set.of("sessions", "engagedSessions", "distinctUsers", "turnsPerSession", "costPerSession", "ratingResponseRate").contains(measure);
    }

    /** Measures read (in part) from the session outcome rows. */
    static boolean usesOutcomes(String measure) {
        return Set.of("resolutionRate", "escalationRate", "abandonmentRate", "deflectionRate", "outcomeCoverage", "costPerResolvedSession",
                "sessions", "engagedSessions", "turnsPerSession", "costPerSession", "ratingResponseRate").contains(measure);
    }

    private static boolean usesRatings(String measure) {
        return Set.of("ratingScore", "ratingResponseRate", "replyThumbsUp").contains(measure);
    }

    private Map<LocalDate, RatingStats> dailyRatings(String agentId, Window window, Integer version, List<String> origins) {
        try {
            Instant from = window.from().atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant to = window.to().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            String environment = origins.contains(HealthOrigins.AGENT_TEST) ? null : Deployment.Environment.production.name();
            Map<LocalDate, RatingStats> byDay = new HashMap<>();
            for (RatingSummary s : ratingStore.summarize(
                    new RatingFilter(agentId, version, environment, from, to, null, null, RatingKind.CONVERSATION, null, null), RatingGroupBy.DAY)) {
                byDay.put(LocalDate.parse(s.bucket()), new RatingStats(s.count(), s.avgNormalized(), 0, 0));
            }
            for (RatingSummary s : ratingStore.summarize(
                    new RatingFilter(agentId, version, environment, from, to, null, null, RatingKind.MESSAGE, null, null), RatingGroupBy.DAY)) {
                LocalDate day = LocalDate.parse(s.bucket());
                RatingStats c = byDay.getOrDefault(day, RatingStats.EMPTY);
                long up = s.distribution() == null ? 0 : s.distribution().thumbsUp();
                long down = s.distribution() == null ? 0 : s.distribution().thumbsDown();
                byDay.put(day, new RatingStats(c.conversationRatings(), c.conversationAverage(), up, down));
            }
            return byDay;
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the daily ratings of agent %s for Agent Health: %s", sanitize(agentId), sanitize(e.getMessage()));
            // Unavailable, as on the report path: an empty map would read as zero ratings.
            return null;
        }
    }

    /** The agent's own markers read per series, at most. */
    static final int MAX_AGENT_MARKERS = 150;
    /**
     * Deployment-wide markers read per series, at most (they are coalesced per
     * hour).
     */
    static final int MAX_GLOBAL_MARKERS = 50;

    /**
     * The change markers of a window: the agent's own, the deployment-wide ones of
     * the agent's tenants, and the derived first turn of each version. Read
     * separately and newest first, so a flood of one kind cannot crowd out the
     * agent's deployments; returned oldest first, at most {@link #MAX_MARKERS} (the
     * newest).
     */
    List<Marker> markers(String agentId, Window window, List<String> tenants, List<String> firstTurnOrigins) {
        List<HealthMarker> found = new ArrayList<>();
        Instant from = window.from().atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant to = window.to().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        // Each read on its own: one failing must not drop the other's markers.
        try {
            found.addAll(markerStore.findForAgent(agentId, from, to, MAX_AGENT_MARKERS));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not read the agent's Agent Health markers: %s", e.getMessage());
        }
        try {
            found.addAll(markerStore.findGlobal(tenants == null ? List.of(HealthMarker.DEFAULT_TENANT) : tenants, from, to, MAX_GLOBAL_MARKERS));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not read the deployment-wide Agent Health markers: %s", e.getMessage());
        }
        try {
            firstDays(agentId, firstTurnOrigins).forEach((version, day) -> {
                if (window.contains(day)) {
                    found.add(new HealthMarker("vft-" + version, agentId, day.atStartOfDay(ZoneOffset.UTC).toInstant(),
                            HealthMarker.KIND_VERSION_FIRST_TURN, "First turn on v" + version, version));
                }
            });
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not derive version markers: %s", e.getMessage());
        }
        found.sort(Comparator.comparing(HealthMarker::at).thenComparing(HealthMarker::id).reversed());
        List<HealthMarker> newest = new ArrayList<>(found.subList(0, Math.min(found.size(), MAX_MARKERS)));
        Collections.reverse(newest);
        List<Marker> markers = new ArrayList<>();
        for (HealthMarker m : newest) {
            markers.add(new Marker(m.id(), m.at().toString(), m.kind(), m.label(), m.version()));
        }
        return markers;
    }

    private Map<Integer, LocalDate> firstDays(String agentId, List<String> origins) {
        return cache.get(List.of("firstDays", agentId, origins), () -> dailyStore.firstDayByVersion(agentId, origins));
    }

    /**
     * The origins a version's first turn is looked for in: the ones asked for, else
     * every origin but {@code agent-test} — a golden-suite run before a version
     * went live is not its first turn.
     */
    static List<String> firstTurnOrigins(List<String> requested) {
        return requested != null ? requested : HealthPeriods.defaultOrigins(HealthDefaults.PRESET_TASK);
    }

    // ------------------------------------------------------------------ compare

    /**
     * {@code GET /agents/{agentId}/health/compare}: the newer of the two versions
     * since its first turn (at most {@value HealthPeriods#MAX_DAYS} days), the
     * older one over its last {@code days} days before the newer took over. A
     * version without turns in its window — neither rolled up nor counted — gets
     * all-null sections and no deltas, never zeros or an error. Each side is
     * computed on its own (no baseline); {@code deltas} lists every measure with a
     * value on both sides, counts compared at equal exposure.
     */
    public HealthCompare compare(String agentId, int fromVersion, int toVersion, int days, List<String> requestedOrigins,
                                 boolean qualityAllowed) {
        int newer = Math.max(fromVersion, toVersion);
        LocalDate today = today();
        Map<Integer, LocalDate> firstDays = firstDays(agentId, firstTurnOrigins(requestedOrigins));
        LocalDate newerStart = firstDays.get(newer);
        Window newerWindow;
        Window olderWindow;
        if (newerStart == null) {
            newerWindow = new Window(today, today);
            olderWindow = new Window(today.minusDays(days - 1L), today);
        } else {
            LocalDate start = newerStart.isBefore(today.minusDays(HealthPeriods.MAX_DAYS - 1L))
                    ? today.minusDays(HealthPeriods.MAX_DAYS - 1L)
                    : newerStart;
            newerWindow = new Window(start, today);
            LocalDate olderEnd = newerStart.minusDays(1);
            olderWindow = new Window(olderEnd.minusDays(days - 1L), olderEnd);
        }
        LocalDate earliest = olderWindow.from().isBefore(newerWindow.from()) ? olderWindow.from() : newerWindow.from();
        List<HealthTurnAggregate> rows = daily(agentId, earliest, today);
        EffectiveHealthProfile profile = profile(agentId, rows);
        List<String> origins = requestedOrigins != null ? requestedOrigins : HealthPeriods.defaultOrigins(profile.preset());

        Window fromWindow = fromVersion == newer ? newerWindow : olderWindow;
        Window toWindow = toVersion == newer ? newerWindow : olderWindow;
        PeriodData fromData = withoutTurnsIfEmpty(
                periodData(agentId, fromWindow, fromVersion, origins, rows, selected(fromVersion, origins), qualityAllowed));
        PeriodData toData = withoutTurnsIfEmpty(
                periodData(agentId, toWindow, toVersion, origins, rows, selected(toVersion, origins), qualityAllowed));
        return new HealthCompare(agentId,
                new CompareSide(fromVersion, range(fromWindow), HealthMeasures.sections(fromData, null, !qualityAllowed, profile)),
                new CompareSide(toVersion, range(toWindow), HealthMeasures.sections(toData, null, !qualityAllowed, profile)),
                HealthMeasures.deltas(fromData, toData, !qualityAllowed));
    }

    /**
     * A compare side without a turn — no rolled-up turn and no counted one — as
     * such: its measures are null, not zeros a delta would be taken against. A side
     * whose turns are counted but not rolled up yet keeps them.
     */
    private static PeriodData withoutTurnsIfEmpty(PeriodData data) {
        boolean noRolledTurns = data.totals().turns() == 0;
        boolean noCountedTurns = data.usage() == null || data.usage().turns() == 0 && data.usage().sessions() == 0;
        return noRolledTurns && noCountedTurns ? PeriodData.withoutTurns(data.exposureDays()) : data;
    }

    // ------------------------------------------------------------------ helpers

    static Period period(Window window) {
        return new Period(window.from().toString(), window.to().toString(), window.days());
    }

    static DateRange range(Window window) {
        return new DateRange(window.from().toString(), window.to().toString());
    }

    /**
     * For the portfolio: the daily rows of many agents. Cached per agent and range,
     * so a page of the portfolio and the next one read the database once; the
     * caller's VIEW filtering happens before (on the agent list), never inside the
     * cache.
     */
    List<HealthTurnAggregate> dailyRows(List<String> agentIds, LocalDate from, LocalDate to) {
        List<HealthTurnAggregate> rows = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        Map<String, List<HealthTurnAggregate>> cached = new LinkedHashMap<>();
        for (String agentId : agentIds) {
            List<HealthTurnAggregate> hit = cache.peek(List.of("daily", agentId, from, to));
            if (hit == null) {
                missing.add(agentId);
            } else {
                cached.put(agentId, hit);
            }
        }
        if (!missing.isEmpty()) {
            // Identical portfolio requests arriving together share this one read. Each
            // agent's entry is published inside the shared read, before it is released:
            // a request arriving after the release finds the entries instead of reading
            // again, and a waiter never re-publishes an answer older than an entry a later
            // read already put. A failed read publishes nothing.
            Map<String, List<HealthTurnAggregate>> read = cache.shared(List.of("dailyBatch", List.copyOf(missing), from, to), () -> {
                Map<String, List<HealthTurnAggregate>> byAgent = byAgent(dailyStore.findForAgents(missing, from, to));
                Map<String, List<HealthTurnAggregate>> published = new LinkedHashMap<>();
                for (String agentId : missing) {
                    List<HealthTurnAggregate> agentRows = byAgent.getOrDefault(agentId, List.of());
                    cache.put(List.of("daily", agentId, from, to), agentRows);
                    published.put(agentId, agentRows);
                }
                return published;
            });
            cached.putAll(read);
        }
        cached.values().forEach(rows::addAll);
        return rows;
    }

    /**
     * For the portfolio: every agent's traffic of the window and its baseline in
     * one pass over the turn rows, cached per agent the same way. A window that
     * reaches past the turn-row retention cannot be counted: the window's counts
     * are then {@link HealthPortfolioSessions#UNCOUNTED}, and a baseline that does
     * (the 90-day portfolio's) leaves only the baseline's counts {@code null}.
     */
    Map<String, HealthPortfolioSessions> portfolioSessions(List<String> agentIds, Window window) {
        Window baseline = window.baseline();
        LocalDate oldest = oldestTurnDay();
        if (window.from().isBefore(oldest)) {
            Map<String, HealthPortfolioSessions> none = new LinkedHashMap<>();
            agentIds.forEach(id -> none.put(id, HealthPortfolioSessions.UNCOUNTED));
            return none;
        }
        boolean baselineCountable = !baseline.from().isBefore(oldest);
        // Without a countable baseline, read the window alone (no baseline days).
        LocalDate readFrom = baselineCountable ? baseline.from() : window.from();
        List<String> all = HealthPeriods.defaultOrigins(HealthDefaults.PRESET_TASK);
        Map<String, HealthPortfolioSessions> sessions = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String agentId : agentIds) {
            HealthPortfolioSessions hit = cache.peek(List.of("portfolioSessions", agentId, window, readFrom));
            if (hit == null) {
                missing.add(agentId);
            } else {
                sessions.put(agentId, hit);
            }
        }
        if (!missing.isEmpty()) {
            // Real sessions once outcomes exist; the turn rows' conversations without them.
            // Either way only the countable days are read (readFrom). Published inside the
            // shared read, as in dailyRows.
            Map<String, HealthPortfolioSessions> read = cache.shared(List.of("portfolioSessionsBatch", List.copyOf(missing), window, readFrom),
                    () -> {
                        Map<String, HealthPortfolioSessions> counted = outcomeStore != null
                                ? outcomeStore.portfolioSessions(missing, readFrom, window.from(), window.to(), HealthOrigins.INTERACTIVE, all)
                                : turnStore.portfolioSessions(missing, readFrom, window.from(), window.to(), HealthOrigins.INTERACTIVE, all);
                        Map<String, HealthPortfolioSessions> published = new LinkedHashMap<>();
                        for (String agentId : missing) {
                            HealthPortfolioSessions agentCounted = counted.getOrDefault(agentId, HealthPortfolioSessions.NONE);
                            HealthPortfolioSessions agentSessions = baselineCountable ? agentCounted : agentCounted.withoutBaseline();
                            cache.put(List.of("portfolioSessions", agentId, window, readFrom), agentSessions);
                            published.put(agentId, agentSessions);
                        }
                        return published;
                    });
            sessions.putAll(read);
        }
        return sessions;
    }

    /**
     * For the portfolio and the {@code HEALTH} alerts: per agent, the sessions that
     * ended in the window counted per origin (each count's {@code group}), in one
     * query for the agents not cached yet. {@code null} when they cannot be counted
     * — the window reaches past the retention, there is no outcome store, or it
     * could not be read; then the effectiveness measures say so.
     */
    Map<String, List<HealthOutcomeCount>> outcomeCountsByAgent(List<String> agentIds, Window window) {
        if (!outcomesCountable(window)) {
            return null;
        }
        Map<String, List<HealthOutcomeCount>> counts = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String agentId : agentIds) {
            List<HealthOutcomeCount> hit = cache.peek(List.of("agentOutcomes", agentId, window));
            if (hit == null) {
                missing.add(agentId);
            } else {
                counts.put(agentId, hit);
            }
        }
        if (!missing.isEmpty()) {
            try {
                Map<String, List<HealthOutcomeCount>> read = outcomeStore.countsForAgents(missing, window.from(), window.to(),
                        HealthPeriods.defaultOrigins(HealthDefaults.PRESET_TASK));
                for (String agentId : missing) {
                    List<HealthOutcomeCount> agentCounts = List.copyOf(read.getOrDefault(agentId, List.of()));
                    cache.put(List.of("agentOutcomes", agentId, window), agentCounts);
                    counts.put(agentId, agentCounts);
                }
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not count the session outcomes of the portfolio for Agent Health: %s", sanitize(e.getMessage()));
                return null;
            }
        }
        return counts;
    }

    /**
     * Whether {@link #outcomeCountsByAgent} counts the window at all: there is an
     * outcome store and the window lies inside the turn-row retention. A
     * {@code null} from it for such a window is a store that could not answer.
     */
    boolean outcomesCountable(Window window) {
        return outcomeStore != null && !window.from().isBefore(oldestTurnDay());
    }

    /** {@code eddi.health.min-outcome-coverage}. */
    double minOutcomeCoverage() {
        return settings.minOutcomeCoverage();
    }

    /** The daily rows grouped by agent, for the portfolio. */
    static Map<String, List<HealthTurnAggregate>> byAgent(List<HealthTurnAggregate> rows) {
        Map<String, List<HealthTurnAggregate>> out = new LinkedHashMap<>();
        rows.forEach(r -> out.computeIfAbsent(r.agentId(), k -> new ArrayList<>()).add(r));
        return out;
    }
}
