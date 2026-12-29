/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.model.HealthPortfolioSessions;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.engine.agenttests.IAgentTestRunStore;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import ai.labs.eddi.engine.health.HealthPeriods.Window;
import ai.labs.eddi.engine.health.HealthReportService.Scope;
import ai.labs.eddi.engine.health.model.HealthMarker;
import ai.labs.eddi.engine.health.model.HealthProfile;
import ai.labs.eddi.engine.health.model.HealthProfile.MeasureOverride;
import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import ai.labs.eddi.engine.health.model.HealthUsage;
import ai.labs.eddi.engine.health.model.HealthUsagePoint;
import ai.labs.eddi.engine.health.model.HealthUsageQuery;
import ai.labs.eddi.engine.health.report.HealthMessage;
import ai.labs.eddi.engine.health.report.HealthMessageCode;
import ai.labs.eddi.engine.health.report.HealthReports.AgentHealth;
import ai.labs.eddi.engine.health.report.HealthReports.Check;
import ai.labs.eddi.engine.health.report.HealthReports.EffectivenessSection;
import ai.labs.eddi.engine.health.report.HealthReports.HealthCompare;
import ai.labs.eddi.engine.health.report.HealthReports.HealthSeries;
import ai.labs.eddi.engine.health.report.HealthReports.Marker;
import ai.labs.eddi.engine.health.report.HealthReports.Measure;
import ai.labs.eddi.engine.health.report.HealthReports.Section;
import ai.labs.eddi.engine.health.report.HealthReports.Series;
import ai.labs.eddi.engine.health.report.HealthReports.SeriesPoint;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import ai.labs.eddi.engine.ratings.model.RatingGroupBy;
import ai.labs.eddi.engine.ratings.model.RatingSummary;
import org.junit.jupiter.api.BeforeEach;
import ai.labs.eddi.engine.health.model.HealthOutcomeCount;
import ai.labs.eddi.engine.health.report.HealthReports;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("HealthReportService — report, series and compare from the stores")
class HealthReportServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-10T12:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 10);

    private IHealthTurnStore turns;
    private IHealthDailyStore daily;
    private IHealthDirtyDayStore dirty;
    private IHealthMarkerStore markers;
    private IConversationRatingStore ratings;
    private IAgentTestRunStore testRuns;
    private IDeploymentStore deployments;
    private HealthReportService service;

    @BeforeEach
    void setUp() {
        turns = mock(IHealthTurnStore.class);
        daily = mock(IHealthDailyStore.class);
        dirty = mock(IHealthDirtyDayStore.class);
        markers = mock(IHealthMarkerStore.class);
        ratings = mock(IConversationRatingStore.class);
        testRuns = mock(IAgentTestRunStore.class);
        deployments = mock(IDeploymentStore.class);
        service = new HealthReportService(turns, daily, dirty, markers, ratings, testRuns, deployments, HealthSettings.defaults(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        when(dirty.earliestPending(any(), any())).thenReturn(Optional.empty());
        when(turns.usage(any(), any())).thenReturn(new HealthUsage(10, 8, 40, 6, 2));
        when(ratings.summarize(any(), any())).thenReturn(List.of(RatingSummary.empty("all")));
    }

    static HealthTurnAggregate row(LocalDate day, Integer version, String origin, long turns) {
        List<Long> buckets = new ArrayList<>();
        for (int i = 0; i <= HealthTurnAggregator.DURATION_BOUNDS_MS.length; i++) {
            buckets.add(0L);
        }
        return new HealthTurnAggregate("agent", version, origin, day, turns, turns, turns, 0, Map.of(), 0, 0, Map.of(), 0, 0.0, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, 0, buckets, 4000, 0, 0);
    }

    private static Window last(int days) {
        return new Window(TODAY.minusDays(days - 1L), TODAY);
    }

    @Test
    @DisplayName("the report: interactive default origins, both periods counted, quality read only when permitted, a status")
    void report() {
        when(daily.find(eq("agent"), any(), any())).thenReturn(List.of(row(TODAY, 2, "api", 50), row(TODAY, 2, "schedule", 500)));

        AgentHealth report = service.report(new Scope("agent", last(30), null, null), "Support", false);

        assertEquals("support", report.preset());
        assertEquals(HealthOrigins.INTERACTIVE, report.origins());
        assertEquals(HealthDefaults.STATUS_HEALTHY, report.status(), "50 clean interactive turns: nothing to flag");
        assertTrue(report.reasons().isEmpty());
        assertEquals(TODAY.toString(), report.dataThrough());
        assertEquals(TODAY.minusDays(59).toString(), report.baseline().from());
        assertEquals(TODAY.minusDays(30).toString(), report.baseline().to());
        assertTrue(((Section) report.sections().get("quality")).restricted());
        verify(ratings, never()).summarize(any(), any());
        // The schedule turns are outside the interactive default.
        var reliability = (Section) report.sections().get("reliability");
        assertEquals(50, reliability.measures().get(0).n());
        // Usage: current period and a baseline inside the turn retention.
        ArgumentCaptor<HealthUsageQuery> query = ArgumentCaptor.forClass(HealthUsageQuery.class);
        ArgumentCaptor<LocalDate> lookback = ArgumentCaptor.forClass(LocalDate.class);
        verify(turns, times(2)).usage(query.capture(), lookback.capture());
        // A fixed 30-day look-back before each window.
        assertEquals(List.of(TODAY.minusDays(59), TODAY.minusDays(89)), lookback.getAllValues());
        assertEquals(HealthOrigins.INTERACTIVE, query.getAllValues().get(0).origins());
    }

    @Test
    @DisplayName("shared report: status and reasons over the link's sections only; no hints, no marker ids; checks only with reliability")
    void sharedReportJudgesOnlyItsSections() {
        List<Long> buckets = new ArrayList<>();
        for (int i = 0; i <= HealthTurnAggregator.DURATION_BOUNDS_MS.length; i++) {
            buckets.add(0L);
        }
        // 500 turns, a quarter failed by the agent: reliability is RED and critical.
        HealthTurnAggregate failing = new HealthTurnAggregate("agent", 2, "api", TODAY, 500, 500, 500, 125, Map.of(), 0, 0, Map.of(), 0, 0.0, 0, 0,
                0, 0, 0, 0, 0, 125, 0, 0, 0, buckets, 4000, 0, 0);
        when(daily.find(eq("agent"), any(), any())).thenReturn(List.of(failing));
        Scope scope = new Scope("agent", last(30), null, null);

        AgentHealth full = service.report(scope, "Support", false);
        assertEquals(HealthDefaults.STATUS_NEEDS_ATTENTION, full.status(), "the full report sees the failures");

        AgentHealth adoptionOnly = service.sharedReport(scope, "Support", List.of(HealthDefaults.ADOPTION));
        assertEquals(List.of(HealthDefaults.ADOPTION), List.copyOf(adoptionOnly.sections().keySet()));
        assertTrue(!HealthDefaults.STATUS_NEEDS_ATTENTION.equals(adoptionOnly.status()), "a link without reliability does not leak its status");
        assertTrue(adoptionOnly.reasons().stream().noneMatch(r -> "agentFailureRate".equals(r.measureId())));
        assertTrue(adoptionOnly.checks().isEmpty());

        AgentHealth reliability = service.sharedReport(scope, "Support", List.of(HealthDefaults.RELIABILITY));
        assertEquals(HealthDefaults.STATUS_NEEDS_ATTENTION, reliability.status());
        assertEquals(1, reliability.checks().size());
        assertTrue(reliability.reasons().stream().allMatch(r -> r.markerId() == null));
        for (Object section : reliability.sections().values()) {
            assertTrue(((Section) section).measures().stream().allMatch(m -> m.hint() == null), "no free-text hints");
        }
    }

    @Test
    @DisplayName("shared report: a marker id and a private override reason the full report carries are both removed")
    void sharedReportRedactsPopulatedPrivateData() {
        List<Long> buckets = new ArrayList<>();
        for (int i = 0; i <= HealthTurnAggregator.DURATION_BOUNDS_MS.length; i++) {
            buckets.add(0L);
        }
        // Clean in the baseline, a quarter failed today: a significant change for the
        // worse, explained by yesterday's deployment.
        HealthTurnAggregate before = new HealthTurnAggregate("agent", 2, "api", TODAY.minusDays(40), 500, 500, 500, 0, Map.of(), 0, 0, Map.of(),
                0, 0.0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, buckets, 4000, 0, 0);
        HealthTurnAggregate failing = new HealthTurnAggregate("agent", 2, "api", TODAY, 500, 500, 500, 125, Map.of(), 0, 0, Map.of(), 0, 0.0, 0, 0,
                0, 0, 0, 0, 0, 125, 0, 0, 0, buckets, 4000, 0, 0);
        when(daily.find(eq("agent"), any(), any())).thenReturn(List.of(before, failing));
        when(markers.findForAgent(eq("agent"), any(), any(), anyInt())).thenReturn(List.of(new HealthMarker("dep-1", "agent",
                NOW.minusSeconds(86_400), HealthMarker.KIND_DEPLOYMENT, "Deployed v2", 2)));
        String secret = "PRIVATE-CRM-CONTRACT-DISPUTE";
        HealthProfile withOverride = new HealthProfile("agent", "support", null, null, null, null,
                List.of(new MeasureOverride("apdex", null, MeasureOverride.IGNORED, secret, "2026-12-01")), true, null, null);
        HealthProfiles profiles = mock(HealthProfiles.class);
        when(profiles.effective(eq("agent"), any())).thenReturn(EffectiveHealthProfile.of(withOverride, "support", TODAY));
        service.withProfiles(profiles);
        Scope scope = new Scope("agent", last(30), null, null);

        AgentHealth full = service.report(scope, "Support", false);
        assertTrue(full.reasons().stream().anyMatch(r -> "dep-1".equals(r.markerId())), "the full report names the marker: " + full.reasons());
        assertTrue(((Section) full.sections().get(HealthDefaults.RELIABILITY)).measures().stream()
                .anyMatch(m -> m.hint() != null && m.hint().contains(secret)), "the full report carries the override reason");
        assertTrue(((Section) full.sections().get(HealthDefaults.RELIABILITY)).measures().stream()
                .anyMatch(m -> m.hintMessages() != null && m.hintMessages().toString().contains(secret)), "and as a parameter of its code");

        AgentHealth shared = service.sharedReport(scope, "Support", List.of(HealthDefaults.RELIABILITY));
        assertTrue(shared.reasons().stream().allMatch(r -> r.markerId() == null), "no marker id");
        assertTrue(((Section) shared.sections().get(HealthDefaults.RELIABILITY)).measures().stream().allMatch(m -> m.hint() == null),
                "no hint, so no override reason");
        assertTrue(((Section) shared.sections().get(HealthDefaults.RELIABILITY)).measures().stream().allMatch(m -> m.hintMessages() == null),
                "no hint parameters either");
        assertTrue(shared.reasons().stream().allMatch(r -> r.code() != null), "the reasons keep their codes: " + shared.reasons());
        assertFalse(shared.toString().contains(secret), "the reason is nowhere in the shared report");
    }

    @Test
    @DisplayName("an agent with only automated traffic is a task agent; a 90-day baseline is past the turn retention, so no usage there")
    void taskPresetAndRetention() {
        when(daily.find(eq("agent"), any(), any())).thenReturn(List.of(row(TODAY, 1, "schedule", 20)));
        AgentHealth report = service.report(new Scope("agent", last(90), null, null), "Batch", true);
        assertEquals("task", report.preset());
        assertFalse(report.origins().contains(HealthOrigins.AGENT_TEST));
        assertTrue(report.origins().contains(HealthOrigins.SCHEDULE));
        verify(turns, times(1)).usage(any(), any());
        assertFalse(((Section) report.sections().get("quality")).restricted());
    }

    @Test
    @DisplayName("dataThrough is the day before the earliest day overdue for the rollup — one marked a moment ago is not behind")
    void dataThrough() {
        when(dirty.earliestPending("agent", NOW.minus(HealthSettings.defaults().rollupInterval()))).thenReturn(Optional.of(TODAY.minusDays(2)));
        assertEquals(TODAY.minusDays(3), service.dataThrough("agent"));
        when(dirty.earliestPending("agent", NOW.minus(HealthSettings.defaults().rollupInterval()))).thenReturn(Optional.empty());
        assertEquals(TODAY, service.dataThrough("agent"));
    }

    @Test
    @DisplayName("a window ending today counts the elapsed part of today; a past window its full days")
    void exposure() {
        assertEquals(6.5, service.exposureDays(last(7)), 1e-9, "12:00 UTC");
        assertEquals(7.0, service.exposureDays(new Window(TODAY.minusDays(13), TODAY.minusDays(7))), 1e-9);
    }

    @Test
    @DisplayName("repeated reads within the cache TTL hit the store once")
    void cached() {
        when(daily.find(eq("agent"), any(), any())).thenReturn(List.of(row(TODAY, 1, "api", 10)));
        service.report(new Scope("agent", last(7), null, null), "A", false);
        service.report(new Scope("agent", last(7), null, null), "A", false);
        verify(daily, times(1)).find(eq("agent"), any(), any());
        verify(turns, times(2)).usage(any(), any());
    }

    @Test
    @DisplayName("golden suite: the newest finished run of the deployed version; ERROR runs say nothing; old runs are stale")
    void goldenSuite() throws Exception {
        DeploymentInfo info = new DeploymentInfo();
        info.setAgentId("agent");
        info.setAgentVersion(8);
        info.setEnvironment(Deployment.Environment.production);
        info.setDeploymentStatus(DeploymentInfo.DeploymentStatus.deployed);
        when(deployments.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(info));
        long recent = NOW.minusSeconds(3600).toEpochMilli();
        long old = NOW.minusSeconds(30L * 24 * 3600).toEpochMilli();
        when(testRuns.listByAgent("agent", 0, HealthReportService.TEST_RUNS_SCANNED)).thenReturn(List.of(
                run(9, AgentTestRun.Status.PASSED, recent), run(8, AgentTestRun.Status.ERROR, recent), run(8, AgentTestRun.Status.FAILED, old)));

        Check check = service.goldenSuite("agent");
        assertEquals("FAIL", check.state());
        assertEquals(8, check.version());
        assertTrue(check.stale());

        when(testRuns.listByAgent("agent", 0, HealthReportService.TEST_RUNS_SCANNED)).thenReturn(List.of());
        Check none = service.goldenSuite("agent");
        assertEquals("UNKNOWN", none.state());
        assertNull(none.at());
    }

    @Test
    @DisplayName("golden suite: runs are filtered before the page limit — 50 newer runs of another version do not hide the deployed one's")
    void goldenSuitePagesPastOtherVersions() throws Exception {
        DeploymentInfo info = new DeploymentInfo();
        info.setAgentId("agent");
        info.setAgentVersion(8);
        info.setEnvironment(Deployment.Environment.production);
        when(deployments.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(info));
        long recent = NOW.minusSeconds(3600).toEpochMilli();
        List<AgentTestRun> newer = new ArrayList<>();
        for (int i = 0; i < HealthReportService.TEST_RUNS_SCANNED; i++) {
            newer.add(run(9, AgentTestRun.Status.PASSED, recent));
        }
        when(testRuns.listByAgent("agent", 0, HealthReportService.TEST_RUNS_SCANNED)).thenReturn(newer);
        when(testRuns.listByAgent("agent", 1, HealthReportService.TEST_RUNS_SCANNED))
                .thenReturn(List.of(run(8, AgentTestRun.Status.FAILED, recent - 1000)));

        Check check = service.goldenSuite("agent");
        assertEquals("FAIL", check.state());
        assertEquals(8, check.version());
    }

    @Test
    @DisplayName("golden suite: a page short because the store omitted an unreadable run is not the last page")
    void goldenSuiteShortPageIsNotTheLast() throws Exception {
        DeploymentInfo info = new DeploymentInfo();
        info.setAgentId("agent");
        info.setAgentVersion(8);
        info.setEnvironment(Deployment.Environment.production);
        when(deployments.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(info));
        long recent = NOW.minusSeconds(3600).toEpochMilli();
        List<AgentTestRun> shortPage = new ArrayList<>();
        for (int i = 0; i < HealthReportService.TEST_RUNS_SCANNED - 1; i++) {
            shortPage.add(run(9, AgentTestRun.Status.PASSED, recent));
        }
        when(testRuns.listByAgent("agent", 0, HealthReportService.TEST_RUNS_SCANNED)).thenReturn(shortPage);
        when(testRuns.listByAgent("agent", 1, HealthReportService.TEST_RUNS_SCANNED))
                .thenReturn(List.of(run(8, AgentTestRun.Status.PASSED, recent - 1000)));

        assertEquals("PASS", service.goldenSuite("agent").state());
    }

    @Test
    @DisplayName("golden suite: a failed deployment lookup is UNKNOWN, never a pass of whatever version ran last")
    void goldenSuiteDeploymentLookupFails() throws Exception {
        when(deployments.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenThrow(new IllegalStateException("store down"));
        when(testRuns.listByAgent(eq("agent"), anyInt(), anyInt()))
                .thenReturn(List.of(run(9, AgentTestRun.Status.PASSED, NOW.minusSeconds(60).toEpochMilli())));

        Check check = service.goldenSuite("agent");
        assertEquals("UNKNOWN", check.state());
        assertNull(check.version());
        verify(testRuns, never()).listByAgent(any(), anyInt(), anyInt());
    }

    private static AgentTestRun run(int version, AgentTestRun.Status status, long finishedAt) {
        return new AgentTestRun("r", "s", 1, "suite", "agent", version, status, "u", finishedAt - 1000, finishedAt, 1000L, 0.0, null, false,
                List.of(), 1, 1, 0, List.of(), false, null, null, null);
    }

    @Test
    @DisplayName("series: a point per day, null for a day without data, grouped by version; markers stored and derived")
    void series() {
        Window window = last(3);
        when(daily.find(eq("agent"), any(), any())).thenReturn(List.of(row(TODAY, 7, "api", 40), row(TODAY, 8, "api", 60)));
        when(turns.dailyUsage(any(), eq("version"))).thenReturn(List.of(new HealthUsagePoint(TODAY, "8", 5, 4, 60, 3)));
        when(markers.findForAgent(eq("agent"), any(), any(), anyInt())).thenReturn(
                List.of(new HealthMarker("m-1", "agent", TODAY.minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().plusSeconds(60),
                        HealthMarker.KIND_DEPLOYMENT, "v8 deployed (production)", 8)));
        when(markers.findGlobal(eq(List.of("default", "t.team.1")), any(), any(), anyInt())).thenReturn(
                List.of(new HealthMarker("g-x", null, TODAY.minusDays(2).atStartOfDay(ZoneOffset.UTC).toInstant(),
                        HealthMarker.KIND_GLOBAL_VARIABLE_CHANGE, "Global variables changed", null, "t.team.1")));
        when(daily.firstDayByVersion(eq("agent"), any())).thenReturn(Map.of(7, TODAY.minusDays(40), 8, TODAY));

        HealthSeries series = service.series(new Scope("agent", window, null, null, List.of("default", "t.team.1")),
                List.of("agentFailureRate", "sessions"), "version", true);

        Series v7 = series.series().stream().filter(s -> s.measure().equals("agentFailureRate") && "7".equals(s.group())).findFirst().orElseThrow();
        assertEquals(3, v7.points().size());
        assertEquals(new SeriesPoint(TODAY.minusDays(2).toString(), null, 0), v7.points().get(0));
        assertEquals(0.0, v7.points().get(2).value());
        assertEquals(40, v7.points().get(2).n());
        Series sessions8 = series.series().stream().filter(s -> s.measure().equals("sessions") && "8".equals(s.group())).findFirst().orElseThrow();
        assertEquals(5.0, sessions8.points().get(2).value());
        assertEquals(List.of("g-x", "m-1", "vft-8"), series.markers().stream().map(Marker::id).toList());
    }

    @Test
    @DisplayName("portfolio traffic: a 90-day window is counted but its baseline is not; a window past the retention is not counted")
    void portfolioSessionsRetention() {
        when(turns.portfolioSessions(any(), any(), any(), any(), any(), any())).thenReturn(Map.of("a", new HealthPortfolioSessions(5, 6, 0, 0)));
        HealthPortfolioSessions ninety = service.portfolioSessions(List.of("a"), last(90)).get("a");
        assertEquals(5L, ninety.interactiveNow());
        assertNull(ninety.interactiveBefore());
        // Read without baseline days.
        verify(turns).portfolioSessions(any(), eq(TODAY.minusDays(89)), eq(TODAY.minusDays(89)), eq(TODAY), any(), any());

        HealthPortfolioSessions old = service.portfolioSessions(List.of("b"), new Window(TODAY.minusDays(120), TODAY.minusDays(100))).get("b");
        assertNull(old.interactiveNow());
        assertNull(old.allBefore());
    }

    @Test
    @DisplayName("portfolio traffic: a baseline that falls out of retention at UTC midnight is not served from the batch read made the day before")
    void portfolioSessionsBatchKeyCarriesTheReadRange() throws Exception {
        AtomicReference<Instant> now = new AtomicReference<>(NOW);
        Clock moving = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        service = new HealthReportService(turns, daily, dirty, markers, ratings, testRuns, deployments, HealthSettings.defaults(), moving);
        CountDownLatch lookingUp = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Map<String, HealthPortfolioSessions> slow = new HashMap<>(Map.of("a", new HealthPortfolioSessions(5, 6, 3, 4))) {
            @Override
            public HealthPortfolioSessions getOrDefault(Object key, HealthPortfolioSessions defaultValue) {
                lookingUp.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.getOrDefault(key, defaultValue);
            }
        };
        when(turns.portfolioSessions(any(), any(), any(), any(), any(), any())).thenReturn(slow);
        // [TODAY-45, TODAY-1] is 45 days, so its baseline starts at TODAY-90: on the
        // retention cutoff today, and one day past it tomorrow.
        Window window = new Window(TODAY.minusDays(45), TODAY.minusDays(1));
        AtomicReference<HealthPortfolioSessions> today = new AtomicReference<>();
        AtomicReference<HealthPortfolioSessions> tomorrow = new AtomicReference<>();
        Thread first = new Thread(() -> today.set(service.portfolioSessions(List.of("a"), window).get("a")));
        first.start();
        assertTrue(lookingUp.await(5, TimeUnit.SECONDS));
        // UTC midnight passes while the first read is still in flight.
        now.set(NOW.plusSeconds(24 * 3600));
        Thread second = new Thread(() -> tomorrow.set(service.portfolioSessions(List.of("a"), window).get("a")));
        second.start();
        long deadline = System.currentTimeMillis() + 5_000;
        while (second.getState() != Thread.State.WAITING && second.getState() != Thread.State.TIMED_WAITING
                && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }
        release.countDown();
        first.join(5_000);
        second.join(5_000);

        assertEquals(3L, today.get().interactiveBefore());
        assertNull(tomorrow.get().interactiveBefore(), "the baseline is past the retention tomorrow, so it is not counted");
    }

    @Test
    @DisplayName("series pick the preset from the report's rows (window and baseline), and draw points from the window only")
    void seriesPresetMatchesTheReport() {
        Window window = last(3);
        LocalDate inBaseline = window.baseline().from();
        // Interactive traffic in the baseline only, automated traffic in the window.
        when(daily.find("agent", inBaseline, TODAY)).thenReturn(List.of(row(inBaseline, 1, "api", 10), row(TODAY, 1, "schedule", 30)));

        AgentHealth report = service.report(new Scope("agent", window, null, null), "Support", false);
        HealthSeries series = service.series(new Scope("agent", window, null, null), List.of("agentFailureRate"), "none", false);

        assertEquals("support", report.preset());
        Series failures = series.series().get(0);
        // The support preset excludes the schedule turns, as in the report; the
        // baseline's api row is not a point.
        assertEquals(3, failures.points().size());
        assertTrue(failures.points().stream().allMatch(p -> p.value() == null && p.n() == 0));
        verify(daily, never()).find("agent", window.from(), TODAY);
    }

    @Test
    @DisplayName("the session views' default origins come from the report's rows (window and baseline)")
    void effectiveOriginsMatchTheReport() {
        Window window = last(3);
        LocalDate inBaseline = window.baseline().from();
        // Interactive traffic in the baseline only, automated traffic in the window.
        when(daily.find("agent", inBaseline, TODAY)).thenReturn(List.of(row(inBaseline, 1, "api", 10), row(TODAY, 1, "schedule", 30)));

        AgentHealth report = service.report(new Scope("agent", window, null, null), "Support", false);
        List<String> origins = service.effectiveOrigins("agent", window, null);

        assertEquals("support", report.preset());
        assertEquals(report.origins(), origins);
        assertFalse(origins.contains("schedule"));
        assertEquals(List.of("schedule"), service.effectiveOrigins("agent", window, List.of("schedule")));
        verify(daily, never()).find("agent", window.from(), TODAY);
    }

    @Test
    @DisplayName("series: a failed rating read is unavailable, not a measured zero; a day without ratings in a good read is zero")
    void seriesRatingReadFailure() {
        when(daily.find(eq("agent"), any(), any())).thenReturn(List.of(row(TODAY, 1, "api", 40)));
        when(turns.dailyUsage(any(), any())).thenReturn(List.of(new HealthUsagePoint(TODAY, null, 5, 4, 40, 3)));
        when(ratings.summarize(any(), eq(RatingGroupBy.DAY))).thenReturn(List.of());

        Series good = service.series(new Scope("agent", last(2), null, null), List.of("ratingResponseRate"), "none", true).series().get(0);
        assertEquals(0.0, good.points().get(1).value());
        assertEquals(5, good.points().get(1).n());

        when(ratings.summarize(any(), eq(RatingGroupBy.DAY))).thenThrow(new IllegalStateException("ratings down"));
        HealthReportService fresh = new HealthReportService(turns, daily, dirty, markers, ratings, testRuns, deployments,
                HealthSettings.defaults(), Clock.fixed(NOW, ZoneOffset.UTC));
        Series failed = fresh.series(new Scope("agent", last(2), null, null), List.of("ratingResponseRate"), "none", true).series().get(0);
        assertTrue(failed.points().stream().allMatch(p -> p.value() == null && p.n() == 0));
    }

    @Test
    @DisplayName("series without rating permission answer null rating points")
    void seriesRestricted() {
        when(daily.find(eq("agent"), any(), any())).thenReturn(List.of(row(TODAY, 1, "api", 40)));
        HealthSeries series = service.series(new Scope("agent", last(2), null, null), List.of("ratingScore"), "none", false);
        assertTrue(series.series().get(0).points().stream().allMatch(p -> p.value() == null && p.n() == 0));
        verify(ratings, never()).summarize(any(), any());
    }

    @Test
    @DisplayName("compare: the newer version since its first turn, the older over its last days before; a version without turns is empty")
    void compare() {
        when(daily.firstDayByVersion(eq("agent"), any())).thenReturn(Map.of(7, TODAY.minusDays(60), 8, TODAY.minusDays(5)));
        when(daily.find(eq("agent"), any(), any())).thenReturn(List.of(row(TODAY.minusDays(10), 7, "api", 100), row(TODAY, 8, "api", 100)));

        HealthCompare compare = service.compare("agent", 7, 8, 14, null, false);

        assertEquals(TODAY.minusDays(5).toString(), compare.to().window().from());
        assertEquals(TODAY.toString(), compare.to().window().to());
        assertEquals(TODAY.minusDays(6).toString(), compare.from().window().to());
        assertEquals(TODAY.minusDays(19).toString(), compare.from().window().from());
        assertTrue(compare.deltas().stream().anyMatch(d -> d.measureId().equals("agentFailureRate")));

        verify(daily).firstDayByVersion("agent", HealthReportService.firstTurnOrigins(null));
        assertFalse(HealthReportService.firstTurnOrigins(null).contains(HealthOrigins.AGENT_TEST), "test runs are no first turn");
        assertEquals(List.of("api", "agent-test"), HealthReportService.firstTurnOrigins(List.of("api", "agent-test")));
        when(daily.firstDayByVersion(eq("agent"), any())).thenReturn(Map.of());
        HealthCompare unknown = service.compare("agent", 3, 4, 14, null, false);
        assertEquals(TODAY.toString(), unknown.to().window().from());
    }

    @Test
    @DisplayName("M4: while the outcome evaluation has not reached the period's end, outcome measures say so and the hint names the day")
    void outcomesStillEvaluating() {
        IHealthOutcomeStore outcomes = mock(IHealthOutcomeStore.class);
        when(outcomes.counts(any(), anyBoolean(), any()))
                .thenReturn(List.of(new HealthOutcomeCount(null, null, "ASSUMED_RESOLVED", "silence", true, false, 40, 80)));
        when(outcomes.watermark()).thenReturn(Optional.of(Instant.parse("2026-10-20T08:00:00Z")));
        service.withOutcomes(outcomes);
        HealthPeriods.Window window = new HealthPeriods.Window(TODAY.minusDays(6), TODAY);
        assertEquals("Outcomes are still being evaluated (through 2026-10-20)", service.outcomesPendingHint(window).text());
        HealthReports.AgentHealth report = service.report(new HealthReportService.Scope("agent", window, null, null), "A", false);
        HealthReports.EffectivenessSection effectiveness = (HealthReports.EffectivenessSection) report.sections().get("effectiveness");
        HealthReports.Measure resolution = effectiveness.measures().get(0);
        assertEquals(1.0, resolution.value(), "the value so far is shown");
        assertEquals("Outcomes are still being evaluated (through 2026-10-20)", resolution.hint());
        List<HealthMessage> pending = List
                .of(HealthMessage.of(HealthMessageCode.OUTCOMES_PENDING_THROUGH, Map.of("through", "2026-10-20")));
        assertEquals(pending, service.outcomesPendingHint(window).messages());
        assertEquals(pending, resolution.hintMessages(), "the report measure keeps the messages");

        // A window that ended before the watermark is complete.
        assertEquals(null, service.outcomesPendingHint(new HealthPeriods.Window(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 18))));
    }

    @Test
    @DisplayName("M4: caught up within the slack, or never run, are told apart")
    void outcomesCaughtUp() {
        IHealthOutcomeStore outcomes = mock(IHealthOutcomeStore.class);
        when(outcomes.watermark()).thenReturn(Optional.of(NOW.minusSeconds(120)));
        service.withOutcomes(outcomes);
        assertEquals(null, service.outcomesPendingHint(new HealthPeriods.Window(TODAY.minusDays(6), TODAY)));
        IHealthOutcomeStore never = mock(IHealthOutcomeStore.class);
        when(never.watermark()).thenReturn(Optional.empty());
        HealthReportService fresh = new HealthReportService(turns, daily, dirty, markers, ratings, testRuns, deployments, HealthSettings.defaults(),
                Clock.fixed(NOW, ZoneOffset.UTC)).withOutcomes(never);
        HealthHint hint = fresh.outcomesPendingHint(new HealthPeriods.Window(TODAY.minusDays(6), TODAY));
        assertEquals("Outcomes are still being evaluated", hint.text());
        assertEquals(List.of(HealthMessage.of(HealthMessageCode.OUTCOMES_PENDING)), hint.messages());
    }

    @Test
    @DisplayName("outcomesPendingHint: an unreadable watermark is reported as unknown, not as caught up")
    void outcomesWatermarkUnreadable() {
        IHealthOutcomeStore broken = mock(IHealthOutcomeStore.class);
        when(broken.watermark()).thenThrow(new IllegalStateException("store down"));
        service.withOutcomes(broken);
        HealthHint hint = service.outcomesPendingHint(new HealthPeriods.Window(TODAY.minusDays(6), TODAY));
        assertEquals(HealthReportService.OUTCOMES_PROGRESS_UNREADABLE, hint.text());
        assertEquals(List.of(HealthMessage.of(HealthMessageCode.OUTCOMES_PROGRESS_UNREADABLE)), hint.messages());
    }

    @Test
    @DisplayName("compare: the side of a version without turns is all null — no zero sessions, no -100 % delta — the other keeps its values")
    void compareVersionWithoutTurns() {
        when(daily.firstDayByVersion(eq("agent"), any())).thenReturn(Map.of(7, TODAY.minusDays(60)));
        when(daily.find(eq("agent"), any(), any())).thenReturn(List.of(row(TODAY.minusDays(3), 7, "api", 100)));
        when(turns.usage(argThat(q -> q != null && Integer.valueOf(8).equals(q.version())), any())).thenReturn(HealthUsage.EMPTY);

        HealthCompare compare = service.compare("agent", 7, 8, 14, null, false);

        Measure v8Sessions = measureOf(compare.to().sections(), "sessions");
        assertNull(v8Sessions.value());
        assertEquals(HealthMeasures.HINT_NO_TURNS, v8Sessions.hint());
        assertNull(measureOf(compare.to().sections(), "agentFailureRate").value());
        assertEquals(10.0, measureOf(compare.from().sections(), "sessions").value());
        assertTrue(compare.deltas().isEmpty(), "no delta against a side without values");
    }

    private static Measure measureOf(Map<String, Object> sections, String id) {
        for (Object section : sections.values()) {
            List<Measure> measures = section instanceof Section s
                    ? s.measures()
                    : section instanceof EffectivenessSection e ? e.measures() : List.of();
            for (Measure m : measures) {
                if (m.id().equals(id)) {
                    return m;
                }
            }
        }
        throw new AssertionError("no measure " + id);
    }

    @Test
    @DisplayName("portfolio: each agent's entry is published before the shared read is released, so a request in that gap reads nothing again")
    void sharedBatchPublishesBeforeRelease() throws Exception {
        CountDownLatch lookingUp = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Map<String, HealthPortfolioSessions> slow = new HashMap<>(Map.of("a", new HealthPortfolioSessions(5, 6, 0, 0))) {
            @Override
            public HealthPortfolioSessions getOrDefault(Object key, HealthPortfolioSessions defaultValue) {
                lookingUp.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.getOrDefault(key, defaultValue);
            }
        };
        when(turns.portfolioSessions(any(), any(), any(), any(), any(), any())).thenReturn(slow);

        Thread first = new Thread(() -> service.portfolioSessions(List.of("a"), last(7)));
        first.start();
        assertTrue(lookingUp.await(5, TimeUnit.SECONDS));
        Thread second = new Thread(() -> service.portfolioSessions(List.of("a"), last(7)));
        second.start();
        long deadline = System.currentTimeMillis() + 5_000;
        while (second.getState() != Thread.State.WAITING && second.getState() != Thread.State.TIMED_WAITING
                && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }
        release.countDown();
        first.join(5_000);
        second.join(5_000);

        verify(turns, times(1)).portfolioSessions(any(), any(), any(), any(), any(), any());
        assertEquals(5L, service.portfolioSessions(List.of("a"), last(7)).get("a").interactiveNow());
    }
}
