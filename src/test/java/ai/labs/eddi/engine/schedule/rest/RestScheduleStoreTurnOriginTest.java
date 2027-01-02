/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.schedule.rest;

import ai.labs.eddi.engine.runtime.internal.ScheduleFireExecutor;
import ai.labs.eddi.engine.runtime.internal.SchedulePollerService;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnOriginTestSupport;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The schedule routes of the email escalation guard (email plan v3 §5.3): a
 * tainted turn that creates, changes, fires or retries a schedule through
 * EDDI's own API — an httpcall to {@code /schedulestore/schedules}, MCP
 * {@code create_schedule}, {@code fire_schedule_now} or
 * {@code retry_failed_schedule} — leaves a schedule that fires tainted, never
 * an untainted one; and nothing a request says takes a stored taint away.
 */
@DisplayName("RestScheduleStore — the email origin taint on the schedules a tainted turn touches")
class RestScheduleStoreTurnOriginTest {

    private IScheduleStore scheduleStore;
    private ScheduleFireExecutor fireExecutor;
    private SchedulePollerService pollerService;
    private RestScheduleStore rest;

    @BeforeEach
    void setUp() throws Exception {
        scheduleStore = mock(IScheduleStore.class);
        fireExecutor = mock(ScheduleFireExecutor.class);
        pollerService = mock(SchedulePollerService.class);
        SecurityIdentity identity = mock(SecurityIdentity.class);
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        when(pollerService.claimForManualFire(any())).thenReturn(true);
        ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
        lenient().when(guard.seesEverything()).thenReturn(true);
        lenient().when(guard.hasAccess(any(), any())).thenReturn(true);

        rest = new RestScheduleStore();
        set("scheduleStore", scheduleStore);
        set("fireExecutor", fireExecutor);
        set("pollerService", pollerService);
        set("identity", identity);
        set("ownershipValidator", new OwnershipValidator(true));
        set("resourceAccessGuard", guard);
        set("defaultTimeZone", "UTC");
        set("minIntervalSeconds", 60L);
    }

    @Test
    @DisplayName("a schedule created for a tainted request is stored tainted, next to its own metadata")
    void createFromTaintedRequestIsTainted() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("s1");
        ScheduleConfiguration body = schedule("ignored");
        body.setMetadata(new HashMap<>(Map.of("note", "kept")));

        Response response;
        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            response = rest.createSchedule(body);
        }

        assertEquals(201, response.getStatus());
        ArgumentCaptor<ScheduleConfiguration> stored = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createSchedule(stored.capture());
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(stored.getValue().getMetadata()));
        assertEquals("kept", stored.getValue().getMetadata().get("note"));
    }

    @Test
    @DisplayName("a schedule created for an untainted request carries no taint")
    void createFromUntaintedRequestIsNotTainted() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("s1");

        rest.createSchedule(schedule("ignored"));

        ArgumentCaptor<ScheduleConfiguration> stored = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createSchedule(stored.capture());
        assertNull(TurnOrigin.fromMetadata(stored.getValue().getMetadata()));
    }

    @Test
    @DisplayName("an edit from a tainted request taints the schedule — rewriting its message would otherwise be an untainted start")
    void updateFromTaintedRequestTaints() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL);
                var approval = TurnOriginTestSupport.inboundApproved(true)) {
            assertEquals(200, rest.updateSchedule("s1", schedule("s1")).getStatus());
        }

        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(updated("s1").getMetadata()));
    }

    @Test
    @DisplayName("an untainted edit whose body sends metadata without the taint keeps the stored taint: it is sticky")
    void updateKeepsStoredTaint() throws Exception {
        ScheduleConfiguration stored = schedule("s1");
        stored.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL)));
        when(scheduleStore.readSchedule("s1")).thenReturn(stored);
        // A body that names metadata replaces it (an absent one is carried over), so
        // this is the edit that would drop the taint.
        ScheduleConfiguration body = schedule("s1");
        body.setMetadata(new HashMap<>(Map.of("note", "rewritten")));

        assertEquals(200, rest.updateSchedule("s1", body).getStatus());

        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(updated("s1").getMetadata()));
        assertEquals("rewritten", updated("s1").getMetadata().get("note"));
    }

    @Test
    @DisplayName("an edit keeps the email gate a check-back carries, and its body cannot set one")
    void updateKeepsStoredEmailGate() throws Exception {
        Map<String, Object> gate = Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup"));
        ScheduleConfiguration stored = schedule("s1");
        stored.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, gate)));
        when(scheduleStore.readSchedule("s1")).thenReturn(stored);
        ScheduleConfiguration body = schedule("s1");
        body.setMetadata(new HashMap<>(Map.of("note", "rewritten", EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "none"))));

        assertEquals(200, rest.updateSchedule("s1", body).getStatus());

        assertEquals(gate, updated("s1").getMetadata().get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
        assertEquals("rewritten", updated("s1").getMetadata().get("note"));
    }

    @Test
    @DisplayName("a body cannot add an email gate to a schedule that has none")
    void updateDropsABodyGate() throws Exception {
        ScheduleConfiguration stored = schedule("s1");
        stored.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL)));
        when(scheduleStore.readSchedule("s1")).thenReturn(stored);
        ScheduleConfiguration body = schedule("s1");
        body.setMetadata(new HashMap<>(Map.of(EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "none"))));

        assertEquals(200, rest.updateSchedule("s1", body).getStatus());

        assertNull(updated("s1").getMetadata().get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
    }

    @Test
    @DisplayName("a schedule created for a tainted request carries the fail-closed email gate: its fires cannot run ungated")
    void createFromTaintedRequestIsGatedFailClosed() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("s1");

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            rest.createSchedule(schedule("ignored"));
        }

        assertEquals(Map.of("policy", "actions", "readOnlyTools", List.of()), created().getMetadata().get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
    }

    @Test
    @DisplayName("a tainted create cannot name its own gate: a body's 'none' is replaced by the fail-closed gate")
    void createFromTaintedRequestCannotForgeTheGate() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("s1");
        ScheduleConfiguration body = schedule("ignored");
        body.setMetadata(new HashMap<>(Map.of(EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "none"))));

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            rest.createSchedule(body);
        }

        assertEquals(Map.of("policy", "actions", "readOnlyTools", List.of()), created().getMetadata().get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
    }

    @Test
    @DisplayName("a body that says it is tainted (an imported archive) is gated too, whatever gate it names")
    void createWithATaintedBodyIsGated() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("s1");
        ScheduleConfiguration body = schedule("ignored");
        body.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY,
                Map.of("policy", "everyTurn", "readOnlyTools", List.of("*")))));

        rest.createSchedule(body);

        assertEquals(Map.of("policy", "actions", "readOnlyTools", List.of()), created().getMetadata().get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
    }

    @Test
    @DisplayName("an untainted create drops a gate its body names, and stores none")
    void createFromUntaintedRequestDropsABodyGate() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("s1");
        ScheduleConfiguration body = schedule("ignored");
        body.setMetadata(new HashMap<>(Map.of("note", "kept", EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "everyTurn"))));

        rest.createSchedule(body);

        assertNull(created().getMetadata().get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
        assertEquals("kept", created().getMetadata().get("note"));
    }

    @Test
    @DisplayName("an edit from a tainted request gates a schedule that had no gate")
    void updateFromTaintedRequestGatesAnUngatedSchedule() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL);
                var approval = TurnOriginTestSupport.inboundApproved(true)) {
            assertEquals(200, rest.updateSchedule("s1", schedule("s1")).getStatus());
        }

        assertEquals(Map.of("policy", "actions", "readOnlyTools", List.of()),
                updated("s1").getMetadata().get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
    }

    @Test
    @DisplayName("an edit from a tainted request gates a schedule whose stored gate is 'none'")
    void updateFromTaintedRequestGatesANoneGate() throws Exception {
        ScheduleConfiguration stored = schedule("s1");
        stored.setMetadata(
                new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "none"))));
        when(scheduleStore.readSchedule("s1")).thenReturn(stored);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL);
                var approval = TurnOriginTestSupport.inboundApproved(true)) {
            assertEquals(200, rest.updateSchedule("s1", schedule("s1")).getStatus());
        }

        assertEquals(Map.of("policy", "actions", "readOnlyTools", List.of()),
                updated("s1").getMetadata().get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
    }

    @Test
    @DisplayName("an untainted edit whose body brings a taint the stored row lacked (an import over an existing id) is gated like a create")
    void updateWithANewlyTaintedBodyIsGated() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));
        ScheduleConfiguration body = schedule("s1");
        body.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY,
                Map.of("policy", "none"))));

        assertEquals(200, rest.updateSchedule("s1", body).getStatus());

        assertEquals(Map.of("policy", "actions", "readOnlyTools", List.of()),
                updated("s1").getMetadata().get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
    }

    @Test
    @DisplayName("an edit from a tainted request keeps a stored armed gate as it is")
    void updateFromTaintedRequestKeepsAnArmedGate() throws Exception {
        Map<String, Object> gate = Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup"));
        ScheduleConfiguration stored = schedule("s1");
        stored.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, gate)));
        when(scheduleStore.readSchedule("s1")).thenReturn(stored);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL);
                var approval = TurnOriginTestSupport.inboundApproved(true)) {
            assertEquals(200, rest.updateSchedule("s1", schedule("s1")).getStatus());
        }

        assertEquals(gate, updated("s1").getMetadata().get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
    }

    @Test
    @DisplayName("a manual fire for a tainted request runs tainted, on the thread the fire runs on")
    void fireNowFromTaintedRequestRunsTainted() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));
        var duringFire = new AtomicReference<String>("not fired");
        when(fireExecutor.fire(any(), any(), anyInt())).thenAnswer(inv -> {
            duringFire.set(TurnOrigin.current());
            return new ScheduleFireLog("log-1", "s1", "fire-1", null, Instant.now(), Instant.now(), FireStatus.COMPLETED.name(), "n1",
                    "conv-1", null, 1, 0.0);
        });

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEquals(200, rest.fireNow("s1").getStatus());
        }

        assertEquals(TurnOrigin.EMAIL, duringFire.get());
    }

    @Test
    @DisplayName("a manual fire for an untainted request runs untainted")
    void fireNowFromUntaintedRequestRunsUntainted() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));
        var duringFire = new AtomicReference<String>("not fired");
        when(fireExecutor.fire(any(), any(), anyInt())).thenAnswer(inv -> {
            duringFire.set(TurnOrigin.current());
            return null;
        });

        rest.fireNow("s1");

        assertNull(duringFire.get());
    }

    @Test
    @DisplayName("a dead-letter retry for a tainted request taints the schedule before the poller may fire it")
    void retryFromTaintedRequestTaintsFirst() throws Exception {
        ScheduleConfiguration dead = schedule("s1");
        dead.setFireStatus(FireStatus.DEAD_LETTERED);
        when(scheduleStore.readSchedule("s1")).thenReturn(dead);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEquals(200, rest.retryDeadLetter("s1").getStatus());
        }

        // The origin alone: writing the copy read back would revert a concurrent edit.
        InOrder order = inOrder(scheduleStore);
        order.verify(scheduleStore).setTurnOrigin("s1", TurnOrigin.EMAIL);
        order.verify(scheduleStore).requeueDeadLetter("s1");
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    @Test
    @DisplayName("a tainted retry of a schedule that is not dead-lettered is refused and leaves its taint untouched")
    void refusedTaintedRetryDoesNotTaint() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertThrows(NotFoundException.class, () -> rest.retryDeadLetter("s1"));
        }

        verify(scheduleStore, never()).setTurnOrigin(any(), any());
        verify(scheduleStore, never()).requeueDeadLetter(any());
    }

    @Test
    @DisplayName("a manual fire for a tainted request taints the stored schedule once claimed and before firing, so a recovered retry of the occurrence runs tainted too")
    void fireNowFromTaintedRequestTaintsTheScheduleFirst() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            rest.fireNow("s1");
        }

        InOrder order = inOrder(scheduleStore, pollerService, fireExecutor);
        order.verify(pollerService).claimForManualFire(any());
        order.verify(scheduleStore).setTurnOrigin("s1", TurnOrigin.EMAIL);
        order.verify(fireExecutor).fire(any(), any(), anyInt());
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    @Test
    @DisplayName("a tainted manual fire whose claim is refused leaves the taint untouched")
    void refusedTaintedFireDoesNotTaint() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));
        when(pollerService.claimForManualFire(any())).thenReturn(false);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEquals(409, rest.fireNow("s1").getStatus());
        }

        verify(scheduleStore, never()).setTurnOrigin(any(), any());
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    @Test
    @DisplayName("a tainted enable refused by the schedule cap leaves the taint untouched")
    void refusedTaintedEnableDoesNotTaint() throws Exception {
        ScheduleConfiguration disabled = schedule("s1");
        disabled.setEnabled(false);
        disabled.setCreatedBy("someone");
        when(scheduleStore.readSchedule("s1")).thenReturn(disabled);
        when(scheduleStore.countEnabledSchedulesCreatedBy(null)).thenReturn(5);
        set("maxSchedulesTotal", 1);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertNotEquals(200, rest.enableSchedule("s1").getStatus());
        }

        verify(scheduleStore, never()).setTurnOrigin(any(), any());
        verify(scheduleStore, never()).enableIfTimingUnchanged(any(), any(), any(), any());
    }

    @Test
    @DisplayName("an untainted retry writes nothing but the requeue")
    void retryFromUntaintedRequestOnlyRequeues() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));

        assertEquals(200, rest.retryDeadLetter("s1").getStatus());

        verify(scheduleStore, never()).updateSchedule(any(), any());
        verify(scheduleStore, never()).setTurnOrigin(any(), any());
        verify(scheduleStore).requeueDeadLetter("s1");
    }

    @Test
    @DisplayName("an enable for a tainted request carries the taint into the conditional write itself")
    void enableFromTaintedRequestTaintsInTheSameWrite() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));
        when(scheduleStore.enableIfTimingUnchanged(eq("s1"), any(), any(), any())).thenReturn(true);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEquals(200, rest.enableSchedule("s1").getStatus());
        }

        // One write enables and taints; no separate stamp, before or after it.
        verify(scheduleStore).enableIfTimingUnchanged(eq("s1"), any(), any(), eq(TurnOrigin.EMAIL));
        verify(scheduleStore, never()).setTurnOrigin(any(), any());
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    @Test
    @DisplayName("a tainted enable that ends in a 409 writes nothing and stamps nothing")
    void conflictingTaintedEnableDoesNotTaint() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));
        when(scheduleStore.enableIfTimingUnchanged(eq("s1"), any(), any(), any())).thenReturn(false);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEquals(409, rest.enableSchedule("s1").getStatus());
        }

        // The conditional write was offered with the taint, missed, and nothing else
        // wrote it: the stored origin is unchanged.
        verify(scheduleStore, times(3)).enableIfTimingUnchanged(eq("s1"), any(), any(), eq(TurnOrigin.EMAIL));
        verify(scheduleStore, never()).setTurnOrigin(any(), any());
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    @Test
    @DisplayName("an untainted enable, and any disable, write nothing but the switch")
    void untaintedEnableOnlySwitches() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(schedule("s1"));

        when(scheduleStore.enableIfTimingUnchanged(eq("s1"), any(), any(), any())).thenReturn(true);

        assertEquals(200, rest.enableSchedule("s1").getStatus());
        // A mail's turn may disable only a schedule a mail booked.
        ScheduleConfiguration booked = schedule("s1");
        booked.setMetadata(TurnOrigin.stampBooked(booked.getMetadata(), TurnOrigin.EMAIL));
        when(scheduleStore.readSchedule("s1")).thenReturn(booked);
        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEquals(200, rest.disableSchedule("s1").getStatus());
        }

        verify(scheduleStore, never()).updateSchedule(any(), any());
        verify(scheduleStore, never()).setTurnOrigin(any(), any());
        verify(scheduleStore).enableIfTimingUnchanged(eq("s1"), any(), any(), isNull());
        verify(scheduleStore).setScheduleEnabled(eq("s1"), eq(false), any());
    }

    @Test
    @DisplayName("a dead-letter dismissal for a tainted request carries the taint into the conditional write itself")
    void dismissFromTaintedRequestTaintsInTheSameWrite() throws Exception {
        ScheduleConfiguration dead = schedule("s1");
        dead.setFireStatus(FireStatus.DEAD_LETTERED);
        when(scheduleStore.readSchedule("s1")).thenReturn(dead);
        when(scheduleStore.dismissDeadLetterIfTimingUnchanged(eq("s1"), any(), any(), any())).thenReturn(true);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEquals(200, rest.dismissDeadLetter("s1").getStatus());
        }

        verify(scheduleStore).dismissDeadLetterIfTimingUnchanged(eq("s1"), any(), any(), eq(TurnOrigin.EMAIL));
        verify(scheduleStore, never()).setTurnOrigin(any(), any());
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    @Test
    @DisplayName("a tainted dismissal that ends in a 409 writes nothing and stamps nothing")
    void conflictingTaintedDismissalDoesNotTaint() throws Exception {
        ScheduleConfiguration dead = schedule("s1");
        dead.setFireStatus(FireStatus.DEAD_LETTERED);
        when(scheduleStore.readSchedule("s1")).thenReturn(dead);
        when(scheduleStore.dismissDeadLetterIfTimingUnchanged(eq("s1"), any(), any(), any())).thenReturn(false);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEquals(409, rest.dismissDeadLetter("s1").getStatus());
        }

        verify(scheduleStore, times(3)).dismissDeadLetterIfTimingUnchanged(eq("s1"), any(), any(), eq(TurnOrigin.EMAIL));
        verify(scheduleStore, never()).setTurnOrigin(any(), any());
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    private ScheduleConfiguration created() throws Exception {
        ArgumentCaptor<ScheduleConfiguration> captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createSchedule(captor.capture());
        return captor.getValue();
    }

    private ScheduleConfiguration updated(String id) throws Exception {
        ArgumentCaptor<ScheduleConfiguration> captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq(id), captor.capture());
        return captor.getValue();
    }

    private static ScheduleConfiguration schedule(String id) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName("Check-in");
        s.setTriggerType(TriggerType.CRON);
        s.setAgentId("agent-1");
        s.setCronExpression("0 9 * * *");
        s.setMessage("Hello");
        s.setTimeZone("UTC");
        s.setFireStatus(FireStatus.PENDING);
        return s;
    }

    private void set(String name, Object value) throws Exception {
        Field field = RestScheduleStore.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(rest, value);
    }
}
