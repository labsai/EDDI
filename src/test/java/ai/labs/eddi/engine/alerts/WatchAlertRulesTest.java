/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.alerts;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.engine.alerts.model.AlertCondition;
import ai.labs.eddi.engine.alerts.model.AlertEvent;
import ai.labs.eddi.engine.alerts.model.AlertRule;
import ai.labs.eddi.engine.alerts.model.AlertScope;
import ai.labs.eddi.engine.alerts.model.AlertSource;
import ai.labs.eddi.engine.alerts.model.DeliveryTarget;
import ai.labs.eddi.engine.alerts.model.ErrorKind;
import ai.labs.eddi.engine.alerts.model.WatchAlertEvent;
import ai.labs.eddi.engine.alerts.rest.AlertAccess;
import ai.labs.eddi.engine.alerts.rest.RestAlertRules;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.watch.WatchIntegrationDirectory;
import ai.labs.eddi.integrations.watch.WatchIntegrationDirectory.WatchIntegration;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static ai.labs.eddi.engine.alerts.AlertTestData.NOW;
import static ai.labs.eddi.engine.alerts.AlertTestData.RULE_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("WATCH alert rules")
class WatchAlertRulesTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 29);

    private final ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
    private final ChannelTargetRouter router = mock(ChannelTargetRouter.class);
    private final WatchIntegrationDirectory watches = mock(WatchIntegrationDirectory.class);
    private final IAlertRuleStore ruleStore = mock(IAlertRuleStore.class);
    private AlertAccess access;
    private RestAlertRules rest;

    @BeforeEach
    void setUp() throws Exception {
        access = new AlertAccess(guard, mock(ConversationAccessGuard.class), router);
        Field field = AlertAccess.class.getDeclaredField("watches");
        field.setAccessible(true);
        field.set(access, watches);
        rest = new RestAlertRules(ruleStore, mock(IAlertEventStore.class), mock(AlertRuleCache.class), access, mock(AlertSenders.class),
                mock(AlertMaintenanceSchedule.class), AlertSettings.defaults());
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setName("Wire");
        var target = new ChannelTarget();
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId("desk-agent");
        configuration.setTargets(List.of(target));
        when(watches.find("w1")).thenReturn(Optional.of(new WatchIntegration("w1", configuration)));
        when(watches.find("gone")).thenReturn(Optional.empty());
        when(ruleStore.create(any())).thenAnswer(inv -> ((AlertRule) inv.getArgument(0)).withId(RULE_ID));
    }

    private static AlertRule rule(AlertScope scope, AlertCondition condition, DeliveryTarget... delivery) {
        return new AlertRule(RULE_ID, "Watches", true, scope, AlertSource.WATCH, condition, List.of(delivery), null, null, "a", NOW, "a", NOW);
    }

    private static AlertRule watchRule(List<String> ids, DeliveryTarget... delivery) {
        return rule(new AlertScope(false, List.of()), AlertCondition.watch(ids, List.of(WatchAlertEvent.SOURCE_FAILING)), delivery);
    }

    private void admin() {
        when(guard.isAdmin()).thenReturn(true);
        when(guard.seesEverything()).thenReturn(true);
    }

    private static int status(Runnable call) {
        return assertThrows(WebApplicationException.class, call::run).getResponse().getStatus();
    }

    @Test
    void validationRefusesAnAgentScopeAndBadWatchFields() {
        var events = List.of(WatchAlertEvent.ITEMS_FAILED);
        assertTrue(AlertRuleValidator.validate(rule(null, AlertCondition.watch(null, events))).isEmpty());
        assertTrue(AlertRuleValidator.validate(rule(AlertScope.agent("x"), AlertCondition.watch(null, events))).toString()
                .contains("no agent scope"));
        assertTrue(AlertRuleValidator.validate(rule(null, AlertCondition.watch(List.of("w1", "w1"), List.of()))).toString()
                .contains("watchEvents"));
        assertTrue(AlertRuleValidator.validate(rule(null, AlertCondition.watch(List.of(" "), events))).toString().contains("watchIds"));
        var errorRule = new AlertRule(RULE_ID, "e", true, AlertScope.agent("x"), AlertSource.CONVERSATION_ERROR,
                new AlertCondition(null, null, null, List.of(ErrorKind.TURN_ERROR), null, null, null, null, null, null, List.of("w1"), null),
                List.of(), null, null, "a", NOW, "a", NOW);
        assertTrue(AlertRuleValidator.validate(errorRule).toString().contains("belong to WATCH rules"));
    }

    @Test
    void anEditorNeedsViewOnEveryListedWatchAndCannotWatchAll() {
        when(guard.hasAccess("w1", AccessLevel.VIEW)).thenReturn(true);

        rest.createRule(watchRule(List.of("w1")));

        assertEquals(403, status(() -> rest.createRule(watchRule(List.of()))));
        assertEquals(403, status(() -> rest.createRule(watchRule(List.of("w1", "theirs")))));
        assertEquals(403, status(() -> rest.createRule(watchRule(List.of("w1"),
                DeliveryTarget.webhook("https://hooks.example.com/x", "${vault:hook}")))));
    }

    @Test
    void anUnknownWatchIsRefusedAndAScopeLeftOutIsStoredEmpty() {
        admin();

        assertEquals(400, status(() -> rest.createRule(watchRule(List.of("gone")))));
        rest.createRule(rule(null, AlertCondition.watch(List.of("w1"), List.of(WatchAlertEvent.ITEMS_FAILED))));

        var stored = ArgumentCaptor.forClass(AlertRule.class);
        verify(ruleStore).create(stored.capture());
        assertEquals(new AlertScope(false, List.of()), stored.getValue().scope());
    }

    @Test
    void anEditorMayPostOnlyToAChannelServingAnAgentOfTheWatch() {
        when(guard.hasAccess("w1", AccessLevel.VIEW)).thenReturn(true);
        when(guard.hasAccess("desk-agent", AccessLevel.EDIT)).thenReturn(true);
        when(router.channelTargetsAgent("slack", "C0123ABC", "desk-agent")).thenReturn(true);

        rest.createRule(watchRule(List.of("w1"), DeliveryTarget.slack("C0123ABC")));

        assertEquals(403, status(() -> rest.createRule(watchRule(List.of("w1"), DeliveryTarget.slack("C9999XYZ")))));
    }

    @Test
    void anEditorReadsOnlyEventsOfAWatchTheyMayView() {
        var event = event("w1");
        assertThrows(WebApplicationException.class, () -> access.requireEvent(event));
        when(guard.hasAccess("w1", AccessLevel.VIEW)).thenReturn(true);
        access.requireEvent(event);
    }

    private AlertEvent event(String watchId) {
        AlertRule rule = watchRule(List.of(watchId));
        var store = mock(IAlertEventStore.class);
        when(store.insert(any())).thenAnswer(inv -> Optional.of(((AlertEvent) inv.getArgument(0)).withId("6aba70011a25f8be7920e001")));
        when(store.updateDelivery(any(), anyLong())).thenAnswer(inv -> Optional.of(inv.getArgument(0)));
        engine(store, rule).evaluateWatch(new WatchOccurrence(watchId, "Wire", WatchAlertEvent.SOURCE_FAILING, "src", "Council", 3, DAY));
        var inserted = ArgumentCaptor.forClass(AlertEvent.class);
        verify(store).insert(inserted.capture());
        return inserted.getValue();
    }

    private static AlertEngine engine(IAlertEventStore store, AlertRule... rules) {
        var cache = mock(AlertRuleCache.class);
        when(cache.watchRules()).thenReturn(List.of(rules));
        return new AlertEngine(cache, store, mock(AlertDeliveryService.class), AlertSettings.defaults(),
                new AlertMetrics(new SimpleMeterRegistry()), null, null, null, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    @DisplayName("an occurrence is named from the watch's own words and keyed by watch, event, source and day")
    void theEvent() {
        AlertEvent event = event("w1");

        assertEquals("Watches: watch \"Wire\": source \"Council\" failed 3 times in a row", event.summary());
        assertNull(event.agentId());
        assertNull(event.conversationId());
        assertEquals("w1", event.match().watchId());
        assertEquals(3, event.match().count());
        assertTrue(event.dedupeKey().contains("watch:w1:SOURCE_FAILING:src@2026-12-29"), event.dedupeKey());
    }

    @Test
    void onlyRulesAskingForThatWatchAndEventFire() {
        var store = mock(IAlertEventStore.class);
        var engine = engine(store, watchRule(List.of("w1")));
        when(store.insert(any())).thenReturn(Optional.empty());

        engine.evaluateWatch(new WatchOccurrence("other", "x", WatchAlertEvent.SOURCE_FAILING, null, null, 1, DAY));
        engine.evaluateWatch(new WatchOccurrence("w1", "x", WatchAlertEvent.ITEMS_FAILED, null, null, 1, DAY));
        verify(store, never()).insert(any());

        engine(store, watchRule(List.of())).evaluateWatch(new WatchOccurrence("other", "x", WatchAlertEvent.SOURCE_FAILING, null, null, 1, DAY));
        verify(store, times(1)).insert(any());
    }

    @Test
    @DisplayName("events held for a digest are released when the rule stops listing their watch")
    void deselectingAWatchReleasesTheHeldEvents() {
        admin();
        var events = mock(IAlertEventStore.class);
        var rules = new RestAlertRules(ruleStore, events, mock(AlertRuleCache.class), access, mock(AlertSenders.class),
                mock(AlertMaintenanceSchedule.class), AlertSettings.defaults());
        var listed = watches.find("w1");
        when(watches.find("w2")).thenReturn(listed);
        AlertRule current = digest(List.of("w1", "w2"));
        when(ruleStore.read(RULE_ID)).thenReturn(Optional.of(current));
        when(ruleStore.update(any(), anyInt())).thenAnswer(a -> Optional.of(a.getArgument(0)));

        rules.updateRule(RULE_ID, digest(List.of("w1", "w2")));
        verify(events, never()).releaseDigestPending(RULE_ID);

        rules.updateRule(RULE_ID, digest(List.of("w1")));
        verify(events).releaseDigestPending(RULE_ID);
    }

    @Test
    @DisplayName("a rule whose watch was deleted can still be switched off, but gains no unknown one")
    void disablingAfterTheWatchIsDeleted() {
        admin();
        AlertRule current = watchRule(List.of("gone"));
        when(ruleStore.read(RULE_ID)).thenReturn(Optional.of(current));
        when(ruleStore.update(any(), anyInt())).thenAnswer(a -> Optional.of(a.getArgument(0)));

        rest.updateRule(RULE_ID, disabled(current));

        verify(ruleStore).update(any(), anyInt());
        assertEquals(400, status(() -> rest.updateRule(RULE_ID, current)));
        assertEquals(400, status(() -> rest.updateRule(RULE_ID, disabled(watchRule(List.of("gone", "never"))))));
    }

    private static AlertRule disabled(AlertRule rule) {
        return new AlertRule(rule.id(), rule.name(), false, rule.scope(), rule.source(), rule.condition(), rule.delivery(), rule.throttle(),
                rule.digest(), rule.createdBy(), rule.createdAt(), rule.updatedBy(), rule.updatedAt());
    }

    private static AlertRule digest(List<String> ids) {
        return AlertTestData.withThrottle(watchRule(ids, DeliveryTarget.webhook("https://hooks.example.com/x", "${vault:hook}")), null,
                AlertRule.DigestMode.DAILY);
    }
}
