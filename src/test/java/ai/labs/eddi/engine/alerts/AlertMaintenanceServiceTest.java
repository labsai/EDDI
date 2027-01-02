/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.alerts;

import ai.labs.eddi.engine.alerts.model.AlertEvent;
import ai.labs.eddi.engine.alerts.model.AlertCondition;
import ai.labs.eddi.engine.alerts.model.AlertMatch;
import ai.labs.eddi.engine.alerts.model.AlertScope;
import ai.labs.eddi.engine.alerts.model.WatchAlertEvent;
import ai.labs.eddi.engine.alerts.model.AlertRule;
import ai.labs.eddi.engine.alerts.model.AlertSource;
import ai.labs.eddi.engine.alerts.model.DeliveryTarget;
import ai.labs.eddi.engine.alerts.model.ErrorKind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import static ai.labs.eddi.engine.alerts.AlertTestData.AGENT;
import static ai.labs.eddi.engine.alerts.AlertTestData.CONVERSATION;
import static ai.labs.eddi.engine.alerts.AlertTestData.NOW;
import static ai.labs.eddi.engine.alerts.AlertTestData.RULE_ID;
import static ai.labs.eddi.engine.alerts.AlertTestData.errorRule;
import static ai.labs.eddi.engine.alerts.AlertTestData.event;
import static ai.labs.eddi.engine.alerts.AlertTestData.pending;
import static ai.labs.eddi.engine.alerts.AlertTestData.withThrottle;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("AlertMaintenanceService — retries, digests, retention")
class AlertMaintenanceServiceTest {

    private IAlertEventStore events;
    private IAlertRuleStore rules;
    private AlertDeliveryService delivery;
    private AlertMaintenanceService service;

    @BeforeEach
    void setUp() {
        events = mock(IAlertEventStore.class);
        rules = mock(IAlertRuleStore.class);
        delivery = mock(AlertDeliveryService.class);
        service = new AlertMaintenanceService(events, rules, delivery, AlertSettings.defaults(), new AlertMetrics(new SimpleMeterRegistry()),
                Clock.fixed(NOW, ZoneOffset.UTC));
        when(events.claimDue(any(), any(), anyInt())).thenReturn(List.of());
        when(rules.findEnabled()).thenReturn(List.of());
        // read() follows whatever findEnabled() currently answers, like a store would.
        when(rules.read(any())).thenAnswer(inv -> rules.findEnabled().stream().filter(r -> r.id().equals(inv.getArgument(0))).findFirst());
        when(events.markDigested(any())).thenAnswer(inv -> (long) ((Collection<?>) inv.getArgument(0)).size());
        when(events.insert(any())).thenAnswer(inv -> Optional.of(((AlertEvent) inv.getArgument(0)).withId("6aba70011a25f8be7920e0d1")));
    }

    @Test
    @DisplayName("claims due events with a lease and delivers each with its current rule")
    void retries() {
        AlertRule rule = errorRule(List.of(ErrorKind.TURN_ERROR), DeliveryTarget.slack("C0123ABC"));
        AlertEvent due = event("e1", rule, AlertEvent.State.PENDING, pending(rule));
        when(events.claimDue(NOW, NOW.plus(Duration.ofMinutes(2)), AlertMaintenanceService.CLAIM_BATCH)).thenReturn(List.of(due));
        doReturn(Optional.of(rule)).when(rules).read(RULE_ID);

        AlertMaintenanceService.Result result = service.run();

        verify(delivery).deliver(due, rule);
        assertEquals(1, result.retried());
    }

    @Test
    @DisplayName("a digest goes out once the oldest held alert is older than the interval, and lists them all")
    void digestDue() {
        AlertRule rule = withThrottle(errorRule(List.of(ErrorKind.TURN_ERROR), DeliveryTarget.slack("C0123ABC")), null,
                AlertRule.DigestMode.HOURLY);
        when(rules.findEnabled()).thenReturn(List.of(rule));
        List<AlertEvent> held = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            AlertEvent e = event("h" + i, rule, AlertEvent.State.DIGEST_PENDING, List.of());
            held.add(new AlertEvent(e.id(), e.ruleId(), e.ruleName(), e.source(), e.kind(), e.agentId(), e.agentVersion(), CONVERSATION,
                    NOW.minus(Duration.ofMinutes(61 - i)), e.summary(), e.match(), List.of(), e.state(), null, null, i == 0 ? 2 : 0, null, null,
                    null, null, 0));
        }
        when(events.findDigestPending(RULE_ID, AlertMaintenanceService.DIGEST_BATCH)).thenReturn(held);

        assertEquals(1, service.run().digests());

        ArgumentCaptor<AlertEvent> digest = ArgumentCaptor.forClass(AlertEvent.class);
        verify(events).insert(digest.capture());
        assertEquals(AlertEvent.Kind.DIGEST, digest.getValue().kind());
        assertEquals(60, digest.getValue().digestCount());
        assertEquals(AlertEvent.MAX_DIGEST_ITEMS, digest.getValue().digestItems().size());
        assertTrue(digest.getValue().digestItems().get(0).contains("(+2 repeats)"));
        assertEquals("digest|" + RULE_ID + "|h0", digest.getValue().dedupeKey());
        assertEquals(AGENT, digest.getValue().agentId());
        verify(events).markDigested(held.stream().map(AlertEvent::id).toList());
        verify(delivery).deliver(any(), eq(rule));
    }

    @Test
    @DisplayName("held events of two agents go out as one digest per agent, each labelled with its own agent — not the rule's scope")
    void digestPerOriginatingAgent() {
        // The rule's scope was changed to AGENT after events of another agent were
        // held.
        AlertRule rule = withThrottle(errorRule(List.of(ErrorKind.TURN_ERROR), DeliveryTarget.slack("C0123ABC")), null,
                AlertRule.DigestMode.HOURLY);
        when(rules.findEnabled()).thenReturn(List.of(rule));
        List<AlertEvent> held = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            AlertEvent e = event("h" + i, rule, AlertEvent.State.DIGEST_PENDING, List.of());
            held.add(new AlertEvent(e.id(), e.ruleId(), e.ruleName(), e.source(), e.kind(), i % 2 == 0 ? "old-agent" : AGENT, e.agentVersion(),
                    CONVERSATION, NOW.minus(Duration.ofMinutes(90 - i)), e.summary(), e.match(), List.of(), e.state(), null, null, 0, null, null,
                    null, null, 0));
        }
        when(events.findDigestPending(RULE_ID, AlertMaintenanceService.DIGEST_BATCH)).thenReturn(held);

        assertEquals(2, service.run().digests());

        ArgumentCaptor<AlertEvent> digests = ArgumentCaptor.forClass(AlertEvent.class);
        verify(events, times(2)).insert(digests.capture());
        assertEquals(List.of("old-agent", AGENT), digests.getAllValues().stream().map(AlertEvent::agentId).toList());
        assertEquals(List.of(List.of("h0", "h2"), List.of("h1", "h3")),
                digests.getAllValues().stream().map(AlertEvent::digestEventIds).toList());
    }

    @Test
    @DisplayName("an alert of a watch the rule no longer lists, held after the change, is left out of the digest")
    void digestLeavesOutDroppedWatches() {
        AlertRule rule = withThrottle(
                new AlertRule(RULE_ID, "Watches", true, new AlertScope(false, List.of()), AlertSource.WATCH,
                        AlertCondition.watch(List.of("w2"), List.of(WatchAlertEvent.SOURCE_FAILING)),
                        List.of(DeliveryTarget.slack("C0123ABC")), null, null, "a", NOW, "a", NOW),
                null, AlertRule.DigestMode.HOURLY);
        when(rules.findEnabled()).thenReturn(List.of(rule));
        AlertEvent stale = heldWatchEvent("h0", "w1");
        AlertEvent current = heldWatchEvent("h1", "w2");
        when(events.findDigestPending(RULE_ID, AlertMaintenanceService.DIGEST_BATCH)).thenReturn(List.of(stale, current));

        assertEquals(1, service.run().digests());

        ArgumentCaptor<AlertEvent> digest = ArgumentCaptor.forClass(AlertEvent.class);
        verify(events).insert(digest.capture());
        assertEquals(List.of("h1"), digest.getValue().digestEventIds());
        verify(events).markDigested(List.of("h1"));
        ArgumentCaptor<AlertEvent> released = ArgumentCaptor.forClass(AlertEvent.class);
        verify(events).updateDelivery(released.capture(), eq(stale.version()));
        assertEquals("h0", released.getValue().id());
        assertEquals(AlertEvent.State.INBOX_ONLY, released.getValue().state());
    }

    @Test
    @DisplayName("an alert of an event the rule no longer reports is left out of the digest")
    void digestLeavesOutDroppedEvents() {
        AlertRule rule = withThrottle(
                new AlertRule(RULE_ID, "Watches", true, new AlertScope(false, List.of()), AlertSource.WATCH,
                        AlertCondition.watch(List.of("w1"), List.of(WatchAlertEvent.SOURCE_STOPPED)),
                        List.of(DeliveryTarget.slack("C0123ABC")), null, null, "a", NOW, "a", NOW),
                null, AlertRule.DigestMode.HOURLY);
        when(rules.findEnabled()).thenReturn(List.of(rule));
        AlertEvent stale = heldWatchEvent("h0", "w1");
        when(events.findDigestPending(RULE_ID, AlertMaintenanceService.DIGEST_BATCH)).thenReturn(List.of(stale));

        assertEquals(0, service.run().digests());

        ArgumentCaptor<AlertEvent> released = ArgumentCaptor.forClass(AlertEvent.class);
        verify(events).updateDelivery(released.capture(), eq(stale.version()));
        assertEquals(AlertEvent.State.INBOX_ONLY, released.getValue().state());
    }

    @Test
    @DisplayName("an alert held while the rule had another source is released, whichever way the source changed")
    void digestLeavesOutAnotherSource() {
        AlertRule watches = withThrottle(
                new AlertRule(RULE_ID, "Watches", true, new AlertScope(false, List.of()), AlertSource.WATCH,
                        AlertCondition.watch(List.of(), List.of(WatchAlertEvent.SOURCE_FAILING)),
                        List.of(DeliveryTarget.slack("C0123ABC")), null, null, "a", NOW, "a", NOW),
                null, AlertRule.DigestMode.HOURLY);
        AlertRule errors = withThrottle(errorRule(List.of(ErrorKind.TURN_ERROR)), null, AlertRule.DigestMode.HOURLY);
        for (AlertRule rule : List.of(watches, errors)) {
            AlertSource former = rule.source() == AlertSource.WATCH ? AlertSource.HEALTH : AlertSource.WATCH;
            AlertEvent stale = new AlertEvent("h0", RULE_ID, rule.name(), former, AlertEvent.Kind.ALERT, null, null, null,
                    NOW.minus(Duration.ofHours(2)), "stale", null, List.of(), AlertEvent.State.DIGEST_PENDING, null, "key-h0", 0, null, null,
                    null, null, 4);
            AlertEvent current = new AlertEvent("h1", RULE_ID, rule.name(), rule.source(), AlertEvent.Kind.ALERT, null, null, null,
                    NOW.minus(Duration.ofHours(2)), "current", null, List.of(), AlertEvent.State.DIGEST_PENDING, null, "key-h1", 0, null, null,
                    null, null, 4);
            clearInvocations(events);
            when(rules.findEnabled()).thenReturn(List.of(rule));
            when(events.findDigestPending(RULE_ID, AlertMaintenanceService.DIGEST_BATCH)).thenReturn(List.of(stale, current));

            service.run();

            ArgumentCaptor<AlertEvent> released = ArgumentCaptor.forClass(AlertEvent.class);
            verify(events).updateDelivery(released.capture(), eq(stale.version()));
            assertEquals("h0", released.getValue().id(), "under a " + rule.source() + " rule");
            verify(events).markDigested(List.of("h1"));
        }
    }

    private static AlertEvent heldWatchEvent(String id, String watchId) {
        return new AlertEvent(id, RULE_ID, "Watches", AlertSource.WATCH, AlertEvent.Kind.ALERT, null, null, null,
                NOW.minus(Duration.ofHours(2)), "Watches: " + watchId,
                AlertMatch.watch(List.of("failing"), watchId, WatchAlertEvent.SOURCE_FAILING, null, 1), List.of(),
                AlertEvent.State.DIGEST_PENDING, null, "key-" + id, 0, null, null, null, null, 4);
    }

    @Test
    @DisplayName("no digest before the interval has passed")
    void digestNotYet() {
        AlertRule rule = withThrottle(errorRule(List.of(ErrorKind.TURN_ERROR)), null, AlertRule.DigestMode.HOURLY);
        when(rules.findEnabled()).thenReturn(List.of(rule));
        AlertEvent e = event("h0", rule, AlertEvent.State.DIGEST_PENDING, List.of());
        AlertEvent recent = new AlertEvent(e.id(), e.ruleId(), e.ruleName(), e.source(), e.kind(), e.agentId(), e.agentVersion(), CONVERSATION,
                NOW.minus(Duration.ofMinutes(30)), e.summary(), e.match(), List.of(), e.state(), null, null, 0, null, null, null, null, 0);
        when(events.findDigestPending(RULE_ID, AlertMaintenanceService.DIGEST_BATCH)).thenReturn(List.of(recent));

        assertEquals(0, service.run().digests());
        verify(events, never()).insert(any());
    }

    private AlertRule disabled(AlertRule rule) {
        return new AlertRule(rule.id(), rule.name(), false, rule.scope(), rule.source(), rule.condition(), rule.delivery(), rule.throttle(),
                rule.digest(), rule.createdBy(), rule.createdAt(), rule.updatedBy(), rule.updatedAt());
    }

    @Test
    @DisplayName("events held for a deleted rule are released — a stale cache on another replica created them after the delete")
    void releasesEventsOfADeletedRule() {
        when(events.findDigestPendingRuleIds(null, AlertMaintenanceService.DIGEST_BATCH)).thenReturn(List.of(RULE_ID));
        doReturn(Optional.empty()).when(rules).read(RULE_ID);
        doReturn(3L).when(events).releaseDigestPending(RULE_ID);

        AlertMaintenanceService.Result result = service.run();

        assertEquals(3, result.released());
        assertFalse(result.isEmpty(), "a pass that released events is worth a fire log");
        verify(events).releaseDigestPending(RULE_ID);
    }

    @Test
    @DisplayName("events held for a disabled rule, or one whose digest is NONE, are released; an enabled digest rule keeps its held events")
    void releasesOnlyWhatNoLongerDigests() {
        AlertRule digesting = withThrottle(errorRule(List.of(ErrorKind.TURN_ERROR), DeliveryTarget.slack("C0123ABC")), null,
                AlertRule.DigestMode.HOURLY);
        AlertRule off = withThrottle(digesting, null, AlertRule.DigestMode.NONE);
        when(events.findDigestPendingRuleIds(null, AlertMaintenanceService.DIGEST_BATCH))
                .thenReturn(List.of("disabled-rule", "none-rule", "live-rule"));
        doReturn(Optional.of(disabled(digesting).withId("disabled-rule"))).when(rules).read("disabled-rule");
        doReturn(Optional.of(off.withId("none-rule"))).when(rules).read("none-rule");
        doReturn(Optional.of(digesting.withId("live-rule"))).when(rules).read("live-rule");
        doReturn(1L).when(events).releaseDigestPending(any());

        assertEquals(2, service.run().released());

        verify(events).releaseDigestPending("disabled-rule");
        verify(events).releaseDigestPending("none-rule");
        verify(events, never()).releaseDigestPending("live-rule");
    }

    @Test
    @DisplayName("a full page resumes after its last rule next pass, and a short page starts over")
    void theOrphanScanAdvancesAcrossPasses() {
        List<String> full = new ArrayList<>();
        for (int i = 0; i < AlertMaintenanceService.DIGEST_BATCH; i++) {
            full.add(String.format("rule-%04d", i));
        }
        when(events.findDigestPendingRuleIds(null, AlertMaintenanceService.DIGEST_BATCH)).thenReturn(full, List.of());
        String last = full.get(full.size() - 1);
        when(events.findDigestPendingRuleIds(last, AlertMaintenanceService.DIGEST_BATCH)).thenReturn(List.of("rule-zzzz"));

        service.run();
        service.run();
        service.run();

        verify(events).findDigestPendingRuleIds(last, AlertMaintenanceService.DIGEST_BATCH);
        // the third pass found the second one short and began at the start again
        verify(events, times(2)).findDigestPendingRuleIds(null, AlertMaintenanceService.DIGEST_BATCH);
    }

    @Test
    @DisplayName("a rule that cannot be read does not stop the reconciliation of the others")
    void reconciliationSurvivesOneFailingRule() {
        when(events.findDigestPendingRuleIds(null, AlertMaintenanceService.DIGEST_BATCH)).thenReturn(List.of("broken", "gone"));
        doThrow(new IllegalStateException("db down")).when(rules).read("broken");
        doReturn(Optional.empty()).when(rules).read("gone");
        doReturn(2L).when(events).releaseDigestPending("gone");

        assertEquals(2, service.run().released());
    }

    @Test
    @DisplayName("a rule disabled after the pass began sends no digest of what it held")
    void digestSkippedWhenTheRuleWasDisabledMeanwhile() {
        AlertRule rule = withThrottle(errorRule(List.of(ErrorKind.TURN_ERROR), DeliveryTarget.slack("C0123ABC")), null,
                AlertRule.DigestMode.HOURLY);
        AlertRule disabled = new AlertRule(rule.id(), rule.name(), false, rule.scope(), rule.source(), rule.condition(), rule.delivery(),
                rule.throttle(), rule.digest(), rule.createdBy(), rule.createdAt(), rule.updatedBy(), rule.updatedAt());
        // The pass lists the rule enabled; by the time it digests, the rule reads back
        // disabled.
        when(rules.findEnabled()).thenReturn(List.of(rule));
        doReturn(Optional.of(disabled)).when(rules).read(rule.id());
        AlertEvent held = event("h0", rule, AlertEvent.State.DIGEST_PENDING, List.of());
        when(events.findDigestPending(RULE_ID, AlertMaintenanceService.DIGEST_BATCH)).thenReturn(List.of(held));

        assertEquals(0, service.run().digests());
        verify(events, never()).insert(any());
        verify(delivery, never()).deliver(any(), any());
    }

    @Test
    @DisplayName("a digest whose held events were all released meanwhile is withdrawn, not delivered")
    void digestWithdrawnWhenNoHeldEventWasMarked() {
        AlertRule rule = withThrottle(errorRule(List.of(ErrorKind.TURN_ERROR), DeliveryTarget.slack("C0123ABC")), null,
                AlertRule.DigestMode.DAILY);
        AlertEvent h0 = event("h0", rule, AlertEvent.State.DIGEST_PENDING, List.of());
        doReturn(0L).when(events).markDigested(any()); // releaseDigestPending got there first

        assertFalse(service.sendDigest(rule, List.of(h0), NOW));
        verify(delivery, never()).deliver(any(), any());
        verify(events).updateDelivery(any(), anyLong());
    }

    @Test
    @DisplayName("a digest another runner already sent (its dedupe key exists) marks and sends nothing")
    void digestRace() {
        AlertRule rule = withThrottle(errorRule(List.of(ErrorKind.TURN_ERROR), DeliveryTarget.slack("C0123ABC")), null,
                AlertRule.DigestMode.DAILY);
        doReturn(Optional.empty()).when(events).insert(any());
        AlertEvent h0 = event("h0", rule, AlertEvent.State.DIGEST_PENDING, List.of());
        AlertEvent h1 = event("h1", rule, AlertEvent.State.DIGEST_PENDING, List.of());
        // The digest another runner wrote covers h0 only; h1 was held after it.
        doReturn(Optional.of(digestCovering("h0"))).when(events).findByDedupeKey("digest|" + RULE_ID + "|h0");
        assertFalse(service.sendDigest(rule, List.of(h0, h1), NOW));
        verify(events).markDigested(List.of("h0"));
        verify(events, never()).markDigested(List.of("h0", "h1"));
        verify(delivery, never()).deliver(any(), any());
    }

    private static AlertEvent digestCovering(String... ids) {
        return new AlertEvent("d1", RULE_ID, "x", AlertSource.CONVERSATION_ERROR, AlertEvent.Kind.DIGEST, AGENT, null, null, NOW, "s", null,
                List.of(), AlertEvent.State.INBOX_ONLY, null, "digest|" + RULE_ID + "|" + ids[0], 0, ids.length, List.of(), null, null, 0, null,
                List.of(ids));
    }

    @Test
    @DisplayName("the digest records the events it covers")
    void digestRecordsCoveredIds() {
        AlertRule rule = withThrottle(errorRule(List.of(ErrorKind.TURN_ERROR)), null, AlertRule.DigestMode.DAILY);
        doReturn(Optional.of(digestCovering("h0", "h1"))).when(events).insert(any());
        service.sendDigest(rule, List.of(event("h0", rule, AlertEvent.State.DIGEST_PENDING, List.of()),
                event("h1", rule, AlertEvent.State.DIGEST_PENDING, List.of())), NOW);
        ArgumentCaptor<AlertEvent> inserted = ArgumentCaptor.forClass(AlertEvent.class);
        verify(events).insert(inserted.capture());
        assertEquals(List.of("h0", "h1"), inserted.getValue().digestEventIds());
    }

    @Test
    @DisplayName("a crash between the digest insert and the mark heals on the next pass: the held events are marked, nothing is resent")
    void digestCrashBetweenInsertAndMark() {
        AlertRule rule = withThrottle(errorRule(List.of(ErrorKind.TURN_ERROR), DeliveryTarget.slack("C0123ABC")), null,
                AlertRule.DigestMode.DAILY);
        AlertEvent h0 = event("h0", rule, AlertEvent.State.DIGEST_PENDING, List.of());
        AlertEvent h1 = event("h1", rule, AlertEvent.State.DIGEST_PENDING, List.of());
        // First pass: the insert succeeds, then the mark fails (the node dies there).
        doReturn(Optional.of(h0.withId("d1"))).when(events).insert(any());
        doThrow(new IllegalStateException("connection lost")).when(events).markDigested(any());
        assertThrows(IllegalStateException.class, () -> service.sendDigest(rule, List.of(h0, h1), NOW));
        verify(delivery, never()).deliver(any(), any());

        // Next pass: h2 was held meanwhile; the digest's dedupe key is taken. Only what
        // the written digest covers is marked — h2 waits for the next digest.
        AlertEvent h2 = event("h2", rule, AlertEvent.State.DIGEST_PENDING, List.of());
        doReturn(Optional.empty()).when(events).insert(any());
        doReturn(Optional.of(digestCovering("h0", "h1"))).when(events).findByDedupeKey("digest|" + RULE_ID + "|h0");
        doReturn(2L).when(events).markDigested(any());
        assertFalse(service.sendDigest(rule, List.of(h0, h1, h2), NOW.plusSeconds(60)));
        verify(events, times(2)).markDigested(List.of("h0", "h1"));
        verify(events, never()).markDigested(List.of("h0", "h1", "h2"));
        verify(delivery, never()).deliver(any(), any());
    }

    @Test
    @DisplayName("events past the retention are deleted; an idle pass reports empty")
    void retention() {
        when(events.deleteFiredBefore(NOW.minus(Duration.ofDays(90)))).thenReturn(0L);
        assertTrue(service.run().isEmpty());
        verify(events).deleteFiredBefore(Instant.parse("2026-07-26T12:00:00Z"));
    }
}
