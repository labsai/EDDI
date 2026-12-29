/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.HealthMeasures.OutcomeStats;
import ai.labs.eddi.engine.health.HealthMeasures.PeriodData;
import ai.labs.eddi.engine.health.HealthMeasures.Totals;
import ai.labs.eddi.engine.health.model.HealthProfile;
import ai.labs.eddi.engine.health.model.HealthProfile.MeasureOverride;
import ai.labs.eddi.engine.health.report.HealthMessage;
import ai.labs.eddi.engine.health.report.HealthMessageCode;
import ai.labs.eddi.engine.health.report.HealthReports.BreakdownEntry;
import ai.labs.eddi.engine.health.report.HealthReports.Marker;
import ai.labs.eddi.engine.health.report.HealthReports.Measure;
import ai.labs.eddi.engine.health.report.HealthReports.Reason;
import ai.labs.eddi.engine.health.report.HealthReports.Section;
import ai.labs.eddi.engine.health.report.HealthReports.Thresholds;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("Agent Health reasons and hints: the code and parameters beside the unchanged English")
class HealthReasonCodesTest {

    private static final Thresholds FAILURES = new Thresholds(0.01, 0.05, false);

    private static Measure failures(Double value, String band, Double delta) {
        return new Measure("agentFailureRate", "Agent-caused failures", "SCORED", true, "ratio", value, 1000, null,
                delta == null ? null : value - delta, delta, delta != null, true, band, FAILURES, null, null);
    }

    private static Marker marker(Integer version, String at) {
        return new Marker("m-1", at, "DEPLOYMENT", "Rolled out", version);
    }

    @Test
    @DisplayName("a band alone: MEASURE_TARGET with the value and the green limit")
    void target() {
        Reason r = HealthStatusRules.reason(failures(0.08, "RED", null), "RED", false, null);
        assertEquals("Agent-caused failures 8 % (target ≤ 1 %)", r.text());
        assertEquals("MEASURE_TARGET", r.code());
        assertEquals(Map.of("label", "Agent-caused failures", "unit", "ratio", "value", 0.08, "target", 0.01, "higherIsBetter", false),
                r.params());
    }

    @Test
    @DisplayName("a green band without a change: MEASURE_BAND with the value alone")
    void band() {
        Reason r = HealthStatusRules.reason(failures(0.004, "GREEN", null), "AMBER", false, null);
        assertEquals("Agent-caused failures 0.4 %", r.text());
        assertEquals("MEASURE_BAND", r.code());
        assertEquals(Map.of("label", "Agent-caused failures", "unit", "ratio", "value", 0.004), r.params());
    }

    @Test
    @DisplayName("a change since a version: MEASURE_CHANGE_SINCE with delta, version and UTC day")
    void changeSince() {
        Reason r = HealthStatusRules.reason(failures(0.08, "RED", 0.07), "RED", true, marker(8, "2026-11-03T23:30:00Z"));
        assertEquals("Agent-caused failures 8 % (+7 pp since v8 on 3 Nov)", r.text());
        assertEquals("m-1", r.markerId());
        assertEquals("MEASURE_CHANGE_SINCE", r.code());
        assertEquals(Map.of("label", "Agent-caused failures", "unit", "ratio", "value", 0.08, "delta", 0.07, "sinceVersion", 8, "sinceDay",
                "2026-11-03"), r.params());
    }

    @Test
    @DisplayName("a marker without a version sends its label; an unreadable instant sends no day")
    void changeSinceLabel() {
        Reason r = HealthStatusRules.reason(failures(0.08, "RED", 0.07), "RED", true, marker(null, "yesterday"));
        assertEquals("Agent-caused failures 8 % (+7 pp since Rolled out)", r.text());
        assertEquals("Rolled out", r.params().get("sinceLabel"));
        assertNull(r.params().get("sinceVersion"));
        assertNull(r.params().get("sinceDay"));
    }

    @Test
    @DisplayName("a change without a marker: MEASURE_CHANGE_PREVIOUS")
    void changePrevious() {
        Reason r = HealthStatusRules.reason(failures(0.08, "RED", 0.07), "RED", true, null);
        assertEquals("Agent-caused failures 8 % (+7 pp vs. the previous period)", r.text());
        assertEquals("MEASURE_CHANGE_PREVIOUS", r.code());
        assertEquals(Map.of("label", "Agent-caused failures", "unit", "ratio", "value", 0.08, "delta", 0.07), r.params());
    }

    @Test
    @DisplayName("silence: RESOLUTION_MOSTLY_SILENCE with the share as a ratio")
    void silence() {
        Measure resolution = new Measure("resolutionRate", "Resolution", "SCORED", true, "ratio", 0.8, 100, null, null, null, false, "GREEN",
                null, List.of(new BreakdownEntry("confirmed", "Confirmed", 0.36, 36), new BreakdownEntry("silence", "Silence", 0.64, 64)),
                null);
        Reason r = HealthStatusRules.silenceReason(Map.of(HealthDefaults.EFFECTIVENESS, new Section(false, List.of(resolution))), null);
        assertEquals("Resolution rests mostly on silence: 64 % of resolved sessions are assumed because people went quiet", r.text());
        assertEquals("RESOLUTION_MOSTLY_SILENCE", r.code());
        assertEquals(Map.of("share", 0.64), r.params());
    }

    @Test
    @DisplayName("not enough data: the measure's hint parts travel in the reason")
    void notEnoughData() {
        PeriodData data = new PeriodData(new Totals(10, 0, 0, 0, Map.of(), Map.of(), 0, 0, 0, 0, 0, 0, List.of(), null), null, null, 7.0);
        Measure few = HealthMeasures.pointOf("agentFailureRate", data);
        HealthMessage fewSamples = HealthMessage.of(HealthMessageCode.FEW_SAMPLES, Map.of("minimum", 30L, "sample", "turns"));
        assertEquals("Fewer than 30 turns in this period", few.hint());
        assertEquals(List.of(fewSamples), few.hintMessages());

        Reason r = HealthStatusRules
                .evaluate(Map.of(HealthDefaults.RELIABILITY, new Section(false, List.of(few))), null, List.of()).reasons().get(0);
        assertEquals("Not enough data: fewer than 30 turns in this period", r.text());
        assertEquals("NOT_ENOUGH_DATA", r.code());
        assertEquals(Map.of("hints", List.of(fewSamples)), r.params());
    }

    @Test
    @DisplayName("not enough data without any hint: the code alone")
    void notEnoughDataWithoutHint() {
        Reason r = HealthStatusRules.evaluate(Map.of(), null, List.of()).reasons().get(0);
        assertEquals("Not enough data in this period", r.text());
        assertEquals("NOT_ENOUGH_DATA", r.code());
        assertEquals(Map.of(), r.params());
    }

    @Test
    @DisplayName("sample nouns travel as keys a client can pluralise")
    void sampleKeys() {
        assertEquals(Set.of("turns", "timedTurns", "sessions", "engagedSessions", "conversationRatings", "ratedReplies",
                "resolvedSessions", "users"),
                HealthDefaults.MEASURES.values().stream().map(d -> HealthMeasures.camelCase(d.sampleNoun())).collect(Collectors.toSet()));
    }

    @Test
    @DisplayName("a composite hint keeps one part per sentence, in order")
    void compositeHint() {
        HealthProfile stored = new HealthProfile("agent", "support", null, null, null, null,
                List.of(new MeasureOverride("resolutionRate", null, MeasureOverride.IGNORED, "CRM outage", "2026-11-14")), true, null, null);
        OutcomeStats pending = OutcomeStats.of(List.of(), 0.5)
                .withPending(HealthHint.of(HealthMessageCode.OUTCOMES_PENDING_THROUGH, Map.of("through", "2026-11-02"),
                        "Outcomes are still being evaluated (through 2026-11-02)"));
        PeriodData data = new PeriodData(Totals.EMPTY, null, null, 7.0, pending);
        Measure m = HealthMeasures.measure("resolutionRate", data, null,
                EffectiveHealthProfile.of(stored, "support", LocalDate.of(2026, 11, 10)));

        assertEquals("No engaged session closed in this period; Outcomes are still being evaluated (through 2026-11-02). "
                + "Ignored in the status until 2026-11-14: CRM outage", m.hint());
        assertEquals(List.of("NO_CLOSED_SESSIONS", "OUTCOMES_PENDING_THROUGH", "IGNORED_IN_STATUS"),
                m.hintMessages().stream().map(HealthMessage::code).toList());
        assertEquals(Map.of("until", "2026-11-14", "reason", "CRM outage"), m.hintMessages().get(2).params());
    }

    @Test
    @DisplayName("a withheld rate: LOW_OUTCOME_COVERAGE with both shares as ratios")
    void lowCoverage() {
        OutcomeStats outcomes = new OutcomeStats(100, 100, 500, 100, 20, 0, 0, 0, 0, 0, 0, 0, 0, 68, 0.5, null);
        Measure m = HealthMeasures.pointOf("escalationRate", new PeriodData(Totals.EMPTY, null, null, 7.0, outcomes));
        assertEquals(String.format(HealthMeasures.HINT_LOW_COVERAGE, 32, 50), m.hint());
        assertEquals(List.of(HealthMessage.of(HealthMessageCode.LOW_OUTCOME_COVERAGE, Map.of("coverage", 0.32, "required", 0.5))),
                m.hintMessages());
    }

    @Test
    @DisplayName("params are raw: only the English rounds the coverage and the silence share")
    void rawRatios() {
        OutcomeStats outcomes = new OutcomeStats(1000, 1000, 5000, 1000, 200, 0, 0, 0, 0, 0, 0, 0, 0, 506, 0.495, null);
        Measure m = HealthMeasures.pointOf("escalationRate", new PeriodData(Totals.EMPTY, null, null, 7.0, outcomes));
        assertEquals(String.format(HealthMeasures.HINT_LOW_COVERAGE, 49, 50), m.hint());
        assertEquals(Map.of("coverage", 0.494, "required", 0.495), m.hintMessages().get(0).params());

        Measure resolution = new Measure("resolutionRate", "Resolution", "SCORED", true, "ratio", 0.8, 1000, null, null, null, false, "GREEN",
                null, List.of(new BreakdownEntry("confirmed", "Confirmed", 0.364, 364), new BreakdownEntry("silence", "Silence", 0.636, 636)),
                null);
        Reason r = HealthStatusRules.silenceReason(Map.of(HealthDefaults.EFFECTIVENESS, new Section(false, List.of(resolution))), null);
        assertEquals("Resolution rests mostly on silence: 64 % of resolved sessions are assumed because people went quiet", r.text());
        assertEquals(Map.of("share", 0.636), r.params());
    }

    @Test
    @DisplayName("business measures carry codes for their hints too")
    void business() {
        Measure none = HealthBusinessMeasures.measure("order.placed", null, List.of(), null, 1.0, null);
        assertEquals(HealthBusinessMeasures.HINT_NONE, none.hint());
        assertEquals("BUSINESS_NO_EVENTS", none.hintMessages().get(0).code());
        Measure retention = HealthBusinessMeasures.measure("order.placed", null, null, null, 1.0, HealthBusinessMeasures.RETENTION);
        assertEquals(HealthBusinessMeasures.HINT_RETENTION, retention.hint());
        assertEquals("BUSINESS_EVENTS_RETENTION", retention.hintMessages().get(0).code());
    }
}
