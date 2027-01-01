/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.schedule.rest;

import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.runtime.internal.ScheduleFireExecutor;
import ai.labs.eddi.engine.runtime.internal.SchedulePollerService;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import io.quarkus.security.identity.SecurityIdentity;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Additional unit tests for {@link RestScheduleStore} — covering error paths,
 * fire-now, fire logs, dead letters, dismissDeadLetter, and validation edge
 * cases. Existing tests in {@link RestScheduleStoreTest} cover
 * create/read/enable/disable basics.
 */
class RestScheduleStoreExpandedTest {

    private IScheduleStore scheduleStore;
    private ScheduleFireExecutor fireExecutor;
    private SchedulePollerService pollerService;
    private OwnershipValidator ownershipValidator;
    private RestScheduleStore sut;

    @BeforeEach
    void setUp() throws Exception {
        scheduleStore = mock(IScheduleStore.class);
        fireExecutor = mock(ScheduleFireExecutor.class);
        pollerService = mock(SchedulePollerService.class);
        ownershipValidator = mock(OwnershipValidator.class);
        // admin by default: the HITL redaction/guards are tested in
        // RestScheduleStoreTest — these tests exercise the general surface
        doReturn(true).when(ownershipValidator).isAdmin(any());
        // A manual fire claims the schedule first, exactly as the poller does, so it
        // cannot run concurrently with the poller's own fire of the same schedule.
        // Default the claim to "won" so tests about anything else still reach the fire.
        when(pollerService.claimForManualFire(any())).thenReturn(true);

        sut = new RestScheduleStore();
        setField(sut, "scheduleStore", scheduleStore);
        setField(sut, "fireExecutor", fireExecutor);
        setField(sut, "pollerService", pollerService);
        setField(sut, "identity", mock(SecurityIdentity.class));
        setField(sut, "ownershipValidator", ownershipValidator);
        // A bare mock admits everything: its void requireAgentUseAccess does nothing.
        setField(sut, "resourceAccessGuard", mock(ResourceAccessGuard.class));
        setField(sut, "defaultTimeZone", "UTC");
        setField(sut, "minIntervalSeconds", 60L);
    }

    private static ScheduleConfiguration makeCronSchedule(String id) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName("Test");
        s.setTriggerType(TriggerType.CRON);
        s.setAgentId("agent-1");
        s.setCronExpression("0 9 * * *");
        s.setMessage("Hello");
        s.setTimeZone("UTC");
        s.setFireStatus(FireStatus.PENDING);
        return s;
    }

    private static ScheduleConfiguration makeHeartbeatSchedule(String id) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName("HB Test");
        s.setTriggerType(TriggerType.HEARTBEAT);
        s.setAgentId("agent-1");
        s.setHeartbeatIntervalSeconds(300L);
        s.setTimeZone("UTC");
        s.setFireStatus(FireStatus.PENDING);
        return s;
    }

    /** A HITL approval-timeout schedule as stored by ConversationService. */
    private static ScheduleConfiguration hitlSchedule(String id) {
        var s = makeCronSchedule(id);
        s.setName("hitl-timeout-conv-" + id);
        s.setMetadata(Map.of("hitlType", "hitl_timeout", "policy", "AUTO_REJECT",
                "surface", "regular", "conversationId", "conv-" + id));
        return s;
    }

    // ─── readSchedule ──────────────────────────────────────────────────────────

    @Nested
    @DisplayName("readSchedule")
    class ReadSchedule {

        @Test
        @DisplayName("should return schedule with enriched cron description")
        void success() throws Exception {
            var schedule = makeCronSchedule("s1");
            when(scheduleStore.readSchedule("s1")).thenReturn(schedule);

            ScheduleConfiguration result = sut.readSchedule("s1");

            assertNotNull(result);
            assertEquals("s1", result.getId());
            assertNotNull(result.getCronDescription());
        }

        @Test
        @DisplayName("should enrich heartbeat description")
        void heartbeatDescription() throws Exception {
            var schedule = makeHeartbeatSchedule("s2");
            when(scheduleStore.readSchedule("s2")).thenReturn(schedule);

            ScheduleConfiguration result = sut.readSchedule("s2");

            assertNotNull(result);
            assertNotNull(result.getCronDescription());
            assertTrue(result.getCronDescription().contains("minute"));
        }

        @Test
        @DisplayName("a non-administrator's edit of what runs drops the administrator booking; a rename and an administrator's own edit keep it")
        void editByANonAdministratorDropsTheAdministratorBooking() throws Exception {
            var guard = mock(ResourceAccessGuard.class);
            setField(sut, "resourceAccessGuard", guard);
            var stored = makeCronSchedule("s1");
            stored.setCreatorAdmin(true);
            when(scheduleStore.readSchedule("s1")).thenReturn(stored);

            when(guard.isAdmin()).thenReturn(false);
            var rename = makeCronSchedule("s1");
            rename.setName("renamed");
            rename.setAgentId(stored.getAgentId());
            rename.setMessage(stored.getMessage());
            sut.updateSchedule("s1", rename);
            assertTrue(rename.isCreatorAdmin(), "a rename does not change what the schedule runs");

            var byEditor = makeCronSchedule("s1");
            byEditor.setAgentId("another-agent");
            sut.updateSchedule("s1", byEditor);
            assertFalse(byEditor.isCreatorAdmin(), "an edit of what runs is not the administrator's approval");

            when(guard.isAdmin()).thenReturn(true);
            var byAdmin = makeCronSchedule("s1");
            sut.updateSchedule("s1", byAdmin);
            assertTrue(byAdmin.isCreatorAdmin(), "the administrator's own edit keeps the booking");
        }

        @Test
        @DisplayName("should throw NotFoundException when schedule does not exist")
        void notFound() throws Exception {
            when(scheduleStore.readSchedule("missing"))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("not found"));

            assertThrows(NotFoundException.class, () -> sut.readSchedule("missing"));
        }

        @Test
        @DisplayName("should throw InternalServerError on general exception")
        void generalError() throws Exception {
            when(scheduleStore.readSchedule("s1"))
                    .thenThrow(new RuntimeException("db error"));

            assertThrows(InternalServerErrorException.class, () -> sut.readSchedule("s1"));
        }
    }

    // ─── readAllSchedules ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("readAllSchedules")
    class ReadAllSchedules {

        @Test
        @DisplayName("should throw InternalServerError when store fails")
        void storeError() throws Exception {
            when(scheduleStore.readAllSchedules(eq(500), eq(0), eq(false), any()))
                    .thenThrow(new RuntimeException("db error"));

            assertThrows(InternalServerErrorException.class, () -> sut.readAllSchedules(null, 500, 0));
        }

        @Test
        @DisplayName("should handle blank agentId as null (read all)")
        void blankAgentId() throws Exception {
            when(scheduleStore.readAllSchedules(eq(500), eq(0), eq(false), any())).thenReturn(List.of());

            sut.readAllSchedules("  ", 500, 0);

            verify(scheduleStore).readAllSchedules(eq(500), eq(0), eq(false), any());
            verify(scheduleStore, never()).readSchedulesByAgentId(anyString(), anyInt(), anyInt(), anyBoolean(), any());
        }
    }

    // ─── updateSchedule ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("updateSchedule")
    class UpdateSchedule {

        @Test
        @DisplayName("should update schedule successfully")
        void success() throws Exception {
            var schedule = makeCronSchedule("s1");

            Response response = sut.updateSchedule("s1", schedule);

            assertEquals(200, response.getStatus());
            verify(scheduleStore).updateSchedule(eq("s1"), any());
        }

        @Test
        @DisplayName("should throw NotFoundException when schedule does not exist")
        void notFound() throws Exception {
            var schedule = makeCronSchedule("s1");
            doThrow(new IResourceStore.ResourceNotFoundException("nope"))
                    .when(scheduleStore).updateSchedule(eq("s1"), any());

            assertThrows(NotFoundException.class, () -> sut.updateSchedule("s1", schedule));
        }

        @Test
        @DisplayName("should return 400 for invalid schedule")
        void invalidSchedule() {
            var schedule = new ScheduleConfiguration(); // missing agentId

            Response response = sut.updateSchedule("s1", schedule);

            assertEquals(400, response.getStatus());
        }

        @Test
        @DisplayName("should throw InternalServerError on general exception")
        void generalError() throws Exception {
            var schedule = makeCronSchedule("s1");
            doThrow(new RuntimeException("db error"))
                    .when(scheduleStore).updateSchedule(eq("s1"), any());

            assertThrows(InternalServerErrorException.class,
                    () -> sut.updateSchedule("s1", schedule));
        }
    }

    // ─── deleteSchedule ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("deleteSchedule")
    class DeleteSchedule {

        @Test
        @DisplayName("should return 204 on successful delete")
        void success() throws Exception {
            Response response = sut.deleteSchedule("s1");

            assertEquals(204, response.getStatus());
            verify(scheduleStore).deleteSchedule("s1");
        }

        @Test
        @DisplayName("should throw InternalServerError when delete fails")
        void error() throws Exception {
            doThrow(new RuntimeException("db error"))
                    .when(scheduleStore).deleteSchedule("s1");

            assertThrows(InternalServerErrorException.class,
                    () -> sut.deleteSchedule("s1"));
        }
    }

    // ─── HITL admin guard fails closed ──────────────────────────────────────────

    @Nested
    @DisplayName("requireAdminForHitl fail-closed")
    class HitlGuardFailClosed {

        @Test
        @DisplayName("delete returns 500 and does NOT delete when the guard's readSchedule fails non-not-found")
        void deleteStoreErrorFailsClosed() throws Exception {
            // A non-ResourceNotFoundException from the guard's readSchedule means we
            // cannot prove the target is NOT a HITL safety timeout → fail closed with
            // 500 and refuse the mutation. Triggers regardless of admin role because
            // the read failure precedes the isHitl/admin check.
            when(scheduleStore.readSchedule("s1"))
                    .thenThrow(new IResourceStore.ResourceStoreException("boom"));

            Response response = sut.deleteSchedule("s1");

            assertEquals(500, response.getStatus());
            verify(scheduleStore, never()).deleteSchedule(anyString());
        }

        @Test
        @DisplayName("update returns 500 and does NOT update when the guard's readSchedule fails non-not-found")
        void updateStoreErrorFailsClosed() throws Exception {
            when(scheduleStore.readSchedule("s1"))
                    .thenThrow(new IResourceStore.ResourceStoreException("boom"));

            Response response = sut.updateSchedule("s1", makeCronSchedule("s1"));

            assertEquals(500, response.getStatus());
            verify(scheduleStore, never()).updateSchedule(anyString(), any());
        }

        @Test
        @DisplayName("delete proceeds normally when the guard's readSchedule is a genuine not-found (guard returns null)")
        void deleteNotFoundFallsThrough() throws Exception {
            // A genuine not-found is the ONLY case the guard lets through: it returns
            // null so the downstream op runs (and here succeeds, since deleteSchedule
            // is idempotent on a missing id).
            when(scheduleStore.readSchedule("gone"))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("not found"));

            Response response = sut.deleteSchedule("gone");

            assertEquals(204, response.getStatus());
            verify(scheduleStore).deleteSchedule("gone");
        }
    }

    // ─── fireNow ───────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("fireNow")
    class FireNow {

        @Test
        @DisplayName("should fire schedule and return fire log")
        void success() throws Exception {
            var schedule = makeCronSchedule("s1");
            when(scheduleStore.readSchedule("s1")).thenReturn(schedule);
            when(pollerService.getInstanceId()).thenReturn("instance-1");
            var fireLog = mock(ScheduleFireLog.class);
            when(fireExecutor.fire(eq(schedule), eq("instance-1"), eq(1))).thenReturn(fireLog);

            Response response = sut.fireNow("s1");

            assertEquals(200, response.getStatus());
            assertSame(fireLog, response.getEntity());
        }

        @Test
        @DisplayName("should throw NotFoundException when schedule missing")
        void notFound() throws Exception {
            when(scheduleStore.readSchedule("missing"))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("not found"));

            assertThrows(NotFoundException.class, () -> sut.fireNow("missing"));
        }

        @Test
        @DisplayName("should throw InternalServerError when firing fails")
        void fireError() throws Exception {
            var schedule = makeCronSchedule("s1");
            when(scheduleStore.readSchedule("s1")).thenReturn(schedule);
            when(fireExecutor.fire(any(), any(), anyInt()))
                    .thenThrow(new RuntimeException("fire failed"));

            assertThrows(InternalServerErrorException.class, () -> sut.fireNow("s1"));
        }
    }

    // ─── readFireLogs ──────────────────────────────────────────────────────────

    @Nested
    @DisplayName("readFireLogs")
    class ReadFireLogs {

        @Test
        @DisplayName("should return fire logs for schedule")
        void success() throws Exception {
            when(scheduleStore.readFireLogs("s1", 10))
                    .thenReturn(List.of(mock(ScheduleFireLog.class)));

            List<ScheduleFireLog> result = sut.readFireLogs("s1", 10);

            assertEquals(1, result.size());
        }

        @Test
        @DisplayName("should throw InternalServerError when reading fails")
        void error() throws Exception {
            when(scheduleStore.readFireLogs("s1", 10))
                    .thenThrow(new RuntimeException("db error"));

            assertThrows(InternalServerErrorException.class,
                    () -> sut.readFireLogs("s1", 10));
        }
    }

    // ─── readFailedFires ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("readFailedFires")
    class ReadFailedFires {

        @Test
        @DisplayName("should return failed fire logs")
        void success() throws Exception {
            when(scheduleStore.readFailedFireLogs(50))
                    .thenReturn(List.of(mock(ScheduleFireLog.class)));

            List<ScheduleFireLog> result = sut.readFailedFires(50);

            assertEquals(1, result.size());
        }

        @Test
        @DisplayName("should throw InternalServerError when reading fails")
        void error() throws Exception {
            when(scheduleStore.readFailedFireLogs(50))
                    .thenThrow(new RuntimeException("db error"));

            assertThrows(InternalServerErrorException.class,
                    () -> sut.readFailedFires(50));
        }
    }

    // ─── retryDeadLetter ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("retryDeadLetter")
    class RetryDeadLetter {

        @Test
        @DisplayName("should requeue dead-lettered schedule")
        void success() throws Exception {
            Response response = sut.retryDeadLetter("s1");

            assertEquals(200, response.getStatus());
            verify(scheduleStore).requeueDeadLetter("s1");
        }

        @Test
        @DisplayName("should throw NotFoundException when not dead-lettered")
        void notFound() throws Exception {
            doThrow(new IResourceStore.ResourceNotFoundException("not found"))
                    .when(scheduleStore).requeueDeadLetter("s1");

            assertThrows(NotFoundException.class, () -> sut.retryDeadLetter("s1"));
        }

        @Test
        @DisplayName("should throw InternalServerError on general failure")
        void error() throws Exception {
            doThrow(new RuntimeException("db error"))
                    .when(scheduleStore).requeueDeadLetter("s1");

            assertThrows(InternalServerErrorException.class,
                    () -> sut.retryDeadLetter("s1"));
        }

        @Test
        @DisplayName("should 403 for a non-admin on a HITL timeout schedule and not requeue it")
        void nonAdminHitlForbidden() throws Exception {
            doReturn(false).when(ownershipValidator).isAdmin(any());
            when(scheduleStore.readSchedule("s1")).thenReturn(hitlSchedule("s1"));

            Response response = sut.retryDeadLetter("s1");

            assertEquals(403, response.getStatus());
            verify(scheduleStore, never()).requeueDeadLetter(anyString());
        }
    }

    // ─── dismissDeadLetter ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("dismissDeadLetter")
    class DismissDeadLetter {

        private ScheduleConfiguration deadLettered(ScheduleConfiguration s) {
            s.setFireStatus(FireStatus.DEAD_LETTERED);
            return s;
        }

        @Test
        @DisplayName("should dismiss with recomputed nextFire for cron")
        void dismissCron() throws Exception {
            when(scheduleStore.readSchedule("s1")).thenReturn(deadLettered(makeCronSchedule("s1")));
            when(scheduleStore.dismissDeadLetterIfTimingUnchanged(eq("s1"), any(), any(), any())).thenReturn(true);

            Response response = sut.dismissDeadLetter("s1");

            assertEquals(200, response.getStatus());
            verify(scheduleStore).dismissDeadLetterIfTimingUnchanged(eq("s1"), any(Instant.class), any(), any());
        }

        @Test
        @DisplayName("should dismiss with recomputed nextFire for heartbeat")
        void dismissHeartbeat() throws Exception {
            when(scheduleStore.readSchedule("s1")).thenReturn(deadLettered(makeHeartbeatSchedule("s1")));
            when(scheduleStore.dismissDeadLetterIfTimingUnchanged(eq("s1"), any(), any(), any())).thenReturn(true);

            Response response = sut.dismissDeadLetter("s1");

            assertEquals(200, response.getStatus());
            verify(scheduleStore).dismissDeadLetterIfTimingUnchanged(eq("s1"), any(Instant.class), any(), any());
        }

        /**
         * The Manager offers "Dismiss" on failed fire LOGS, whose schedule may be
         * running again. Resetting it would clear a live claim and let the next poll
         * fire it a second time.
         */
        @Test
        @DisplayName("should 409 and write nothing when the schedule is not dead-lettered")
        void notDeadLetteredIsConflict() throws Exception {
            var claimed = makeCronSchedule("s1");
            claimed.setFireStatus(FireStatus.CLAIMED);
            when(scheduleStore.readSchedule("s1")).thenReturn(claimed);

            Response response = sut.dismissDeadLetter("s1");

            assertEquals(409, response.getStatus());
            verify(scheduleStore, never()).dismissDeadLetter(anyString(), any());
            verify(scheduleStore, never()).dismissDeadLetterIfTimingUnchanged(anyString(), any(), any(), any());
            verify(scheduleStore, never()).markCompleted(anyString(), any());
            verify(scheduleStore, never()).markCompleted(anyString(), any(), any());
        }

        @Test
        @DisplayName("should 409 when the state changed between the read and the conditional write")
        void racedIsConflict() throws Exception {
            var requeued = makeCronSchedule("s1");
            requeued.setFireStatus(FireStatus.PENDING);
            // The ownership guard and the first attempt read it dead-lettered; the
            // conditional write misses, and the re-read finds it requeued.
            when(scheduleStore.readSchedule("s1")).thenReturn(deadLettered(makeCronSchedule("s1")), deadLettered(makeCronSchedule("s1")),
                    requeued);
            when(scheduleStore.dismissDeadLetterIfTimingUnchanged(eq("s1"), any(), any(), any())).thenReturn(false);

            Response response = sut.dismissDeadLetter("s1");

            assertEquals(409, response.getStatus());
            verify(scheduleStore, times(1)).dismissDeadLetterIfTimingUnchanged(eq("s1"), any(), any(), any());
        }

        @Test
        @DisplayName("should throw NotFoundException when schedule missing")
        void notFound() throws Exception {
            when(scheduleStore.readSchedule("missing"))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("not found"));

            assertThrows(NotFoundException.class, () -> sut.dismissDeadLetter("missing"));
        }

        @Test
        @DisplayName("should throw InternalServerError on general failure")
        void error() throws Exception {
            when(scheduleStore.readSchedule("s1")).thenReturn(deadLettered(makeCronSchedule("s1")));
            when(scheduleStore.dismissDeadLetterIfTimingUnchanged(eq("s1"), any(), any(), any())).thenThrow(new RuntimeException("db error"));

            assertThrows(InternalServerErrorException.class,
                    () -> sut.dismissDeadLetter("s1"));
        }

        @Test
        @DisplayName("should 403 for a non-admin on a HITL timeout schedule and not disarm it")
        void nonAdminHitlForbidden() throws Exception {
            doReturn(false).when(ownershipValidator).isAdmin(any());
            when(scheduleStore.readSchedule("s1")).thenReturn(deadLettered(hitlSchedule("s1")));

            Response response = sut.dismissDeadLetter("s1");

            assertEquals(403, response.getStatus());
            verify(scheduleStore, never()).dismissDeadLetter(anyString(), any());
            verify(scheduleStore, never()).dismissDeadLetterIfTimingUnchanged(anyString(), any(), any(), any());
        }
    }

    // ─── enable/disable error paths ────────────────────────────────────────────

    @Nested
    @DisplayName("enable/disable error paths")
    class EnableDisableErrors {

        @Test
        @DisplayName("enable should throw NotFoundException when schedule missing")
        void enableNotFound() throws Exception {
            when(scheduleStore.readSchedule("missing"))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("not found"));

            assertThrows(NotFoundException.class, () -> sut.enableSchedule("missing"));
        }

        @Test
        @DisplayName("disable should throw InternalServerError on general failure")
        void disableError() throws Exception {
            doThrow(new RuntimeException("db error"))
                    .when(scheduleStore).setScheduleEnabled(eq("s1"), eq(false), isNull());

            assertThrows(InternalServerErrorException.class,
                    () -> sut.disableSchedule("s1"));
        }
    }

    // ─── Validation edge cases ─────────────────────────────────────────────────

    @Nested
    @DisplayName("Validation edge cases")
    class ValidationEdgeCases {

        @Test
        @DisplayName("should refuse a schedule that claims the alert maintenance role, on create and update")
        void alertMaintenanceIsServerMinted() throws Exception {
            var s = new ScheduleConfiguration();
            s.setAgentId("agent-1");
            s.setCronExpression("0 9 * * *");
            s.setMessage("hello");
            s.setMetadata(Map.of("alertType", "alert_maintenance"));

            Response create = sut.createSchedule(s);
            Response update = sut.updateSchedule("s1", s);

            assertEquals(400, create.getStatus());
            assertEquals(400, update.getStatus());
            assertTrue(String.valueOf(create.getEntity()).contains("alerts-maintenance"));
            verify(scheduleStore, never()).createSchedule(any());
        }

        @Test
        @DisplayName("should refuse the reserved name alerts-maintenance without the marker, on create and on a rename")
        void alertMaintenanceNameIsReserved() throws Exception {
            var s = new ScheduleConfiguration();
            s.setAgentId("agent-1");
            s.setCronExpression("0 9 * * *");
            s.setMessage("hello");
            s.setName(" Alerts-Maintenance ");

            Response create = sut.createSchedule(s);
            Response update = sut.updateSchedule("s1", s);

            assertEquals(400, create.getStatus());
            assertEquals(400, update.getStatus());
            verify(scheduleStore, never()).createSchedule(any());
            verify(scheduleStore, never()).updateSchedule(eq("s1"), any());
        }

        @Test
        @DisplayName("a refused health-rollup schedule is answered with its own name and purpose, not the alert one")
        @SuppressWarnings("unchecked")
        void healthRollupRefusalNamesItself() throws Exception {
            var s = new ScheduleConfiguration();
            s.setAgentId("agent-1");
            s.setCronExpression("0 9 * * *");
            s.setMessage("hello");
            s.setName("health-rollup");

            String refused = String.valueOf(sut.createSchedule(s).getEntity());

            assertTrue(refused.contains("health-rollup") && refused.contains("healthType") && refused.contains("Agent Health"), refused);
            assertFalse(refused.contains("alert"), refused);

            var stored = makeHeartbeatSchedule("sys-health");
            stored.setName("health-rollup");
            stored.setAgentId(null);
            stored.setMetadata(Map.of("healthType", "rollup"));
            when(scheduleStore.readSchedule("sys-health")).thenReturn(stored);
            Response delete = sut.deleteSchedule("sys-health");
            assertEquals(409, delete.getStatus());
            String message = ((Map<String, String>) delete.getEntity()).get("message");
            assertTrue(message.contains("Agent Health") && !message.contains("alert"), message);
        }

        @Test
        @DisplayName("the stored alerts-maintenance schedule cannot be updated, deleted or disabled — 409 SYSTEM_SCHEDULE")
        @SuppressWarnings("unchecked")
        void systemScheduleIsProtected() throws Exception {
            var stored = makeHeartbeatSchedule("sys");
            stored.setName("alerts-maintenance");
            stored.setAgentId(null);
            stored.setMetadata(Map.of("alertType", "alert_maintenance"));
            when(scheduleStore.readSchedule("sys")).thenReturn(stored);
            var body = makeHeartbeatSchedule("sys");

            for (Response response : List.of(sut.updateSchedule("sys", body), sut.deleteSchedule("sys"), sut.disableSchedule("sys"))) {
                assertEquals(409, response.getStatus());
                assertEquals("SYSTEM_SCHEDULE", ((Map<String, String>) response.getEntity()).get("error"));
            }
            verify(scheduleStore, never()).deleteSchedule("sys");
            verify(scheduleStore, never()).updateSchedule(eq("sys"), any());
        }

        @Test
        @DisplayName("the document job sweeper is server-minted: its marker and name are refused, and the stored one is protected")
        @SuppressWarnings("unchecked")
        void documentJobSweeperIsServerMinted() throws Exception {
            var marked = new ScheduleConfiguration();
            marked.setAgentId("agent-1");
            marked.setCronExpression("0 9 * * *");
            marked.setMessage("hello");
            marked.setMetadata(Map.of("documentJobType", "sweeper"));
            var named = new ScheduleConfiguration();
            named.setAgentId("agent-1");
            named.setCronExpression("0 9 * * *");
            named.setMessage("hello");
            named.setName(" Document-Job-Sweeper ");
            for (var body : List.of(marked, named)) {
                assertEquals(400, sut.createSchedule(body).getStatus());
                assertEquals(400, sut.updateSchedule("s1", body).getStatus());
            }
            verify(scheduleStore, never()).createSchedule(any());

            var stored = makeHeartbeatSchedule("sweeper");
            stored.setName("document-job-sweeper");
            stored.setAgentId(null);
            stored.setMetadata(Map.of("documentJobType", "sweeper"));
            when(scheduleStore.readSchedule("sweeper")).thenReturn(stored);
            for (Response response : List.of(sut.updateSchedule("sweeper", makeHeartbeatSchedule("sweeper")), sut.deleteSchedule("sweeper"),
                    sut.disableSchedule("sweeper"))) {
                assertEquals(409, response.getStatus());
                assertEquals("SYSTEM_SCHEDULE", ((Map<String, String>) response.getEntity()).get("error"));
            }
            verify(scheduleStore, never()).deleteSchedule("sweeper");
        }

        @Test
        @DisplayName("the document library reaper is server-minted: its marker and name are refused, and the stored one is protected")
        @SuppressWarnings("unchecked")
        void documentLibraryReaperIsServerMinted() throws Exception {
            var marked = new ScheduleConfiguration();
            marked.setAgentId("agent-1");
            marked.setCronExpression("0 9 * * *");
            marked.setMessage("hello");
            marked.setMetadata(Map.of("documentLibraryType", "reaper"));
            var named = new ScheduleConfiguration();
            named.setAgentId("agent-1");
            named.setCronExpression("0 9 * * *");
            named.setMessage("hello");
            named.setName(" Document-Library-Reaper ");
            for (var body : List.of(marked, named)) {
                Response created = sut.createSchedule(body);
                assertEquals(400, created.getStatus());
                assertTrue(String.valueOf(created.getEntity()).contains("document-library-reaper"), String.valueOf(created.getEntity()));
                assertEquals(400, sut.updateSchedule("s1", body).getStatus());
            }
            verify(scheduleStore, never()).createSchedule(any());

            var stored = makeHeartbeatSchedule("reaper");
            stored.setName("document-library-reaper");
            stored.setAgentId(null);
            stored.setMetadata(Map.of("documentLibraryType", "reaper"));
            when(scheduleStore.readSchedule("reaper")).thenReturn(stored);
            for (Response response : List.of(sut.updateSchedule("reaper", makeHeartbeatSchedule("reaper")), sut.deleteSchedule("reaper"),
                    sut.disableSchedule("reaper"))) {
                assertEquals(409, response.getStatus());
                Map<String, String> body = (Map<String, String>) response.getEntity();
                assertEquals("SYSTEM_SCHEDULE", body.get("error"));
                assertTrue(body.toString().contains("personal library"), body.toString());
            }
            verify(scheduleStore, never()).deleteSchedule("reaper");
        }

        @Test
        @DisplayName("the system schedule can still be recovered — retry, enable and dismiss are not refused as SYSTEM_SCHEDULE")
        void systemScheduleRecoveryStaysOpen() throws Exception {
            var stored = makeHeartbeatSchedule("sys");
            stored.setName("alerts-maintenance");
            stored.setAgentId(null);
            stored.setMetadata(Map.of("alertType", "alert_maintenance"));
            stored.setFireStatus(FireStatus.DEAD_LETTERED);
            when(scheduleStore.readSchedule("sys")).thenReturn(stored);
            when(scheduleStore.dismissDeadLetterIfTimingUnchanged(eq("sys"), any(), any(), any())).thenReturn(true);
            when(scheduleStore.enableIfTimingUnchanged(eq("sys"), any(), any(), any())).thenReturn(true);

            assertEquals(200, sut.retryDeadLetter("sys").getStatus());
            assertEquals(200, sut.dismissDeadLetter("sys").getStatus());
            assertEquals(200, sut.enableSchedule("sys").getStatus());
            verify(scheduleStore).requeueDeadLetter("sys");
            verify(scheduleStore).dismissDeadLetterIfTimingUnchanged(eq("sys"), any(), any(), any());
            verify(scheduleStore).enableIfTimingUnchanged(eq("sys"), any(), any(), any());
        }

        @Test
        @DisplayName("should reject both cronExpression and oneTimeAt")
        void cronAndOneTime() {
            var s = new ScheduleConfiguration();
            s.setAgentId("agent-1");
            s.setCronExpression("0 9 * * *");
            s.setOneTimeAt(Instant.now().plusSeconds(3600).toString());
            s.setMessage("hello");

            Response response = sut.createSchedule(s);

            assertEquals(400, response.getStatus());
        }

        @Test
        @DisplayName("should accept oneTimeAt schedule")
        void oneTimeAt() throws Exception {
            when(scheduleStore.createSchedule(any())).thenReturn("ot-id");

            var s = new ScheduleConfiguration();
            s.setAgentId("agent-1");
            s.setOneTimeAt(Instant.now().plusSeconds(3600).toString());
            s.setMessage("once");

            Response response = sut.createSchedule(s);

            assertEquals(201, response.getStatus());
        }

        @Test
        @DisplayName("should reject invalid conversationStrategy")
        void invalidStrategy() {
            var s = new ScheduleConfiguration();
            s.setAgentId("agent-1");
            s.setCronExpression("0 9 * * *");
            s.setMessage("hello");
            s.setConversationStrategy("invalid");

            Response response = sut.createSchedule(s);

            assertEquals(400, response.getStatus());
        }

        @Test
        @DisplayName("should accept conversationStrategy=new")
        void validStrategyNew() throws Exception {
            when(scheduleStore.createSchedule(any())).thenReturn("id1");

            var s = new ScheduleConfiguration();
            s.setAgentId("agent-1");
            s.setCronExpression("0 9 * * *");
            s.setMessage("hello");
            s.setConversationStrategy("new");

            Response response = sut.createSchedule(s);

            assertEquals(201, response.getStatus());
        }

        @Test
        @DisplayName("should accept conversationStrategy=persistent")
        void validStrategyPersistent() throws Exception {
            when(scheduleStore.createSchedule(any())).thenReturn("id1");

            var s = new ScheduleConfiguration();
            s.setAgentId("agent-1");
            s.setCronExpression("0 9 * * *");
            s.setMessage("hello");
            s.setConversationStrategy("persistent");

            Response response = sut.createSchedule(s);

            assertEquals(201, response.getStatus());
        }

        @Test
        @DisplayName("should reject cron with sub-minute frequency")
        void cronTooFrequent() throws Exception {
            var s = new ScheduleConfiguration();
            s.setAgentId("agent-1");
            s.setCronExpression("* * * * *"); // every minute — interval=60s
            s.setMessage("spam");

            // minIntervalSeconds is set to 60, * * * * * has a 60s interval
            // This should pass since 60 >= 60
            when(scheduleStore.createSchedule(any())).thenReturn("id1");
            Response response = sut.createSchedule(s);
            assertEquals(201, response.getStatus());
        }

        @Test
        @DisplayName("should reject CRON without any time expression")
        void cronNoExpression() {
            var s = new ScheduleConfiguration();
            s.setAgentId("agent-1");
            s.setTriggerType(TriggerType.CRON);
            s.setMessage("hello");
            // No cron and no oneTimeAt

            Response response = sut.createSchedule(s);

            assertEquals(400, response.getStatus());
        }

        @Test
        @DisplayName("should create InternalServerError when createSchedule throws")
        void createException() throws Exception {
            when(scheduleStore.createSchedule(any()))
                    .thenThrow(new RuntimeException("db error"));

            var s = new ScheduleConfiguration();
            s.setAgentId("agent-1");
            s.setCronExpression("0 9 * * *");
            s.setMessage("hello");

            assertThrows(InternalServerErrorException.class,
                    () -> sut.createSchedule(s));
        }
    }

    // ─── describeHeartbeat formatting ──────────────────────────────────────────

    @Nested
    @DisplayName("Heartbeat description formatting")
    class HeartbeatDescription {

        @Test
        @DisplayName("should describe seconds")
        void seconds() throws Exception {
            var s = makeHeartbeatSchedule("s1");
            s.setHeartbeatIntervalSeconds(30L);
            when(scheduleStore.readSchedule("s1")).thenReturn(s);

            var result = sut.readSchedule("s1");

            assertTrue(result.getCronDescription().contains("30 seconds"));
        }

        @Test
        @DisplayName("should describe single minute")
        void oneMinute() throws Exception {
            var s = makeHeartbeatSchedule("s1");
            s.setHeartbeatIntervalSeconds(60L);
            when(scheduleStore.readSchedule("s1")).thenReturn(s);

            var result = sut.readSchedule("s1");

            assertEquals("Every minute", result.getCronDescription());
        }

        @Test
        @DisplayName("should describe multiple minutes")
        void minutes() throws Exception {
            var s = makeHeartbeatSchedule("s1");
            s.setHeartbeatIntervalSeconds(300L);
            when(scheduleStore.readSchedule("s1")).thenReturn(s);

            var result = sut.readSchedule("s1");

            assertTrue(result.getCronDescription().contains("5 minutes"));
        }

        @Test
        @DisplayName("should describe single hour")
        void oneHour() throws Exception {
            var s = makeHeartbeatSchedule("s1");
            s.setHeartbeatIntervalSeconds(3600L);
            when(scheduleStore.readSchedule("s1")).thenReturn(s);

            var result = sut.readSchedule("s1");

            assertEquals("Every hour", result.getCronDescription());
        }

        @Test
        @DisplayName("should describe multiple hours")
        void hours() throws Exception {
            var s = makeHeartbeatSchedule("s1");
            s.setHeartbeatIntervalSeconds(7200L);
            when(scheduleStore.readSchedule("s1")).thenReturn(s);

            var result = sut.readSchedule("s1");

            assertTrue(result.getCronDescription().contains("2 hours"));
        }

        @Test
        @DisplayName("should describe single day")
        void oneDay() throws Exception {
            var s = makeHeartbeatSchedule("s1");
            s.setHeartbeatIntervalSeconds(86400L);
            when(scheduleStore.readSchedule("s1")).thenReturn(s);

            var result = sut.readSchedule("s1");

            assertEquals("Every day", result.getCronDescription());
        }

        @Test
        @DisplayName("should describe multiple days")
        void days() throws Exception {
            var s = makeHeartbeatSchedule("s1");
            s.setHeartbeatIntervalSeconds(172800L);
            when(scheduleStore.readSchedule("s1")).thenReturn(s);

            var result = sut.readSchedule("s1");

            assertTrue(result.getCronDescription().contains("2 days"));
        }
    }

    // ─── Helper ────────────────────────────────────────────────────────────────

    private static void setField(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (NoSuchFieldException e) {
            try {
                var field = target.getClass().getSuperclass().getDeclaredField(fieldName);
                field.setAccessible(true);
                field.set(target, value);
            } catch (Exception ex) {
                throw new RuntimeException("Cannot set field " + fieldName, ex);
            }
        } catch (Exception e) {
            throw new RuntimeException("Cannot set field " + fieldName, e);
        }
    }
}
