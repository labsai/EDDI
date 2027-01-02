/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.schedule.rest;

import java.time.Duration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.ScheduleOwnerScope;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.schedule.model.ScheduleTiming;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointSchedules;
import ai.labs.eddi.engine.documents.library.DocumentLibrarySchedules;
import ai.labs.eddi.engine.runtime.internal.LessonConsolidationService;
import ai.labs.eddi.engine.runtime.internal.ScheduleFireExecutor;
import ai.labs.eddi.engine.runtime.internal.SchedulePollerService;
import ai.labs.eddi.engine.runtime.internal.TeamCadenceService;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.integrations.email.EmailPollSchedules;
import ai.labs.eddi.modules.ingestion.RagIngestionSchedules;
import ai.labs.eddi.modules.ingestion.SourceConnectionAccess;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnOriginTestSupport;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.security.Principal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.ws.rs.NotFoundException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestScheduleStore}.
 */
class RestScheduleStoreTest {

    private IScheduleStore scheduleStore;
    private ScheduleFireExecutor fireExecutor;
    private SchedulePollerService pollerService;
    private SecurityIdentity identity;
    private RestScheduleStore rest;

    @BeforeEach
    void setUp() throws Exception {
        scheduleStore = mock(IScheduleStore.class);
        fireExecutor = mock(ScheduleFireExecutor.class);
        pollerService = mock(SchedulePollerService.class);
        identity = mock(SecurityIdentity.class);
        // A manual fire claims the schedule first, exactly as the poller does, so it
        // cannot run concurrently with the poller's own fire of the same schedule.
        // Default the claim to "won" so tests about anything else still reach the fire.
        when(pollerService.claimForManualFire(any())).thenReturn(true);

        rest = new RestScheduleStore();
        // Inject mocks (field injection in REST — we use reflection for tests)
        setField(rest, "scheduleStore", scheduleStore);
        setField(rest, "fireExecutor", fireExecutor);
        setField(rest, "pollerService", pollerService);
        setField(rest, "identity", identity);
        // Auth-enabled validator: isAdmin() is then driven by the mocked identity's
        // role.
        setField(rest, "ownershipValidator", new OwnershipValidator(true));
        setField(rest, "resourceAccessGuard", permissiveResourceGuard());
        setField(rest, "defaultTimeZone", "UTC");
        setField(rest, "minIntervalSeconds", 60L);
    }

    /** A HITL approval-timeout schedule as stored by ConversationService. */
    private static ScheduleConfiguration hitlSchedule(String id) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName("hitl-timeout-conv-" + id);
        s.setTriggerType(TriggerType.CRON);
        s.setAgentId("agent-1");
        s.setOneTimeAt(Instant.now().plusSeconds(3600).toString());
        s.setMetadata(Map.of("hitlType", "hitl_timeout", "policy", "AUTO_APPROVE",
                "surface", "regular", "conversationId", "conv-" + id));
        return s;
    }

    // --- Create ---

    @Test
    void create_cronSchedule_setsDefaults() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("new-id");

        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCronExpression("0 9 * * *");
        schedule.setMessage("Good morning");
        schedule.setName("Morning check");

        Response response = rest.createSchedule(schedule);

        assertEquals(201, response.getStatus());
        var created = (ScheduleConfiguration) response.getEntity();
        assertEquals(TriggerType.CRON, created.getTriggerType());
        assertEquals("production", created.getEnvironment());
        assertEquals("system:scheduler", created.getUserId());
        assertEquals("new", created.getConversationStrategy());
        assertEquals("UTC", created.getTimeZone());
        assertNotNull(created.getNextFire());
    }

    @Test
    void create_heartbeatSchedule_setsDefaults() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("hb-id");

        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setHeartbeatIntervalSeconds(300L);
        schedule.setName("Health check");

        Response response = rest.createSchedule(schedule);

        assertEquals(201, response.getStatus());
        var created = (ScheduleConfiguration) response.getEntity();
        assertEquals(TriggerType.HEARTBEAT, created.getTriggerType());
        assertEquals("persistent", created.getConversationStrategy());
        assertEquals("heartbeat", created.getMessage());
        assertNotNull(created.getNextFire());
    }

    /**
     * A body carrying the continuation marker: a forged one would make the fire
     * handler run a turn in the conversation it names, which may be anyone's.
     */
    private static ScheduleConfiguration forgedContinuation() {
        var s = new ScheduleConfiguration();
        s.setAgentId("agent-1");
        s.setName("continuation");
        s.setMessage("go on");
        s.setOneTimeAt(Instant.now().plusSeconds(60).toString());
        s.setMetadata(ConversationContinuations.metadata("victims-conversation", 1, 5));
        return s;
    }

    @Test
    void create_rejectsTheContinuationMarker_evenForAdmin() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(true);

        Response response = rest.createSchedule(forgedContinuation());

        assertEquals(400, response.getStatus());
        assertTrue(String.valueOf(response.getEntity()).contains(ConversationContinuations.METADATA_TYPE_KEY));
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void update_rejectsTheContinuationMarker() throws Exception {
        Response response = rest.updateSchedule("s1", forgedContinuation());

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    private ScheduleConfiguration storedContinuation() throws Exception {
        var stored = new ScheduleConfiguration();
        stored.setId("cont1");
        stored.setName(ConversationContinuations.scheduleName("conv-c1"));
        stored.setAgentId("agent-1");
        stored.setUserId("someone");
        stored.setMetadata(ConversationContinuations.metadata("conv-c1", 2, 5));
        when(scheduleStore.readSchedule("cont1")).thenReturn(stored);
        return stored;
    }

    @Test
    void update_ofAStoredContinuationSchedule_isRefused_evenForAdmin() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        storedContinuation();
        var body = new ScheduleConfiguration();
        body.setAgentId("agent-1");
        body.setName("renamed");
        body.setMessage("different input");
        body.setOneTimeAt(Instant.now().plusSeconds(60).toString());

        Response response = rest.updateSchedule("cont1", body);

        assertEquals(409, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    @Test
    void update_withEmptyMetadata_cannotClearTheContinuationMarker() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        storedContinuation();
        var body = new ScheduleConfiguration();
        body.setAgentId("agent-1");
        body.setName("plain");
        body.setMessage("x");
        body.setOneTimeAt(Instant.now().plusSeconds(60).toString());
        body.setMetadata(new HashMap<>());

        Response response = rest.updateSchedule("cont1", body);

        assertEquals(409, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    /**
     * A fire would act as that user id and join a live agent-test run's session.
     * Refused for an admin too, who may otherwise name any user.
     */
    @Test
    void create_rejectsAReservedAgentTestUserId() {
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCronExpression("0 9 * * *");
        schedule.setMessage("Hello");
        schedule.setUserId("agent-test:0123456789abcdef01234567:0:1");

        Response response = rest.createSchedule(schedule);

        assertEquals(400, response.getStatus());
        assertTrue(String.valueOf(response.getEntity()).contains("reserved"), String.valueOf(response.getEntity()));
    }

    @Test
    void create_rejectsMissingAgentId() {
        var schedule = new ScheduleConfiguration();
        schedule.setCronExpression("0 9 * * *");
        schedule.setMessage("Hello");

        Response response = rest.createSchedule(schedule);

        assertEquals(400, response.getStatus());
    }

    @Test
    void create_rejectsSixFieldCron_withTheReasonInTheBody() {
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCronExpression("0 0 9 * * *");
        schedule.setMessage("Hello");

        Response response = rest.createSchedule(schedule);

        assertEquals(400, response.getStatus());
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) response.getEntity();
        assertEquals("invalid_schedule", body.get("error"));
        assertTrue(String.valueOf(body.get("message")).contains("5 fields"), String.valueOf(body.get("message")));
    }

    @Test
    void create_rejectsCronWithoutMessage() {
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCronExpression("0 9 * * *");

        Response response = rest.createSchedule(schedule);

        assertEquals(400, response.getStatus());
    }

    private static ScheduleConfiguration dreamSchedule(String userId) {
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setAgentVersion(1);
        schedule.setName("nightly-dream");
        schedule.setCronExpression("0 3 * * *");
        schedule.setUserId(userId);
        schedule.setMetadata(Map.of("dreamType", "dream_consolidation"));
        return schedule;
    }

    /**
     * The Dream schedule exactly as {@code docs/user-memory.md} documents it — no
     * {@code message}, because a Dream fire dispatches to DreamService, not to a
     * conversation. It was rejected with "message is required for CRON triggers".
     */
    @Test
    void create_dreamScheduleWithoutMessage_isAccepted() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        when(scheduleStore.createSchedule(any())).thenReturn("dream-id");

        Response response = rest.createSchedule(dreamSchedule("user-1"));

        assertEquals(201, response.getStatus(), String.valueOf(response.getEntity()));
    }

    /**
     * Without a real userId a Dream schedule falls back to the scheduler
     * placeholder, which DreamService refuses on every fire — accepted at create
     * time, it failed silently until it dead-lettered.
     */
    @Test
    void create_dreamScheduleWithoutUserId_isRejectedUpFront() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(true);

        Response missing = rest.createSchedule(dreamSchedule(null));
        Response placeholder = rest.createSchedule(dreamSchedule("system:scheduler"));

        // The body is the store's generic validation message; the reason is logged
        assertEquals(400, missing.getStatus());
        assertEquals(400, placeholder.getStatus());
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void create_rejectsHeartbeatWithoutInterval() {
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setTriggerType(TriggerType.HEARTBEAT);
        schedule.setName("Bad heartbeat");

        Response response = rest.createSchedule(schedule);

        assertEquals(400, response.getStatus());
    }

    @Test
    void create_rejectsIntervalBelowMinimum() {
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setTriggerType(TriggerType.HEARTBEAT);
        schedule.setHeartbeatIntervalSeconds(30L); // below 60s minimum
        schedule.setName("Too fast");

        Response response = rest.createSchedule(schedule);

        assertEquals(400, response.getStatus());
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) response.getEntity();
        assertEquals("invalid_schedule", body.get("error"));
        assertTrue(String.valueOf(body.get("message")).contains("below minimum"), String.valueOf(body.get("message")));
    }

    @Test
    void create_rejectsInvalidCron() {
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCronExpression("not valid");
        schedule.setMessage("Hello");

        Response response = rest.createSchedule(schedule);

        assertEquals(400, response.getStatus());
    }

    @Test
    void create_rejectsInvalidTimezone() {
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCronExpression("0 9 * * *");
        schedule.setMessage("Hello");
        schedule.setTimeZone("Invalid/Zone");

        Response response = rest.createSchedule(schedule);

        assertEquals(400, response.getStatus());
    }

    // --- Read ---

    @Test
    void readAll_delegatesToStore() throws Exception {
        when(scheduleStore.readAllSchedules(anyInt(), anyInt(), anyBoolean(), any())).thenReturn(List.of());

        List<ScheduleConfiguration> result = rest.readAllSchedules(null, 500, 0);

        assertEquals(0, result.size());
        verify(scheduleStore).readAllSchedules(eq(500), eq(0), anyBoolean(), any());
    }

    @Test
    void readAll_filtersByAgentId() throws Exception {
        when(scheduleStore.readSchedulesByAgentId(anyString(), anyInt(), anyInt(), anyBoolean(), any())).thenReturn(List.of());

        rest.readAllSchedules("agent-1", 500, 0);

        verify(scheduleStore).readSchedulesByAgentId(eq("agent-1"), eq(500), eq(0), anyBoolean(), any());
        verify(scheduleStore, never()).readAllSchedules(anyInt(), anyInt(), anyBoolean(), any());
    }

    // --- Enable / Disable ---

    @Test
    void enable_callsAtomicSetEnabled() throws Exception {
        var schedule = makeCronSchedule("sched-1");
        when(scheduleStore.readSchedule("sched-1")).thenReturn(schedule);
        when(scheduleStore.enableIfTimingUnchanged(eq("sched-1"), any(), any(), any())).thenReturn(true);

        assertEquals(200, rest.enableSchedule("sched-1").getStatus());

        verify(scheduleStore).enableIfTimingUnchanged(eq("sched-1"), any(Instant.class), eq(ScheduleTiming.of(schedule)), any());
    }

    @Test
    void disable_callsAtomicSetEnabled() throws Exception {
        rest.disableSchedule("sched-1");

        verify(scheduleStore).setScheduleEnabled("sched-1", false, null);
    }

    // --- Helpers ---

    // --- Finding #5: HITL schedule bypass guards ---

    @Test
    void fireNow_hitlSchedule_refusedWithConflict_evenForAdmin() throws Exception {
        // An admin firing manually would STILL side-step the /resume audit path.
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        when(scheduleStore.readSchedule("h1")).thenReturn(hitlSchedule("h1"));

        Response response = rest.fireNow("h1");

        assertEquals(409, response.getStatus());
        // Must NOT invoke the fire executor's HITL fast-path.
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_hitlSchedule_refusedForEditor() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(false); // plain editor
        when(scheduleStore.readSchedule("h1")).thenReturn(hitlSchedule("h1"));

        Response response = rest.fireNow("h1");

        assertEquals(409, response.getStatus());
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_continuationSchedule_refusedWithConflict_evenForAdmin() throws Exception {
        // The engine armed it after a committed turn; a manual fire would run another
        // user's job early, on the request's identity.
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        var s = new ScheduleConfiguration();
        s.setId("c1");
        s.setName(ConversationContinuations.scheduleName("conv-c1"));
        s.setAgentId("agent-1");
        s.setUserId("someone");
        s.setMetadata(ConversationContinuations.metadata("conv-c1", 2, 5));
        when(scheduleStore.readSchedule("c1")).thenReturn(s);

        Response response = rest.fireNow("c1");

        assertEquals(409, response.getStatus());
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_afterTheDeadline_answersATimeoutAndLeavesTheClaimToExpire() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(false);
        var regular = makeCronSchedule("r1");
        when(scheduleStore.readSchedule("r1")).thenReturn(regular);
        when(pollerService.manualFireDeadline()).thenReturn(Duration.ofMillis(100));
        when(fireExecutor.fire(any(), any(), anyInt())).thenAnswer(inv -> {
            Thread.sleep(10_000); // outlives the bound
            return null;
        });

        Response response = rest.fireNow("r1");

        assertEquals(504, response.getStatus(), "a timed-out fire is not a 200 with an empty body");
        // The worker may still be running: the claim is not released, so the poller
        // cannot start a second attempt.
        verify(pollerService, never()).recordManualFireOutcome(any(), any());
    }

    @Test
    void fireNow_regularSchedule_stillFires() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(false);
        var regular = makeCronSchedule("r1");
        when(scheduleStore.readSchedule("r1")).thenReturn(regular);
        when(fireExecutor.fire(any(), any(), anyInt()))
                .thenReturn(new ScheduleFireLog(
                        "log-1", "r1", "fire-1", null, Instant.now(), Instant.now(),
                        FireStatus.COMPLETED.name(), "n1", "conv-1", null, 1, 0.0));

        Response response = rest.fireNow("r1");

        assertEquals(200, response.getStatus());
        verify(fireExecutor).fire(any(), any(), anyInt());
        // setUp() stubs claimForManualFire to "won" so tests about anything else still
        // reach the executor. Assert it here, on the canonical happy path, so the claim
        // step is not invisible to every pre-existing fireNow test.
        verify(pollerService).claimForManualFire(regular);
    }

    @Test
    void deleteSchedule_hitl_forbiddenForEditor() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(false);
        when(scheduleStore.readSchedule("h1")).thenReturn(hitlSchedule("h1"));

        Response response = rest.deleteSchedule("h1");

        assertEquals(403, response.getStatus());
        verify(scheduleStore, never()).deleteSchedule("h1");
    }

    @Test
    void deleteSchedule_hitl_allowedForAdmin() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        when(scheduleStore.readSchedule("h1")).thenReturn(hitlSchedule("h1"));

        Response response = rest.deleteSchedule("h1");

        assertEquals(204, response.getStatus());
        verify(scheduleStore).deleteSchedule("h1");
    }

    @Test
    void disableSchedule_hitl_forbiddenForEditor() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(false);
        when(scheduleStore.readSchedule("h1")).thenReturn(hitlSchedule("h1"));

        Response response = rest.disableSchedule("h1");

        assertEquals(403, response.getStatus());
        verify(scheduleStore, never()).setScheduleEnabled(eq("h1"), anyBoolean(), any());
    }

    @Test
    void updateSchedule_hitl_forbiddenForEditor() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(false);
        when(scheduleStore.readSchedule("h1")).thenReturn(hitlSchedule("h1"));

        // Body omits the metadata marker — the guard must still detect HITL via the
        // STORED schedule.
        var body = makeCronSchedule("h1");
        Response response = rest.updateSchedule("h1", body);

        assertEquals(403, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(eq("h1"), any());
    }

    // --- G3: forging a HITL timeout schedule via create/update is denied for
    // EVERYONE (even admin). These schedules are minted internally only; a forged
    // one would let the poller force-resume/abort a victim's approval
    // unauthenticated.

    @Test
    void createSchedule_hitlBody_rejectedForEditor() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(false);

        Response response = rest.createSchedule(hitlSchedule("v1"));

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void createSchedule_reservedTimeoutName_rejectedEvenWithoutTheMarker() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        ScheduleConfiguration plain = makeCronSchedule("v2");
        plain.setName("hitl-timeout-conv-1");

        Response response = rest.createSchedule(plain);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void updateSchedule_reservedTimeoutName_rejected() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        when(scheduleStore.readSchedule("r1")).thenReturn(makeCronSchedule("r1"));
        ScheduleConfiguration plain = makeCronSchedule("r1");
        plain.setName("hitl-timeout-group-gc-1");

        Response response = rest.updateSchedule("r1", plain);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(eq("r1"), any());
    }

    @Test
    void createSchedule_hitlBody_rejectedForAdmin() throws Exception {
        // Even an admin cannot mint a HITL timeout schedule via REST.
        when(identity.hasRole("eddi-admin")).thenReturn(true);

        Response response = rest.createSchedule(hitlSchedule("v1"));

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void updateSchedule_convertBodyToHitl_rejectedForEditor() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(false);
        // Stored schedule is a plain (non-HITL) cron — the guard must catch the
        // hitl_timeout marker on the INCOMING body, closing the conversion path.
        when(scheduleStore.readSchedule("r1")).thenReturn(makeCronSchedule("r1"));

        Response response = rest.updateSchedule("r1", hitlSchedule("r1"));

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(eq("r1"), any());
    }

    @Test
    void updateSchedule_convertBodyToHitl_rejectedForAdmin() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        when(scheduleStore.readSchedule("r1")).thenReturn(makeCronSchedule("r1"));

        Response response = rest.updateSchedule("r1", hitlSchedule("r1"));

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(eq("r1"), any());
    }

    /**
     * The redaction must reach the STORE, not filter the page after it comes back.
     * <p>
     * Post-filtering counted limit/offset over rows the caller could not see. HITL
     * timeout schedules are minted programmatically, one per paused conversation,
     * in bursts, and sort newest-first — so an editor's first page could
     * legitimately come back short, or entirely empty, while later pages held their
     * own schedules. A client obeying the documented "a full page may be truncated,
     * request the next one" rule then stopped paging and never saw them: the
     * truncation signal was wrong for exactly the role the redaction exists for.
     */
    @Test
    void readAllSchedules_asksTheStoreToExcludeHitlForEditor() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(false);
        when(scheduleStore.readAllSchedules(anyInt(), anyInt(), anyBoolean(), any())).thenReturn(List.of(makeCronSchedule("r1")));

        List<ScheduleConfiguration> result = rest.readAllSchedules(null, 500, 0);

        assertEquals(1, result.size());
        assertEquals("r1", result.get(0).getId());
        verify(scheduleStore).readAllSchedules(eq(500), eq(0), eq(true), any());
    }

    @Test
    void readAllSchedules_byAgentId_asksTheStoreToExcludeHitlForEditor() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(false);
        when(scheduleStore.readSchedulesByAgentId(anyString(), anyInt(), anyInt(), anyBoolean(), any())).thenReturn(List.of());

        rest.readAllSchedules("agent-1", 500, 0);

        verify(scheduleStore).readSchedulesByAgentId(eq("agent-1"), eq(500), eq(0), eq(true), any());
    }

    @Test
    void readAllSchedules_showsHitlForAdmin() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        when(scheduleStore.readAllSchedules(anyInt(), anyInt(), anyBoolean(), any()))
                .thenReturn(List.of(makeCronSchedule("r1"), hitlSchedule("h1")));

        List<ScheduleConfiguration> result = rest.readAllSchedules(null, 500, 0);

        assertEquals(2, result.size());
        verify(scheduleStore).readAllSchedules(eq(500), eq(0), eq(false), any());
    }

    // --- Cross-user schedules: a schedule runs AS its userId ---

    /**
     * The schedule surface is the one place a plain {@code eddi-editor} can name an
     * arbitrary {@code userId}. Every fire then acts as that identity, and for a
     * {@code dreamType=dream_consolidation} schedule that means
     * {@code DreamService} prunes, rewrites and permanently deletes the named
     * user's persistent memories — an operation the direct memory API
     * ({@code IRestUserMemoryStore}, roles {@code {eddi-admin, eddi-user}},
     * {@code validateUserAccess} on every method) refuses that caller outright.
     * These tests pin the guard that stops the schedule API becoming a back door
     * around it.
     */
    private static ScheduleConfiguration dreamSchedule(String id, String userId) {
        var s = makeCronSchedule(id);
        s.setName("dream-" + id);
        s.setCronExpression("0 3 * * *");
        s.setUserId(userId);
        s.setMetadata(Map.of("dreamType", "dream_consolidation"));
        return s;
    }

    /** Authenticate the mocked identity as a plain (non-admin) editor. */
    private void asEditor(String principalName) {
        when(identity.hasRole("eddi-admin")).thenReturn(false);
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.getPrincipal()).thenReturn(new TestPrincipal(principalName));
    }

    /** Authenticate the mocked identity as an admin. */
    private void asAdmin(String principalName) {
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.getPrincipal()).thenReturn(new TestPrincipal(principalName));
    }

    @Test
    void createSchedule_agentTheCallerMayNotUse_refused() throws Exception {
        // A schedule converses with its agent on every fire, and the fire is
        // system-initiated — below the USE gate by design. So the gate lives at
        // create time; without it, scheduling a private agent is a standing bypass
        // of the check on /agents/{id}/start.
        asEditor("editor-1");
        var privateAgentGuard = mock(ResourceAccessGuard.class);
        doThrow(new ForbiddenException("no")).when(privateAgentGuard).requireAgentUseAccess(anyString());
        setField(rest, "resourceAccessGuard", privateAgentGuard);

        assertThrows(ForbiddenException.class, () -> rest.createSchedule(dreamSchedule("d9", "editor-1")));
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void createSchedule_actingAsAnotherUser_forbiddenForEditor() throws Exception {
        asEditor("editor-1");

        Response response = rest.createSchedule(dreamSchedule("d1", "victim-42"));

        assertEquals(403, response.getStatus());
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void createSchedule_actingAsSelf_allowedForEditor() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.createSchedule(any())).thenReturn("d2");

        Response response = rest.createSchedule(dreamSchedule("d2", "editor-1"));

        assertEquals(201, response.getStatus());
        assertEquals("editor-1", ((ScheduleConfiguration) response.getEntity()).getUserId());
        verify(scheduleStore).createSchedule(any());
    }

    @Test
    void createSchedule_actingAsAnotherUser_allowedForAdmin() throws Exception {
        // Admins legitimately schedule work on behalf of any user.
        asAdmin("root");
        when(scheduleStore.createSchedule(any())).thenReturn("d3");

        Response response = rest.createSchedule(dreamSchedule("d3", "victim-42"));

        assertEquals(201, response.getStatus());
        assertEquals("victim-42", ((ScheduleConfiguration) response.getEntity()).getUserId());
    }

    @Test
    void createSchedule_systemSchedulerPlaceholder_allowedForEditor() throws Exception {
        // 'system:scheduler' is not a real principal (DreamService refuses to
        // consolidate for it) and it is what applyDefaults/readSchedule hand back, so
        // round-tripping it must not turn into a 403.
        asEditor("editor-1");
        when(scheduleStore.createSchedule(any())).thenReturn("s1");

        var schedule = makeCronSchedule("s1");
        schedule.setUserId("system:scheduler");

        Response response = rest.createSchedule(schedule);

        assertEquals(201, response.getStatus());
        verify(scheduleStore).createSchedule(any());
    }

    @Test
    void updateSchedule_repointingToAnotherUser_forbiddenForEditor() throws Exception {
        asEditor("editor-1");
        // Stored schedule is an innocuous system schedule; the BODY re-points it at a
        // victim — the conversion path the create guard would otherwise miss.
        when(scheduleStore.readSchedule("r1")).thenReturn(makeCronSchedule("r1"));

        Response response = rest.updateSchedule("r1", dreamSchedule("r1", "victim-42"));

        assertEquals(403, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(eq("r1"), any());
    }

    /**
     * The body-only guard was not enough, and this is the hole it left. A body that
     * omits {@code userId} is exempt — it means "run as the system scheduler" — so
     * a non-admin could PUT over a schedule STORED against a victim and pass the
     * check with room to spare, retargeting its agent/cron/message or disarming it.
     * Update has to answer both questions: may I touch THIS schedule (stored
     * owner), and may I make it act as THAT identity (body owner)?
     */
    @Test
    void updateSchedule_ofAnotherUsersStoredSchedule_forbiddenForEditor() throws Exception {
        asEditor("editor-1");
        // Stored schedule belongs to the victim...
        when(scheduleStore.readSchedule("v1")).thenReturn(dreamSchedule("v1", "victim-42"));

        // ...and the body leaves userId unset, which the body-only guard waved through.
        Response response = rest.updateSchedule("v1", makeCronSchedule("v1"));

        assertEquals(403, response.getStatus(), "a non-admin must not overwrite a schedule owned by another user");
        verify(scheduleStore, never()).updateSchedule(eq("v1"), any());
    }

    /**
     * An unverifiable owner must DENY, never allow.
     * <p>
     * Be precise about what this proves. On the update path
     * {@code requireAdminForHitl} reads the same schedule first and already fails
     * closed, so it is that guard producing the 500 here — the ownership guard's
     * own fail-closed branch is defence in depth, not the thing standing between a
     * caller and the mutation today. What the assertion genuinely pins is the
     * property that matters: a store failure never results in the update
     * proceeding.
     */
    @Test
    void updateSchedule_whenOwnershipCannotBeRead_refusesInsteadOfFailingOpen() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("x1")).thenThrow(new IResourceStore.ResourceStoreException("store down"));

        Response response = rest.updateSchedule("x1", makeCronSchedule("x1"));

        assertEquals(500, response.getStatus(), "an unverifiable owner must deny, not allow");
        verify(scheduleStore, never()).updateSchedule(eq("x1"), any());
    }

    @Test
    void updateSchedule_ofMissingSchedule_stillReportsNotFound() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("gone")).thenThrow(new IResourceStore.ResourceNotFoundException("nope"));
        doThrow(new IResourceStore.ResourceNotFoundException("nope")).when(scheduleStore).updateSchedule(eq("gone"), any());

        // A missing schedule must not be reported as forbidden — otherwise the guard
        // becomes an oracle for which schedule ids exist.
        assertThrows(NotFoundException.class, () -> rest.updateSchedule("gone", makeCronSchedule("gone")));
    }

    /**
     * A blank time zone answered 500 on BOTH create and update. The originally
     * reported mechanism — update skipping {@code applyDefaults} — was not the
     * cause: {@code validateSchedule} runs before defaulting on both paths, and it
     * was its own unguarded {@code ZoneId.of} that threw, because the three call
     * sites disagreed about whether "absent" meant null or also blank. A blank
     * string is non-null. See {@code zoneOf}.
     */
    @Test
    void createSchedule_withBlankTimeZone_appliesTheDefaultInsteadOfThrowing() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("new-id");

        var body = makeCronSchedule("c1");
        body.setTimeZone("");

        Response response = rest.createSchedule(body);

        assertEquals(201, response.getStatus(), "create carried the identical defect");
        assertEquals("UTC", ((ScheduleConfiguration) response.getEntity()).getTimeZone());
    }

    @Test
    void updateSchedule_withBlankTimeZone_appliesTheDefaultInsteadOfThrowing() throws Exception {
        asAdmin("root");
        when(scheduleStore.readSchedule("t1")).thenReturn(makeCronSchedule("t1"));

        var body = makeCronSchedule("t1");
        body.setTimeZone("");

        Response response = rest.updateSchedule("t1", body);

        assertEquals(200, response.getStatus(), "a blank timeZone must default, not 500");
        assertEquals("UTC", body.getTimeZone());
        verify(scheduleStore).updateSchedule(eq("t1"), any());
    }

    /**
     * The other half, and the one that touches ownership: an absent userId was
     * stored as null rather than the scheduler placeholder. Ownership treats null
     * as unowned, so an editor updating their OWN schedule silently made it
     * writable by every other editor.
     */
    @Test
    void updateSchedule_withoutUserId_storesTheSchedulerPlaceholderNotNull() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("u1")).thenReturn(dreamSchedule("u1", "editor-1"));

        var body = makeCronSchedule("u1");
        body.setUserId(null);

        Response response = rest.updateSchedule("u1", body);

        assertEquals(200, response.getStatus());
        assertEquals("system:scheduler", body.getUserId(), "an omitted userId must not persist as null — null reads as unowned");
        verify(scheduleStore).updateSchedule(eq("u1"), any());
    }

    @Test
    void updateSchedule_ofOwnStoredSchedule_allowedForEditor() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("m1")).thenReturn(dreamSchedule("m1", "editor-1"));

        Response response = rest.updateSchedule("m1", dreamSchedule("m1", "editor-1"));

        assertEquals(200, response.getStatus());
        verify(scheduleStore).updateSchedule(eq("m1"), any());
    }

    @Test
    void updateSchedule_ofAnotherUsersStoredSchedule_allowedForAdmin() throws Exception {
        asAdmin("root");
        when(scheduleStore.readSchedule("v1")).thenReturn(dreamSchedule("v1", "victim-42"));

        Response response = rest.updateSchedule("v1", dreamSchedule("v1", "victim-42"));

        assertEquals(200, response.getStatus());
        verify(scheduleStore).updateSchedule(eq("v1"), any());
    }

    // --- PUT keeps the system fields a client did not send (UI High 5) ---

    /**
     * The Manager's schedule editor sends only the fields it knows. Metadata is
     * what selects a schedule's fire path, so an edit that dropped it turned a
     * dream, team-cadence or ingestion schedule into a chat schedule that messaged
     * the agent instead. Deserialized from JSON on purpose: "absent" for the
     * primitive allowSelfScheduling only exists at the JSON boundary.
     */
    @Test
    void updateSchedule_bodyOmittingSystemFields_keepsTheStoredOnes() throws Exception {
        asEditor("editor-1");
        var stored = dreamSchedule("k1", "editor-1");
        stored.setTenantId("tenant-a");
        stored.setAllowSelfScheduling(true);
        when(scheduleStore.readSchedule("k1")).thenReturn(stored);

        var body = new ObjectMapper().readValue("""
                {"name":"dream-k1","agentId":"agent-1","triggerType":"CRON","cronExpression":"0 4 * * *",
                 "userId":"editor-1","message":"hello","enabled":true}
                """, ScheduleConfiguration.class);

        Response response = rest.updateSchedule("k1", body);

        assertEquals(200, response.getStatus());
        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("k1"), written.capture());
        assertEquals(Map.of("dreamType", "dream_consolidation"), written.getValue().getMetadata(),
                "the fire path must survive an edit that did not echo the metadata");
        assertEquals("tenant-a", written.getValue().getTenantId());
        assertTrue(written.getValue().isAllowSelfScheduling(), "an omitted allowSelfScheduling must not reset to false");
        assertEquals("0 4 * * *", written.getValue().getCronExpression(), "the edit itself still applies");
    }

    /**
     * The race CodeRabbit raised on the Manager editor: it reads a schedule,
     * another operator disables it, and the editor's save sends the stale
     * {@code "enabled": true}. The PUT is a configuration edit and must leave the
     * switch alone — and must never reach for {@code setScheduleEnabled} to "apply"
     * the body's value. An omitted {@code enabled} deserializes to the model's
     * {@code true} default, so both shapes are covered.
     */
    @ParameterizedTest
    @ValueSource(strings = {",\"enabled\":true", ""})
    void updateSchedule_neverReEnablesAScheduleDisabledSinceTheCallerReadIt(String enabledField) throws Exception {
        asEditor("editor-1");
        var stored = dreamSchedule("dis1", "editor-1");
        stored.setEnabled(false);
        when(scheduleStore.readSchedule("dis1")).thenReturn(stored);

        var body = new ObjectMapper().readValue("""
                {"name":"dream-dis1","agentId":"agent-1","triggerType":"CRON","cronExpression":"0 4 * * *",
                 "userId":"editor-1","message":"hello"%s}
                """.formatted(enabledField), ScheduleConfiguration.class);
        assertTrue(body.isEnabled(), "precondition: the stale body claims enabled");

        assertEquals(200, rest.updateSchedule("dis1", body).getStatus());

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("dis1"), written.capture());
        assertFalse(written.getValue().isEnabled(), "the stored enabled=false must be carried over, not the body's true");
        verify(scheduleStore, never()).setScheduleEnabled(anyString(), anyBoolean(), any());
    }

    @Test
    void updateSchedule_bodySayingDisabled_doesNotDisableAnEnabledSchedule() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("en1")).thenReturn(dreamSchedule("en1", "editor-1"));

        var body = new ObjectMapper().readValue("""
                {"name":"dream-en1","agentId":"agent-1","triggerType":"CRON","cronExpression":"0 4 * * *",
                 "userId":"editor-1","message":"hello","enabled":false}
                """, ScheduleConfiguration.class);

        assertEquals(200, rest.updateSchedule("en1", body).getStatus());

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("en1"), written.capture());
        assertTrue(written.getValue().isEnabled(), "enabled changes only through /enable and /disable");
        verify(scheduleStore, never()).setScheduleEnabled(anyString(), anyBoolean(), any());
    }

    @Test
    void updateSchedule_bodyNamingSystemFields_setsThem() throws Exception {
        asEditor("editor-1");
        var stored = dreamSchedule("k2", "editor-1");
        stored.setTenantId("tenant-a");
        stored.setAllowSelfScheduling(true);
        when(scheduleStore.readSchedule("k2")).thenReturn(stored);

        var body = new ObjectMapper().readValue("""
                {"name":"dream-k2","agentId":"agent-1","triggerType":"CRON","cronExpression":"0 4 * * *",
                 "userId":"editor-1","message":"hello","enabled":true,
                 "metadata":{},"tenantId":"tenant-b","allowSelfScheduling":false}
                """, ScheduleConfiguration.class);

        Response response = rest.updateSchedule("k2", body);

        assertEquals(200, response.getStatus());
        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("k2"), written.capture());
        assertEquals(Map.of(), written.getValue().getMetadata(), "an explicit (empty) metadata is an edit, not an omission");
        assertEquals("tenant-b", written.getValue().getTenantId());
        assertFalse(written.getValue().isAllowSelfScheduling());
    }

    @Test
    void updateSchedule_explicitNullMetadata_clearsIt() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("k3")).thenReturn(dreamSchedule("k3", "editor-1"));

        var body = new ObjectMapper().readValue("""
                {"name":"dream-k3","agentId":"agent-1","triggerType":"CRON","cronExpression":"0 4 * * *",
                 "userId":"editor-1","message":"hello","enabled":true,"metadata":null}
                """, ScheduleConfiguration.class);

        Response response = rest.updateSchedule("k3", body);

        assertEquals(200, response.getStatus());
        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("k3"), written.capture());
        assertNull(written.getValue().getMetadata(), "an explicit null is a request to clear, not an omission");
    }

    // --- PUT on schedules another resource manages (review MAJOR 1) ---

    private static ScheduleConfiguration storedIngestionSchedule(String id) {
        var s = makeCronSchedule(id);
        s.setName(RagIngestionSchedules.scheduleName("kb-1", "src-1"));
        s.setUserId("system:scheduler");
        s.setAgentId(null);
        s.setMetadata(RagIngestionSchedules.metadata("kb-1", 1, "src-1"));
        return s;
    }

    /**
     * The bypass: a metadata-less PUT used to strip the ingestion marker (harmless
     * chat schedule); once the carry-over kept it, anyone with USE on some agent
     * and VIEW on the knowledge base could re-cron its crawl to every minute.
     */
    @Test
    void updateSchedule_ofStoredIngestionSchedule_isRefusedEvenWithoutMetadataInTheBody() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("ing1")).thenReturn(storedIngestionSchedule("ing1"));

        var body = new ObjectMapper().readValue("""
                {"name":"%s","agentId":"agent-1","triggerType":"CRON","cronExpression":"* * * * *","message":"x"}
                """.formatted(RagIngestionSchedules.scheduleName("kb-1", "src-1")), ScheduleConfiguration.class);

        Response response = rest.updateSchedule("ing1", body);

        assertEquals(409, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    @Test
    void updateSchedule_ofStoredIngestionSchedule_isRefusedForAdminsToo() throws Exception {
        asAdmin("root");
        when(scheduleStore.readSchedule("ing2")).thenReturn(storedIngestionSchedule("ing2"));

        Response response = rest.updateSchedule("ing2", makeCronSchedule("ing2"));

        assertEquals(409, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    private static ScheduleConfiguration storedCadenceSchedule(String id) {
        var s = makeCronSchedule(id);
        s.setUserId("system:scheduler");
        s.setMetadata(Map.of(TeamCadenceService.METADATA_TYPE_KEY, TeamCadenceService.METADATA_TYPE_CADENCE,
                TeamCadenceService.METADATA_GROUP_ID_KEY, "group-1", TeamCadenceService.METADATA_CADENCE_ID_KEY, "cad-1"));
        return s;
    }

    @Test
    void updateSchedule_ofStoredTeamCadence_withoutGroupEdit_isForbidden() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("tc1")).thenReturn(storedCadenceSchedule("tc1"));
        var guard = mock(ResourceAccessGuard.class);
        doThrow(new ForbiddenException("no")).when(guard).requireAccess(eq("group-1"), eq(AccessLevel.EDIT), anyString());
        setField(rest, "resourceAccessGuard", guard);

        assertThrows(ForbiddenException.class, () -> rest.updateSchedule("tc1", makeCronSchedule("tc1")));
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    @Test
    void updateSchedule_ofStoredTeamCadence_withGroupEdit_keepsTheCadenceMarker() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("tc2")).thenReturn(storedCadenceSchedule("tc2"));
        var guard = mock(ResourceAccessGuard.class);
        // EDIT on the group, answered consistently by both the throwing and the
        // non-throwing check (the latter decides who manages a system schedule under
        // workspace enforcement).
        when(guard.hasAccess("group-1", AccessLevel.EDIT)).thenReturn(true);
        setField(rest, "resourceAccessGuard", guard);

        Response response = rest.updateSchedule("tc2", makeCronSchedule("tc2"));

        assertEquals(200, response.getStatus());
        verify(guard).requireAccess("group-1", AccessLevel.EDIT, "group");
        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("tc2"), written.capture());
        assertTrue(TeamCadenceService.isTeamCadenceSchedule(written.getValue().getMetadata()));
    }

    private static Map<String, Object> lessonMarker(String groupId) {
        return Map.of(LessonConsolidationService.METADATA_TYPE_KEY, LessonConsolidationService.METADATA_TYPE_CONSOLIDATION,
                LessonConsolidationService.METADATA_GROUP_ID_KEY, groupId);
    }

    @Test
    void createSchedule_withTheLessonConsolidationMarker_isRefused_evenForAdmin() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(true);
        var s = makeCronSchedule(null);
        s.setMetadata(lessonMarker("victim-group"));

        Response response = rest.createSchedule(s);

        assertEquals(400, response.getStatus());
        assertTrue(String.valueOf(response.getEntity()).contains(LessonConsolidationService.METADATA_TYPE_KEY));
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void updateSchedule_turningAScheduleIntoALessonConsolidation_isRefused() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("plain1");
        stored.setUserId("editor-1");
        when(scheduleStore.readSchedule("plain1")).thenReturn(stored);
        var body = makeCronSchedule("plain1");
        body.setMetadata(lessonMarker("victim-group"));

        Response response = rest.updateSchedule("plain1", body);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    @Test
    void updateSchedule_ofStoredLessonConsolidation_withoutGroupEdit_isForbidden() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("lc1");
        stored.setUserId("editor-1");
        stored.setMetadata(lessonMarker("group-1"));
        when(scheduleStore.readSchedule("lc1")).thenReturn(stored);
        var guard = mock(ResourceAccessGuard.class);
        doThrow(new ForbiddenException("no")).when(guard).requireAccess(eq("group-1"), eq(AccessLevel.EDIT), anyString());
        setField(rest, "resourceAccessGuard", guard);

        assertThrows(ForbiddenException.class, () -> rest.updateSchedule("lc1", makeCronSchedule("lc1")));
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    @Test
    void updateSchedule_renamingALessonConsolidation_isRefused() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("lc2");
        stored.setName("lesson-consolidation-group-1");
        stored.setUserId("editor-1");
        stored.setMetadata(lessonMarker("group-1"));
        when(scheduleStore.readSchedule("lc2")).thenReturn(stored);
        var guard = mock(ResourceAccessGuard.class);
        when(guard.hasAccess("group-1", AccessLevel.EDIT)).thenReturn(true);
        setField(rest, "resourceAccessGuard", guard);
        var body = makeCronSchedule("lc2");
        body.setName("lesson-consolidation-group-2");
        body.setMetadata(lessonMarker("group-1"));

        Response response = rest.updateSchedule("lc2", body);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    @Test
    void enableSchedule_ofTheAuditCheckpointSchedule_requiresAdmin() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("cp1");
        // Owned by the caller, so the ordinary ownership check admits them and only the
        // checkpoint-specific admin check can refuse.
        stored.setUserId("editor-1");
        stored.setMetadata(AuditCheckpointSchedules.checkpointMetadata());
        when(scheduleStore.readSchedule("cp1")).thenReturn(stored);
        var guard = mock(ResourceAccessGuard.class);
        when(guard.isAdmin()).thenReturn(false);
        setField(rest, "resourceAccessGuard", guard);

        Response response = rest.enableSchedule("cp1");

        assertEquals(403, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    @Test
    void enableSchedule_ofTheLibraryReaperSchedule_requiresAdmin() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("lr1");
        // Owned by the caller: only the reaper-specific admin check can refuse, so an
        // editor cannot keep pushing the retention reaper's next fire back.
        stored.setUserId("editor-1");
        stored.setMetadata(DocumentLibrarySchedules.reaperMetadata());
        when(scheduleStore.readSchedule("lr1")).thenReturn(stored);
        var guard = mock(ResourceAccessGuard.class);
        when(guard.isAdmin()).thenReturn(false);
        setField(rest, "resourceAccessGuard", guard);

        Response response = rest.enableSchedule("lr1");

        assertEquals(403, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    @Test
    void fireNow_ofTheLibraryReaperSchedule_requiresAdmin() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("lr2");
        // Owned by the caller: only the reaper-specific admin check can refuse. A fire
        // runs a deployment-wide retention pass.
        stored.setUserId("editor-1");
        stored.setMetadata(DocumentLibrarySchedules.reaperMetadata());
        when(scheduleStore.readSchedule("lr2")).thenReturn(stored);
        var guard = mock(ResourceAccessGuard.class);
        when(guard.isAdmin()).thenReturn(false);
        setField(rest, "resourceAccessGuard", guard);

        Response response = rest.fireNow("lr2");

        assertEquals(403, response.getStatus());
        assertEquals("Firing the document library reaper schedule requires eddi-admin.", response.getEntity());
    }

    @Test
    void fireNow_lessonConsolidation_withoutGroupEdit_isForbidden_evenForItsCreator() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("lc3");
        stored.setUserId("editor-1");
        stored.setMetadata(lessonMarker("group-1"));
        when(scheduleStore.readSchedule("lc3")).thenReturn(stored);
        var guard = mock(ResourceAccessGuard.class);
        doThrow(new ForbiddenException("no")).when(guard).requireAccess(eq("group-1"), eq(AccessLevel.EDIT), anyString());
        setField(rest, "resourceAccessGuard", guard);

        assertThrows(ForbiddenException.class, () -> rest.fireNow("lc3"));
        verify(pollerService, never()).claimForManualFire(any());
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_lessonConsolidation_namingNoGroup_isABadRequest() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("lc4");
        stored.setUserId("editor-1");
        stored.setMetadata(Map.of(LessonConsolidationService.METADATA_TYPE_KEY, LessonConsolidationService.METADATA_TYPE_CONSOLIDATION));
        when(scheduleStore.readSchedule("lc4")).thenReturn(stored);

        Response response = rest.fireNow("lc4");

        assertEquals(400, response.getStatus());
        verify(pollerService, never()).claimForManualFire(any());
    }

    @Test
    void allowSelfSchedulingProvidedMarker_neverReachesJson() throws Exception {
        var schedule = new ScheduleConfiguration();
        schedule.setAllowSelfScheduling(true);

        String json = new ObjectMapper().writeValueAsString(schedule);

        assertTrue(json.contains("\"allowSelfScheduling\":true"), json);
        assertFalse(json.contains("Provided") || json.contains("hasAllowSelfScheduling"), json);
    }

    @Test
    void fireNow_scheduleActingAsAnotherUser_forbiddenForEditor() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("d1")).thenReturn(dreamSchedule("d1", "victim-42"));

        Response response = rest.fireNow("d1");

        assertEquals(403, response.getStatus());
        // The destructive dispatch must never be reached.
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_scheduleActingAsAnotherUser_allowedForAdmin() throws Exception {
        asAdmin("root");
        when(scheduleStore.readSchedule("d1")).thenReturn(dreamSchedule("d1", "victim-42"));
        when(fireExecutor.fire(any(), any(), anyInt()))
                .thenReturn(new ScheduleFireLog(
                        "log-d1", "d1", "fire-1", null, Instant.now(), Instant.now(),
                        FireStatus.COMPLETED.name(), "n1", null, null, 1, 0.0));

        Response response = rest.fireNow("d1");

        assertEquals(200, response.getStatus());
        verify(fireExecutor).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_scheduleActingAsSelf_allowedForEditor() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("d2")).thenReturn(dreamSchedule("d2", "editor-1"));
        when(fireExecutor.fire(any(), any(), anyInt()))
                .thenReturn(new ScheduleFireLog(
                        "log-d2", "d2", "fire-1", null, Instant.now(), Instant.now(),
                        FireStatus.COMPLETED.name(), "n1", null, null, 1, 0.0));

        Response response = rest.fireNow("d2");

        assertEquals(200, response.getStatus());
        verify(fireExecutor).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_systemSchedulerSchedule_stillFiresForEditor() throws Exception {
        asEditor("editor-1");
        var schedule = makeCronSchedule("r2");
        schedule.setUserId("system:scheduler");
        when(scheduleStore.readSchedule("r2")).thenReturn(schedule);
        when(fireExecutor.fire(any(), any(), anyInt()))
                .thenReturn(new ScheduleFireLog(
                        "log-r2", "r2", "fire-1", null, Instant.now(), Instant.now(),
                        FireStatus.COMPLETED.name(), "n1", "conv-1", null, 1, 0.0));

        Response response = rest.fireNow("r2");

        assertEquals(200, response.getStatus());
        verify(fireExecutor).fire(any(), any(), anyInt());
    }

    // --- Manual fire: claim, then release through the state machine ---

    /**
     * A manual fire used to run with no claim at all, so it could execute
     * concurrently with the poller's own fire of the same schedule — and with
     * conversationStrategy=persistent both pushed a turn into the SAME
     * conversation.
     */
    @Test
    void fireNow_claimsBeforeFiringAndReleasesAfterwards() throws Exception {
        var schedule = makeCronSchedule("f1");
        when(scheduleStore.readSchedule("f1")).thenReturn(schedule);
        var fireLog = fireLog("f1", FireStatus.COMPLETED.name());
        when(fireExecutor.fire(any(), any(), anyInt())).thenReturn(fireLog);

        Response response = rest.fireNow("f1");

        assertEquals(200, response.getStatus());
        var inOrder = inOrder(pollerService, fireExecutor);
        inOrder.verify(pollerService).claimForManualFire(schedule);
        inOrder.verify(fireExecutor).fire(eq(schedule), any(), anyInt());
        inOrder.verify(pollerService).recordManualFireOutcome(schedule, fireLog);
    }

    @Test
    void fireNow_refusedClaimIsAConflictNotAServerError() throws Exception {
        when(scheduleStore.readSchedule("f2")).thenReturn(makeCronSchedule("f2"));
        when(pollerService.claimForManualFire(any())).thenReturn(false);

        Response response = rest.fireNow("f2");

        assertEquals(409, response.getStatus());
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    /** A manual fire that throws must still release the claim. */
    @Test
    void fireNow_fireThrows_stillReleasesTheClaim() throws Exception {
        var schedule = makeCronSchedule("f3");
        when(scheduleStore.readSchedule("f3")).thenReturn(schedule);
        when(fireExecutor.fire(any(), any(), anyInt())).thenThrow(new RuntimeException("boom"));

        assertThrows(InternalServerErrorException.class, () -> rest.fireNow("f3"));

        verify(pollerService).recordManualFireOutcome(schedule, null);
    }

    /**
     * A refused claim is not always "someone else is firing it". {@code tryClaim}
     * accepts only PENDING, FAILED-and-due and a CLAIMED row with an expired lease,
     * so a dead-lettered schedule is refused too — and it is one of the states an
     * operator presses "Fire now" from. Answering it with "already being fired" is
     * factually wrong and hides {@code /retry}, the endpoint that would actually
     * help.
     */
    @Test
    void fireNow_deadLetteredScheduleSaysSoInsteadOfClaimingSomeoneIsFiringIt() throws Exception {
        var schedule = makeCronSchedule("f4");
        schedule.setFireStatus(FireStatus.DEAD_LETTERED);
        schedule.setFailCount(5);
        when(scheduleStore.readSchedule("f4")).thenReturn(schedule);
        when(pollerService.claimForManualFire(any())).thenReturn(false);

        Response response = rest.fireNow("f4");

        assertEquals(409, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("dead-lettered"), "expected the dead-letter reason, got: " + body);
        assertTrue(body.contains("/retry"), "expected the retry endpoint to be named, got: " + body);
        assertFalse(body.contains("already being fired"),
                "a dead-lettered schedule is not being fired by anyone: " + body);
    }

    /**
     * Same defect, the other refused state: a FAILED schedule whose retry backoff
     * has not elapsed.
     * <p>
     * The message must also point somewhere that WORKS. It used to name
     * {@code POST /retry}, but {@code requeueDeadLetter} filters on
     * {@code fireStatus=DEAD_LETTERED} on both backends, so a FAILED schedule sent
     * there gets a 404 "not found or not dead-lettered" — sending the operator
     * hunting for something that does not exist, which is the very thing this
     * message was rewritten to stop. {@code setScheduleEnabled} clears fireStatus,
     * failCount and nextRetryAt unconditionally, so {@code /enable} is the endpoint
     * that actually recovers it.
     */
    @Test
    void fireNow_failedScheduleInBackoffPointsAtAnEndpointThatCanRecoverIt() throws Exception {
        var schedule = makeCronSchedule("f5");
        schedule.setFireStatus(FireStatus.FAILED);
        schedule.setFailCount(2);
        schedule.setNextRetryAt(Instant.parse("2099-01-01T00:00:00Z"));
        when(scheduleStore.readSchedule("f5")).thenReturn(schedule);
        when(pollerService.claimForManualFire(any())).thenReturn(false);

        Response response = rest.fireNow("f5");

        assertEquals(409, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("FAILED"), "expected the FAILED state to be named, got: " + body);
        assertTrue(body.contains("2099-01-01T00:00:00Z"),
                "expected the pending retry time, got: " + body);
        assertTrue(body.contains("/enable"),
                "a FAILED schedule is recovered through /enable, not /retry: " + body);
        assertFalse(body.contains("/retry"),
                "/retry accepts only DEAD_LETTERED and would answer 404 here: " + body);
        assertFalse(body.contains("already being fired"),
                "a schedule waiting out its backoff is not being fired by anyone: " + body);
    }

    /**
     * The retry time is optional in that message. A FAILED schedule whose
     * {@code nextRetryAt} was never written — an older row, or one whose
     * {@code markFailed} did not land — must not produce a dangling "(next retry at
     * null)"; the recovery instruction is the part that has to survive.
     */
    @Test
    void fireNow_failedScheduleWithNoRetryTime_omitsTheParentheticalInsteadOfSayingNull() throws Exception {
        var schedule = makeCronSchedule("f5b");
        schedule.setFireStatus(FireStatus.FAILED);
        schedule.setFailCount(2);
        schedule.setNextRetryAt(null);
        when(scheduleStore.readSchedule("f5b")).thenReturn(schedule);
        when(pollerService.claimForManualFire(any())).thenReturn(false);

        Response response = rest.fireNow("f5b");

        assertEquals(409, response.getStatus());
        String body = (String) response.getEntity();
        assertFalse(body.contains("next retry at"),
                "with no retry time recorded there is nothing to report: " + body);
        assertFalse(body.contains("null"), "a missing instant must not be printed: " + body);
        assertTrue(body.contains("/enable"), body);
    }

    /**
     * A store failure while claiming is a 500, not a 409.
     * <p>
     * {@code claimSchedule} swallowed every exception and returned false, which
     * {@code fireNow} maps to "already being fired (claimed by another instance or
     * the poller)" — a statement about the cluster that nothing had checked, handed
     * to an operator during a database blip. It also bumped
     * {@code eddi.schedule.claim.conflict}, the metric operators are told means
     * instances racing for the same schedule.
     */
    @Test
    void fireNow_storeFailureWhileClaiming_isAServerErrorNotAConflict() throws Exception {
        var schedule = makeCronSchedule("f7");
        when(scheduleStore.readSchedule("f7")).thenReturn(schedule);
        when(pollerService.claimForManualFire(any()))
                .thenThrow(new IResourceStore.ResourceStoreException("db down"));

        assertThrows(InternalServerErrorException.class, () -> rest.fireNow("f7"));

        verify(fireExecutor, never()).fire(any(), anyString(), anyInt());
    }

    /** A genuinely CLAIMED schedule keeps the original wording. */
    @Test
    void fireNow_claimedScheduleStillSaysItIsAlreadyBeingFired() throws Exception {
        var schedule = makeCronSchedule("f6");
        schedule.setFireStatus(FireStatus.CLAIMED);
        when(scheduleStore.readSchedule("f6")).thenReturn(schedule);
        when(pollerService.claimForManualFire(any())).thenReturn(false);

        Response response = rest.fireNow("f6");

        assertEquals(409, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("already being fired"));
    }

    /**
     * The attempt number of a manual fire is the attempt it actually is, not a
     * constant 1.
     * <p>
     * {@code fireNow} passed a literal 1, so a schedule already on its third failed
     * attempt logged a manual retry as "attempt 1" — the fire log then read as a
     * fresh first try and gave no hint that this schedule had been failing. Every
     * other assertion in this class uses {@code anyInt()}, and the one place a
     * concrete number was stubbed used a schedule with failCount 0, where the old
     * constant and the new expression are indistinguishable. This uses a non-zero
     * failCount, which is the whole point of the change.
     */
    @Test
    void fireNow_attemptNumberContinuesTheFailureSequence() throws Exception {
        var schedule = makeCronSchedule("f7");
        schedule.setFailCount(3);
        when(scheduleStore.readSchedule("f7")).thenReturn(schedule);
        when(fireExecutor.fire(any(), any(), anyInt())).thenReturn(fireLog("f7", FireStatus.COMPLETED.name()));

        assertEquals(200, rest.fireNow("f7").getStatus());

        verify(fireExecutor).fire(eq(schedule), any(), eq(4));
        verify(fireExecutor, never()).fire(any(), any(), eq(1));
    }

    /**
     * The claim release must not run under a set interrupt flag.
     * <p>
     * {@code ScheduleFireExecutor.fire} deliberately re-asserts an interrupt that a
     * blocking call inside it consumed, so on the interrupted path — client
     * disconnect, shutdown, RESTEasy cancellation — {@code fireNow}'s finally block
     * runs with the flag set. The synchronous Mongo driver then throws
     * {@code MongoInterruptedException} on connection checkout, and
     * {@code recordManualFireOutcome} swallows it: the claim is never released and
     * {@code failCount} never increments, which is exactly the leak the finally
     * exists to prevent, self-healing only once the lease expires.
     * {@code SchedulePollerService.fireClaimedSchedule} parks the flag around its
     * identical bookkeeping; this path has to do the same — and restore it
     * afterwards, or the cancellation signal is lost instead.
     */
    @Test
    void fireNow_interruptedFire_releasesTheClaimWithTheFlagParkedThenRestoresIt() throws Exception {
        var schedule = makeCronSchedule("f8");
        when(scheduleStore.readSchedule("f8")).thenReturn(schedule);
        // Mirror ScheduleFireExecutor.restoreInterrupt: the flag is set when fire()
        // returns on the interrupted path.
        when(fireExecutor.fire(any(), any(), anyInt())).thenAnswer(inv -> {
            Thread.currentThread().interrupt();
            return fireLog("f8", FireStatus.FAILED.name());
        });
        var flagDuringRelease = new AtomicBoolean(true);
        doAnswer(inv -> {
            flagDuringRelease.set(Thread.currentThread().isInterrupted());
            return null;
        }).when(pollerService).recordManualFireOutcome(any(), any());

        try {
            rest.fireNow("f8");

            assertFalse(flagDuringRelease.get(),
                    "the bookkeeping write must not run under a set interrupt flag — the sync Mongo "
                            + "driver throws MongoInterruptedException on connection checkout and the claim leaks");
            assertTrue(Thread.currentThread().isInterrupted(),
                    "the interrupt must be re-asserted afterwards, or the cancellation signal is swallowed");
        } finally {
            Thread.interrupted(); // never leak a set flag into the next test
        }
    }

    // --- Update: a store failure must not silently un-claim a running fire ---

    /**
     * A store failure while reading the stored schedule must ABORT the update.
     * <p>
     * The carry-over used to swallow every exception from {@code readSchedule} and
     * return, after which the PUT went ahead with the body's own values — and
     * {@code applyDefaults} has already stamped {@code fireStatus = PENDING} onto
     * the body. That was the mid-fire un-claim the carry-over exists to prevent,
     * reintroduced by nothing worse than a transient store blip. Only NOT-FOUND may
     * be shrugged off (the store's own update is about to surface the 404).
     */
    @Test
    void update_storeFailureWhileReadingTheStoredScheduleAbortsInsteadOfUnClaiming() throws Exception {
        when(scheduleStore.readSchedule("u9")).thenThrow(new IResourceStore.ResourceStoreException("db down"));

        var body = makeCronSchedule("u9");
        body.setFireStatus(null);
        body.setUserId("system:scheduler");

        Response response = rest.updateSchedule("u9", body);

        assertEquals(500, response.getStatus(), "an unreadable schedule must deny the update, not proceed blind");
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    /**
     * Every guard on the PUT path plus the carry-over shares ONE read.
     * <p>
     * There used to be three — {@code requireAdminForHitl}, the stored-owner guard
     * and the carry-over each issued their own — so the fields carried over came
     * from a different query than the one the guards judged, and the unit tests had
     * to stub the reads in call order (breaking whenever a guard moved). Asserting
     * the count pins the property rather than the sequence.
     */
    @Test
    void update_readsTheStoredScheduleExactlyOnce() throws Exception {
        var stored = makeCronSchedule("u10");
        stored.setUserId("system:scheduler");
        when(scheduleStore.readSchedule("u10")).thenReturn(stored);

        var body = makeCronSchedule("u10");
        body.setUserId("system:scheduler");

        assertEquals(200, rest.updateSchedule("u10", body).getStatus());

        verify(scheduleStore, times(1)).readSchedule("u10");
    }

    /**
     * The PUT must not carry the fire lifecycle across at all.
     * <p>
     * Copying {@code fireStatus}/{@code failCount} from a read made the update a
     * read-modify-write over live state: a carry-over that observed PENDING,
     * followed by a poller {@code tryClaim} before the UPDATE landed, wrote PENDING
     * back over the fresh claim. Narrowing a race is not closing it — the two
     * fields are now out of both stores' update statements, and the REST layer must
     * not put them back.
     */
    @Test
    void update_doesNotCarryTheFireLifecycleOntoTheBody() throws Exception {
        var stored = makeCronSchedule("u11");
        stored.setUserId("system:scheduler");
        stored.setFireStatus(FireStatus.CLAIMED);
        stored.setFailCount(3);
        stored.setClaimedBy("instance-7");
        stored.setLastFired(Instant.parse("2026-01-01T00:00:00Z"));
        when(scheduleStore.readSchedule("u11")).thenReturn(stored);

        var body = makeCronSchedule("u11");
        body.setUserId("system:scheduler");

        rest.updateSchedule("u11", body);

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("u11"), written.capture());
        assertEquals("instance-7", written.getValue().getClaimedBy(), "the claim record must still be preserved");
        assertEquals(Instant.parse("2026-01-01T00:00:00Z"), written.getValue().getLastFired(),
                "fire history must still be preserved");
        assertNotEquals(FireStatus.CLAIMED, written.getValue().getFireStatus(),
                "fireStatus must not be carried over — the stores no longer write it, and copying it here "
                        + "would reintroduce the read-modify-write");
        assertEquals(0, written.getValue().getFailCount(), "failCount must not be carried over either");
    }

    /**
     * The due time of a run in flight, retrying or dead-lettered names that run
     * ({@code ScheduleFireExecutor.runIdOf}), and the STORE keeps it, in the same
     * write, judged on the row's status when the write lands. The REST layer must
     * not put the due time it read into the body: when the run completed between
     * that read and the write, the row is PENDING by then, the store accepts the
     * body's value, and the completed occurrence's due time - in the past - is
     * armed again, so the next poll fires it a second time (with
     * {@code conversationStrategy=new} into a fresh conversation, past the
     * idempotency check). The body carries the newly computed time whatever status
     * was read.
     */
    @ParameterizedTest
    @EnumSource(value = FireStatus.class, names = {"CLAIMED", "FAILED", "DEAD_LETTERED"})
    void update_ofAnUnresolvedRun_passesTheNewTimeAndLeavesTheKeepToTheStore(FireStatus status) throws Exception {
        Instant due = Instant.parse("2026-01-01T09:00:00Z");
        var stored = makeCronSchedule("u-run");
        stored.setUserId("system:scheduler");
        stored.setNextFire(due);
        stored.setFireStatus(status);
        when(scheduleStore.readSchedule("u-run")).thenReturn(stored);

        var body = makeCronSchedule("u-run");
        body.setUserId("system:scheduler");
        body.setCronExpression("*/5 * * * *");
        body.setMessage("edited");

        Instant before = Instant.now();
        assertEquals(200, rest.updateSchedule("u-run", body).getStatus());

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("u-run"), written.capture());
        assertNotEquals(due, written.getValue().getNextFire(),
                "the due time read before the write must not be written back: the run may complete in between");
        assertTrue(written.getValue().getNextFire().isAfter(before), "the body carries the time computed from the edit");
        assertEquals("edited", written.getValue().getMessage(), "the rest of the edit still applies");
    }

    /**
     * The interleaving itself: the PUT reads the row CLAIMED, the fire completes
     * and re-arms it at its next occurrence, and only then does the PUT write. What
     * reaches the store is the edit's own time, never the completed run's due time.
     */
    @Test
    void update_whenTheRunCompletesBetweenTheReadAndTheWrite_neverReArmsTheCompletedOccurrence() throws Exception {
        Instant completedDue = Instant.now().minusSeconds(30);
        var stored = makeCronSchedule("u-race");
        stored.setUserId("system:scheduler");
        stored.setNextFire(completedDue);
        stored.setFireStatus(FireStatus.CLAIMED);
        when(scheduleStore.readSchedule("u-race")).thenReturn(stored);

        var body = makeCronSchedule("u-race");
        body.setUserId("system:scheduler");

        assertEquals(200, rest.updateSchedule("u-race", body).getStatus());

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("u-race"), written.capture());
        assertTrue(written.getValue().getNextFire().isAfter(completedDue),
                "a PENDING row accepts the body's nextFire, so it must never be the completed occurrence's: "
                        + written.getValue().getNextFire());
    }

    /**
     * {@code /dismiss} re-arms from the timing stored when it writes. An edit that
     * lands between its read and its write makes the conditional write match
     * nothing; the dismissal reads the row again and re-arms from the edit.
     */
    @Test
    void dismiss_whenTheTimingIsEditedBetweenTheReadAndTheWrite_reArmsFromTheEdit() throws Exception {
        var before = makeCronSchedule("dl-1");
        before.setFireStatus(FireStatus.DEAD_LETTERED);
        before.setCronExpression("0 9 * * *");
        var edited = makeCronSchedule("dl-1");
        edited.setFireStatus(FireStatus.DEAD_LETTERED);
        edited.setCronExpression("*/5 * * * *");
        // The ownership guard reads first, then the first attempt; the retry reads the
        // edit.
        when(scheduleStore.readSchedule("dl-1")).thenReturn(before, before, edited);
        when(scheduleStore.dismissDeadLetterIfTimingUnchanged(eq("dl-1"), any(), eq(ScheduleTiming.of(before)), any())).thenReturn(false);
        when(scheduleStore.dismissDeadLetterIfTimingUnchanged(eq("dl-1"), any(), eq(ScheduleTiming.of(edited)), any())).thenReturn(true);

        assertEquals(200, rest.dismissDeadLetter("dl-1").getStatus());

        ArgumentCaptor<Instant> rearmed = ArgumentCaptor.forClass(Instant.class);
        verify(scheduleStore).dismissDeadLetterIfTimingUnchanged(eq("dl-1"), any(), eq(ScheduleTiming.of(before)), any());
        verify(scheduleStore).dismissDeadLetterIfTimingUnchanged(eq("dl-1"), rearmed.capture(), eq(ScheduleTiming.of(edited)), any());
        assertTrue(rearmed.getValue().isBefore(Instant.now().plusSeconds(301)),
                "re-armed from the edited */5 cron, not the daily one it read first: " + rearmed.getValue());
        verify(scheduleStore, never()).dismissDeadLetter(anyString(), any());
    }

    /** A row requeued between the dismissal's reads is no longer dismissed: 409. */
    @Test
    void dismiss_whenTheRowLeavesDeadLetteredOnTheReRead_isAConflict() throws Exception {
        var before = makeCronSchedule("dl-2");
        before.setFireStatus(FireStatus.DEAD_LETTERED);
        var requeued = makeCronSchedule("dl-2");
        requeued.setFireStatus(FireStatus.PENDING);
        when(scheduleStore.readSchedule("dl-2")).thenReturn(before, before, requeued);
        when(scheduleStore.dismissDeadLetterIfTimingUnchanged(eq("dl-2"), any(), any(), any())).thenReturn(false);

        assertEquals(409, rest.dismissDeadLetter("dl-2").getStatus());
        verify(scheduleStore, times(1)).dismissDeadLetterIfTimingUnchanged(eq("dl-2"), any(), eq(ScheduleTiming.of(before)), any());
        verify(scheduleStore, never()).dismissDeadLetter(anyString(), any());
    }

    /**
     * {@code /enable} re-arms from the timing stored when it writes, like /dismiss.
     */
    @Test
    void enable_whenTheTimingIsEditedBetweenTheReadAndTheWrite_reArmsFromTheEdit() throws Exception {
        var before = makeCronSchedule("en-1");
        before.setFireStatus(FireStatus.FAILED);
        before.setCronExpression(null);
        before.setOneTimeAt("2099-01-01T00:00:00Z");
        var edited = makeCronSchedule("en-1");
        edited.setFireStatus(FireStatus.FAILED);
        edited.setCronExpression(null);
        edited.setOneTimeAt("2098-06-01T00:00:00Z");
        when(scheduleStore.readSchedule("en-1")).thenReturn(before, before, edited);
        when(scheduleStore.enableIfTimingUnchanged(eq("en-1"), any(), eq(ScheduleTiming.of(before)), any())).thenReturn(false);
        when(scheduleStore.enableIfTimingUnchanged(eq("en-1"), any(), eq(ScheduleTiming.of(edited)), any())).thenReturn(true);

        assertEquals(200, rest.enableSchedule("en-1").getStatus());

        verify(scheduleStore).enableIfTimingUnchanged(eq("en-1"), eq(Instant.parse("2099-01-01T00:00:00Z")), eq(ScheduleTiming.of(before)), any());
        verify(scheduleStore).enableIfTimingUnchanged(eq("en-1"), eq(Instant.parse("2098-06-01T00:00:00Z")), eq(ScheduleTiming.of(edited)), any());
        verify(scheduleStore, never()).setScheduleEnabled(anyString(), anyBoolean(), any());
    }

    /**
     * An edit between every read and write: nothing computed from a timing that is
     * no longer stored is written, and the caller gets a 409 it can repeat. (The
     * last attempt used to write unconditionally - a nextFire from the timing it
     * read, over whatever an edit had stored since - and answer 200.)
     */
    @Test
    void enable_whenEveryConditionalWriteMisses_isAConflictAndWritesNothing() throws Exception {
        var s = makeCronSchedule("en-2");
        s.setFireStatus(FireStatus.DEAD_LETTERED);
        when(scheduleStore.readSchedule("en-2")).thenReturn(s);
        when(scheduleStore.enableIfTimingUnchanged(eq("en-2"), any(), any(), any())).thenReturn(false);

        assertEquals(409, rest.enableSchedule("en-2").getStatus());

        verify(scheduleStore, times(3)).enableIfTimingUnchanged(eq("en-2"), any(), any(), any());
        verify(scheduleStore, never()).setScheduleEnabled(anyString(), anyBoolean(), any());
    }

    /**
     * The same for /dismiss: a timing still changing after every attempt is a 409.
     */
    @Test
    void dismiss_whenEveryConditionalWriteMisses_isAConflictAndWritesNothing() throws Exception {
        var s = makeCronSchedule("dl-3");
        s.setFireStatus(FireStatus.DEAD_LETTERED);
        when(scheduleStore.readSchedule("dl-3")).thenReturn(s);
        when(scheduleStore.dismissDeadLetterIfTimingUnchanged(eq("dl-3"), any(), any(), any())).thenReturn(false);

        assertEquals(409, rest.dismissDeadLetter("dl-3").getStatus());

        verify(scheduleStore, times(3)).dismissDeadLetterIfTimingUnchanged(eq("dl-3"), any(), any(), any());
        verify(scheduleStore, never()).dismissDeadLetter(anyString(), any());
    }

    @Test
    void update_ofAPendingSchedule_stillReArmsItFromTheEditedTiming() throws Exception {
        Instant old = Instant.parse("2026-01-01T09:00:00Z");
        var stored = makeCronSchedule("u-pend");
        stored.setUserId("system:scheduler");
        stored.setNextFire(old);
        stored.setFireStatus(FireStatus.PENDING);
        when(scheduleStore.readSchedule("u-pend")).thenReturn(stored);

        var body = makeCronSchedule("u-pend");
        body.setUserId("system:scheduler");
        body.setCronExpression("*/5 * * * *");

        rest.updateSchedule("u-pend", body);

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("u-pend"), written.capture());
        assertNotNull(written.getValue().getNextFire());
        assertTrue(written.getValue().getNextFire().isAfter(old), "a PENDING schedule is re-armed from its edited cron");
    }

    // --- Validation: client mistakes are 400, not 500 ---

    /**
     * {@code Instant.parse} throws {@link java.time.format.DateTimeParseException},
     * which is a {@code DateTimeException} and NOT an
     * {@code IllegalArgumentException} — so it slipped past the 400 handler and
     * surfaced as a 500 "Failed to create schedule", with a stack trace, for a
     * typo.
     */
    @Test
    void create_malformedOneTimeAt_isBadRequestNotServerError() throws Exception {
        var s = makeCronSchedule("bad-1");
        s.setCronExpression(null);
        s.setOneTimeAt("2026-09-03 10:00"); // not ISO-8601

        Response response = rest.createSchedule(s);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).createSchedule(any());
    }

    /** An empty POST body deserializes to null; dereferencing it produced a 500. */
    @Test
    void create_nullBody_isBadRequestNotServerError() {
        Response response = rest.createSchedule(null);

        assertEquals(400, response.getStatus());
    }

    /**
     * A syntactically valid cron that can never match (February 30th) made
     * CronParser throw {@code IllegalStateException}, which is not an
     * {@code IllegalArgumentException} and so escaped as a 500.
     */
    @Test
    void create_unsatisfiableCron_isBadRequestNotServerError() throws Exception {
        var s = makeCronSchedule("bad-2");
        s.setCronExpression("0 0 30 2 *");

        Response response = rest.createSchedule(s);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).createSchedule(any());
    }

    // --- createdBy ---

    /**
     * createdBy exists to answer "who created this schedule" when a rogue one keeps
     * starting conversations. Nothing on this path ever set it, so every schedule
     * created through the public API had it null.
     */
    @Test
    void create_stampsCreatedByFromTheAuthenticatedCaller() throws Exception {
        asEditor("alice");
        when(scheduleStore.createSchedule(any())).thenReturn("new-id");

        rest.createSchedule(makeCronSchedule(null));

        var captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createSchedule(captor.capture());
        assertEquals("alice", captor.getValue().getCreatedBy());
    }

    // --- Update preserves provenance and the fire lifecycle ---

    /**
     * A PUT edits configuration; it must not rewrite provenance or the fire
     * lifecycle. Both are absent from the normal request shape, so taking them from
     * the body nulled createdAt/createdBy/lastFired and reset the state of a fire
     * that was still running — re-opening its claim.
     */
    @Test
    void update_carriesOverProvenanceAndClaimStateFromTheStoredSchedule() throws Exception {
        var stored = makeCronSchedule("u1");
        Instant createdAt = Instant.now().minusSeconds(86400);
        stored.setCreatedAt(createdAt);
        stored.setCreatedBy("alice");
        stored.setLastFired(Instant.now().minusSeconds(600));
        stored.setFireStatus(FireStatus.CLAIMED);
        stored.setClaimedBy("node-7");
        stored.setFailCount(2);
        stored.setPersistentConversationId("conv-keep");
        when(scheduleStore.readSchedule("u1")).thenReturn(stored);

        var body = makeCronSchedule("u1"); // the normal PUT shape: no audit fields
        body.setName("renamed");
        rest.updateSchedule("u1", body);

        var captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("u1"), captor.capture());
        ScheduleConfiguration persisted = captor.getValue();
        assertEquals("renamed", persisted.getName(), "the editable fields must still be applied");
        assertEquals(createdAt, persisted.getCreatedAt());
        assertEquals("alice", persisted.getCreatedBy());
        assertNotNull(persisted.getLastFired());
        assertEquals("node-7", persisted.getClaimedBy());
        assertEquals("conv-keep", persisted.getPersistentConversationId());
        // fireStatus and failCount are deliberately NOT carried over any more — the
        // stores no longer write them at all, so copying them here would only
        // reintroduce the read-modify-write. See
        // update_doesNotCarryTheFireLifecycleOntoTheBody.
    }

    // --- Enable re-arms a one-shot ---

    /**
     * computeNextFireForSchedule handled only HEARTBEAT and cron and fell through
     * to null for a one-shot. Both stores skip the re-arm when nextFire is null, so
     * enable answered 200, the row read back enabled=true, and nextFire stayed NULL
     * — which findDueSchedules can never match on either backend. The schedule sat
     * enabled-but-dead forever, with no error anywhere.
     */
    @Test
    void enable_oneShotSchedule_isArmedWithANonNullNextFire() throws Exception {
        var oneShot = makeCronSchedule("os1");
        oneShot.setCronExpression(null);
        oneShot.setOneTimeAt(Instant.now().minusSeconds(3600).toString()); // already fired
        oneShot.setEnabled(false);
        when(scheduleStore.enableIfTimingUnchanged(eq("os1"), any(), any(), any())).thenReturn(true);
        when(scheduleStore.readSchedule("os1")).thenReturn(oneShot);

        Response response = rest.enableSchedule("os1");

        assertEquals(200, response.getStatus());
        var nextFire = ArgumentCaptor.forClass(Instant.class);
        verify(scheduleStore).enableIfTimingUnchanged(eq("os1"), nextFire.capture(), any(), any());
        assertNotNull(nextFire.getValue(), "a re-enabled one-shot with a null nextFire can never be claimed again");
    }

    /**
     * A stored row with nothing to arm to — no cron, no heartbeat interval, no
     * one-shot instant — must still be enabled, with a null nextFire. The store's
     * contract is that enabling clears the failure state whether or not a nextFire
     * was computed; refusing here, or inventing an instant, would either strand a
     * recoverable schedule or arm one with no cadence to fire on.
     * <p>
     * This is the case that pins the NULL half of the re-arm's one-shot guard.
     * {@code computeRearmNextFire} reaches {@code getOneTimeAt()} on every schedule
     * with no recurrence, so a guard that tested only for blankness would
     * dereference null here and turn a plain enable into a 500 — its blank half is
     * pinned by
     * {@link #enable_blankCronAndBlankOneTimeAt_areTreatedAsAbsentNotAsValues}.
     */
    @Test
    void enable_scheduleWithNoCadenceAtAll_isStillEnabledWithANullNextFire() throws Exception {
        var orphan = makeCronSchedule("no-cadence");
        orphan.setCronExpression(null);
        orphan.setOneTimeAt(null);
        orphan.setHeartbeatIntervalSeconds(null);
        when(scheduleStore.enableIfTimingUnchanged(eq("no-cadence"), any(), any(), any())).thenReturn(true);
        when(scheduleStore.readSchedule("no-cadence")).thenReturn(orphan);

        Response response = assertDoesNotThrow(() -> rest.enableSchedule("no-cadence"),
                "a schedule with no cadence is ordinary input, not a server error");

        assertEquals(200, response.getStatus());
        var nextFire = ArgumentCaptor.forClass(Instant.class);
        verify(scheduleStore).enableIfTimingUnchanged(eq("no-cadence"), nextFire.capture(), any(), any());
        assertNull(nextFire.getValue(),
                "nothing to arm to means no nextFire — inventing one arms a schedule with no cadence to fire on");
    }

    /**
     * A BLANK cron or oneTimeAt is as absent as a null one, and the distinction is
     * not academic: a JSON body that sends {@code ""} for a field it is not using
     * stores an empty string, and treating that as a real value hands
     * {@code CronParser}/{@code Instant.parse} an empty input, which throws and
     * turns a plain enable into a 500.
     * <p>
     * Blankness is only meaningful as a DISCRIMINATOR, so both sides are asserted
     * on the same field: a blank {@code oneTimeAt} leaves the row unarmed, and a
     * real one arms it. Answering null for both would satisfy the first half alone
     * — which is exactly what enabling did before the one-shot was handled here at
     * all, leaving the row {@code enabled=true} with a NULL nextFire that
     * {@code findDueSchedules} can never match on either backend.
     */
    @Test
    void enable_blankCronAndBlankOneTimeAt_areTreatedAsAbsentNotAsValues() throws Exception {
        var blanks = makeCronSchedule("blanks");
        blanks.setCronExpression("   ");
        blanks.setOneTimeAt("   ");
        when(scheduleStore.enableIfTimingUnchanged(eq("blanks"), any(), any(), any())).thenReturn(true);
        when(scheduleStore.readSchedule("blanks")).thenReturn(blanks);

        Response response = assertDoesNotThrow(() -> rest.enableSchedule("blanks"),
                "a blank cadence field must be read as absent, not handed to the parsers");

        assertEquals(200, response.getStatus());
        verify(scheduleStore).enableIfTimingUnchanged(eq("blanks"), isNull(), any(), any());

        var real = makeCronSchedule("blanks-vs-real");
        real.setCronExpression("   ");
        real.setOneTimeAt(Instant.now().plusSeconds(3600).toString());
        when(scheduleStore.enableIfTimingUnchanged(eq("blanks-vs-real"), any(), any(), any())).thenReturn(true);
        when(scheduleStore.readSchedule("blanks-vs-real")).thenReturn(real);

        assertEquals(200, rest.enableSchedule("blanks-vs-real").getStatus());
        var armed = ArgumentCaptor.forClass(Instant.class);
        verify(scheduleStore).enableIfTimingUnchanged(eq("blanks-vs-real"), armed.capture(), any(), any());
        assertNotNull(armed.getValue(),
                "a real oneTimeAt is not blank — answering null for it too leaves the row enabled but unclaimable");
    }

    /**
     * A HEARTBEAT row whose interval is missing falls back to its cron expression
     * rather than arming on a null interval. Validation rejects that shape on
     * create, so it only arises from a row written by an older build — but enabling
     * such a row must produce a real instant, not an NPE from
     * {@code plusSeconds(null)}.
     */
    @Test
    void enable_heartbeatRowWithNoInterval_fallsBackToItsCronExpression() throws Exception {
        var mixed = makeCronSchedule("hb-no-interval");
        mixed.setTriggerType(TriggerType.HEARTBEAT);
        mixed.setHeartbeatIntervalSeconds(null);
        mixed.setCronExpression("0 9 * * *");
        when(scheduleStore.enableIfTimingUnchanged(eq("hb-no-interval"), any(), any(), any())).thenReturn(true);
        when(scheduleStore.readSchedule("hb-no-interval")).thenReturn(mixed);

        Response response = rest.enableSchedule("hb-no-interval");

        assertEquals(200, response.getStatus());
        var nextFire = ArgumentCaptor.forClass(Instant.class);
        verify(scheduleStore).enableIfTimingUnchanged(eq("hb-no-interval"), nextFire.capture(), any(), any());
        assertNotNull(nextFire.getValue());
        assertTrue(nextFire.getValue().isAfter(Instant.now()),
                "the cron fallback must arm a future instant: " + nextFire.getValue());
    }

    /**
     * A PUT with an empty body deserializes to null. Every guard on the update path
     * has to tolerate that and answer 400 — dereferencing it produced an NPE and a
     * 500 for what is plainly a client mistake, and the stored schedule must not be
     * touched.
     */
    @Test
    void update_nullBody_isBadRequestAndLeavesTheStoredScheduleAlone() throws Exception {
        when(scheduleStore.readSchedule("u-null")).thenReturn(makeCronSchedule("u-null"));

        Response response = rest.updateSchedule("u-null", null);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    /**
     * A blank agentId is as absent as a null one — a schedule with nothing to fire
     * against must be refused rather than stored and then failing on every fire.
     */
    @Test
    void create_blankAgentId_isRejectedAndNothingIsStored() throws Exception {
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("   ");
        schedule.setCronExpression("0 9 * * *");
        schedule.setMessage("Good morning");

        Response response = rest.createSchedule(schedule);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).createSchedule(any());
    }

    /**
     * The minimum-interval policy is enforced on the TIGHTEST gap the expression
     * can produce, not on the gap that happens to follow now. "0,30 * * * *" fires
     * twice an hour, so its tightest gap is 1800 s and it must be refused under a
     * one-hour floor.
     */
    @Test
    void create_cronTighterThanTheMinimumInterval_isRejected() throws Exception {
        setField(rest, "minIntervalSeconds", 3600L);

        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCronExpression("0,30 * * * *");
        schedule.setMessage("Too often");

        Response response = rest.createSchedule(schedule);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void create_cronAtOrAboveTheMinimumInterval_isAccepted() throws Exception {
        setField(rest, "minIntervalSeconds", 1800L);
        when(scheduleStore.createSchedule(any())).thenReturn("ok-id");

        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCronExpression("0,30 * * * *");
        schedule.setMessage("Exactly on the floor");

        assertEquals(201, rest.createSchedule(schedule).getStatus());
    }

    /**
     * "0 0 30 2 *" — February 30th — is syntactically valid and can never match, so
     * {@code CronParser} walks its whole two-year horizon and gives up with an
     * {@link IllegalStateException}. On create that is already translated to a 400
     * (see {@code create_unsatisfiableCron_isBadRequestNotServerError}); this is
     * the same expression reached through {@code POST /schedules/{id}/enable},
     * which has no validation in front of it at all: create/update run
     * {@code validateSchedule} first, but enable reads the STORED row and arms it
     * directly. Rows carrying such an expression are real — they predate validation
     * or drift out of the parser's horizon as time passes.
     * <p>
     * The contract this pins is that the re-arm must FAIL LOUDLY rather than fall
     * back to a null nextFire: {@code setScheduleEnabled} with a null nextFire is
     * the documented "enabled, nothing to arm" shape, so swallowing the parser's
     * refusal here would answer 200 and leave the row enabled and permanently
     * unclaimable — {@code next_fire <= ?} is UNKNOWN for NULL on Postgres and BSON
     * type bracketing excludes null on Mongo — with no error anywhere.
     * <p>
     * Asserted as "an error status, and the row is left alone" rather than as one
     * specific code. Today the answer is a 500, which is arguably the wrong one:
     * the {@code IllegalArgumentException} translation inside
     * {@code computeNextFire} is dead on this path because {@code setEnabled}
     * catches {@code Exception} into a 500 above it, and making that translation
     * matter (a 400 — the stored expression is bad input, not a server fault) is a
     * production fix worth making. Pinning 500 here would fail this test the moment
     * someone makes it, which is the opposite of what the test is for.
     */
    @Test
    void enable_storedCronThatCanNeverFire_isRefusedRatherThanArmedWithNoNextFire() throws Exception {
        var stranded = makeCronSchedule("feb-30");
        stranded.setCronExpression("0 0 30 2 *");
        stranded.setEnabled(false);
        when(scheduleStore.readSchedule("feb-30")).thenReturn(stranded);

        WebApplicationException refusal = assertThrows(WebApplicationException.class,
                () -> rest.enableSchedule("feb-30"),
                "a re-arm that cannot compute a fire time must not report success");
        assertTrue(refusal.getResponse().getStatus() >= 400,
                "the refusal has to reach the operator as an error, not as a 2xx or a redirect: "
                        + refusal.getResponse().getStatus());

        verify(scheduleStore, never()).setScheduleEnabled(anyString(), anyBoolean(), any());
    }

    // --- Fire-log limits ---

    /**
     * The limit was passed straight through, and the backends read it differently:
     * the MongoDB driver treats limit(0) as "no limit" while PostgreSQL's LIMIT 0
     * returns nothing, so ?limit=0 dumped every fire log ever written on one
     * backend and an empty list on the other.
     */
    @Test
    void readFireLogs_nonPositiveLimit_isRejected() {
        assertThrows(BadRequestException.class, () -> rest.readFireLogs("s1", 0));
        assertThrows(BadRequestException.class, () -> rest.readFireLogs("s1", -5));
    }

    @Test
    void readFireLogs_hugeLimit_isCapped() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(makeCronSchedule("s1"));
        when(scheduleStore.readFireLogs(eq("s1"), anyInt())).thenReturn(List.of());

        rest.readFireLogs("s1", 10_000_000);

        verify(scheduleStore).readFireLogs("s1", 500);
    }

    @Test
    void readFailedFires_nonPositiveLimit_isRejected() {
        assertThrows(BadRequestException.class, () -> rest.readFailedFires(0));
    }

    @Test
    void readAllSchedules_nonPositiveLimit_isRejected() {
        assertThrows(BadRequestException.class, () -> rest.readAllSchedules(null, 0, 0));
    }

    @Test
    void readAllSchedules_hugeLimit_isCappedAndNegativeOffsetClamped() throws Exception {
        when(scheduleStore.readAllSchedules(anyInt(), anyInt(), anyBoolean(), any())).thenReturn(List.of());

        rest.readAllSchedules(null, 999_999, -10);

        verify(scheduleStore).readAllSchedules(eq(1000), eq(0), anyBoolean(), any());
    }

    // --- Heartbeat descriptions ---

    /**
     * Truncating integer division described 90 s as "Every minute", 5400 s as
     * "Every hour" and 129600 s as "Every day" — telling an operator reading the
     * list that the agent fires 1.5x more often than it does. A coarser unit is
     * only correct when the interval divides into it exactly.
     */
    @Test
    void readSchedule_heartbeatDescription_doesNotRoundTheIntervalDown() throws Exception {
        assertEquals("Every 90 seconds", describeHeartbeatVia(90L));
        assertEquals("Every 90 minutes", describeHeartbeatVia(5400L));
        assertEquals("Every 36 hours", describeHeartbeatVia(129600L));
        // exact multiples still read naturally
        assertEquals("Every minute", describeHeartbeatVia(60L));
        assertEquals("Every hour", describeHeartbeatVia(3600L));
        assertEquals("Every day", describeHeartbeatVia(86400L));
        assertEquals("Every 30 seconds", describeHeartbeatVia(30L));
    }

    private String describeHeartbeatVia(long intervalSeconds) throws Exception {
        var s = new ScheduleConfiguration();
        s.setId("hb");
        s.setTriggerType(TriggerType.HEARTBEAT);
        s.setAgentId("agent-1");
        s.setHeartbeatIntervalSeconds(intervalSeconds);
        when(scheduleStore.readSchedule("hb")).thenReturn(s);
        return rest.readSchedule("hb").getCronDescription();
    }

    private static ScheduleFireLog fireLog(String scheduleId, String status) {
        return new ScheduleFireLog("log-1", scheduleId, "fire-1", Instant.now(), Instant.now(), Instant.now(), status,
                "test-instance", "conv-1", null, 1, 0.0);
    }

    private record TestPrincipal(String name) implements Principal {
        @Override
        public String getName() {
            return name;
        }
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

    private static void setField(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (NoSuchFieldException e) {
            // Try superclass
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

    /**
     * A guard that admits every agent — a bare mock's void
     * {@code requireAgentUseAccess} does nothing. These tests exercise schedule
     * semantics; the USE gate has its own.
     */
    /**
     * Workspaces off: every caller sees every resource, as the guard answers then.
     */
    private static ResourceAccessGuard permissiveResourceGuard() {
        ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
        lenient().when(guard.seesEverything()).thenReturn(true);
        lenient().when(guard.hasAccess(any(), any())).thenReturn(true);
        return guard;
    }

    /**
     * Workspaces enforced: a fresh guard that grants nothing unless a test stubs
     * it.
     */
    private ResourceAccessGuard enforcedGuard() throws Exception {
        ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
        setField(rest, "resourceAccessGuard", guard);
        return guard;
    }

    private static ScheduleConfiguration systemSchedule(String id, String createdBy) {
        var s = makeCronSchedule(id);
        s.setUserId("system:scheduler");
        s.setCreatedBy(createdBy);
        return s;
    }

    private static ScheduleFireLog failedFire(String scheduleId) {
        return new ScheduleFireLog("f-" + scheduleId, scheduleId, "fire-1", Instant.now(), Instant.now(), Instant.now(),
                "DEAD_LETTERED", "i-1", "conv-" + scheduleId, "boom", 3, 0);
    }

    private static ScheduleConfiguration cadenceSchedule(String id, String creator, String groupId) {
        var s = makeCronSchedule(id);
        s.setUserId(creator);
        s.setMetadata(Map.of("teamCadenceType", "team_cadence", "groupId", groupId, "cadenceId", "c1"));
        return s;
    }

    // --- Finding 3: create must not seed a caller-supplied
    // persistentConversationId ---

    @Test
    void createSchedule_clearsCallerSuppliedPersistentConversationId() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.createSchedule(any())).thenReturn("c1");

        var body = makeCronSchedule("c1");
        body.setUserId("editor-1");
        body.setPersistentConversationId("victim-conversation-42");

        Response response = rest.createSchedule(body);
        assertEquals(201, response.getStatus());

        ArgumentCaptor<ScheduleConfiguration> captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createSchedule(captor.capture());
        assertNull(captor.getValue().getPersistentConversationId(),
                "create must not persist a caller-supplied persistentConversationId");
    }

    // --- Finding 4: ownership on schedule reads and state-changers ---

    @Test
    void deleteSchedule_ofAnotherUsersSchedule_forbiddenForEditor() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("s1");
        stored.setUserId("victim-42");
        when(scheduleStore.readSchedule("s1")).thenReturn(stored);

        Response response = rest.deleteSchedule("s1");

        assertEquals(403, response.getStatus());
        verify(scheduleStore, never()).deleteSchedule(anyString());
    }

    @Test
    void deleteSchedule_ownSchedule_allowedForEditor() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("s2");
        stored.setUserId("editor-1");
        when(scheduleStore.readSchedule("s2")).thenReturn(stored);

        Response response = rest.deleteSchedule("s2");

        assertEquals(204, response.getStatus());
        verify(scheduleStore).deleteSchedule("s2");
    }

    // --- Schedule caps, warnings, reset and delete of the persistent conversation
    // ---

    private static ScheduleConfiguration newCronBody() {
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCronExpression("0 9 * * *");
        schedule.setMessage("Good morning");
        schedule.setName("Morning check");
        return schedule;
    }

    @Test
    void create_overThePerOwnerCap_isRefusedWith429AndWritesNothing() throws Exception {
        asEditor("alice");
        setField(rest, "maxSchedulesPerOwner", 3);
        when(scheduleStore.countEnabledSchedulesCreatedBy(anyString())).thenReturn(3);

        Response response = rest.createSchedule(newCronBody());

        assertEquals(429, response.getStatus());
        assertTrue(String.valueOf(response.getEntity()).contains("eddi.schedule.max-per-owner"), String.valueOf(response.getEntity()));
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void create_withAuthorizationOff_theSharedPlaceholderOwnerIsNotCappedPerOwner() throws Exception {
        // no authenticated principal: every caller is "system:scheduler", one bucket
        setField(rest, "maxSchedulesPerOwner", 3);
        when(scheduleStore.countEnabledSchedulesCreatedBy(anyString())).thenReturn(50);
        when(scheduleStore.createSchedule(any())).thenReturn("new-id");

        assertEquals(201, rest.createSchedule(newCronBody()).getStatus());
    }

    @Test
    void create_underThePerOwnerCap_isCreated() throws Exception {
        asEditor("alice");
        setField(rest, "maxSchedulesPerOwner", 3);
        when(scheduleStore.countEnabledSchedulesCreatedBy(anyString())).thenReturn(2);
        when(scheduleStore.createSchedule(any())).thenReturn("new-id");

        assertEquals(201, rest.createSchedule(newCronBody()).getStatus());
    }

    @Test
    void create_overTheDeploymentCap_isRefusedWith429() throws Exception {
        setField(rest, "maxSchedulesTotal", 10);
        when(scheduleStore.countEnabledSchedulesCreatedBy(isNull())).thenReturn(10);

        Response response = rest.createSchedule(newCronBody());

        assertEquals(429, response.getStatus());
        assertTrue(String.valueOf(response.getEntity()).contains("eddi.schedule.max-total"), String.valueOf(response.getEntity()));
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void create_aDisabledSchedule_isNotCounted() throws Exception {
        asEditor("alice");
        setField(rest, "maxSchedulesPerOwner", 1);
        when(scheduleStore.countEnabledSchedulesCreatedBy(any())).thenReturn(50);
        when(scheduleStore.createSchedule(any())).thenReturn("new-id");
        // Control: the same authenticated creator, enabled, IS over the cap — so the
        // 201 below is the disabled exemption, not a cap that never applied.
        assertEquals(429, rest.createSchedule(newCronBody()).getStatus());
        var body = newCronBody();
        body.setEnabled(false);

        assertEquals(201, rest.createSchedule(body).getStatus());
    }

    @Test
    void enable_aDisabledScheduleOverTheCap_isRefused() throws Exception {
        setField(rest, "maxSchedulesPerOwner", 2);
        var stored = makeCronSchedule("off-1");
        stored.setEnabled(false);
        stored.setCreatedBy("alice");
        when(scheduleStore.readSchedule("off-1")).thenReturn(stored);
        when(scheduleStore.countEnabledSchedulesCreatedBy("alice")).thenReturn(2);

        assertEquals(429, rest.enableSchedule("off-1").getStatus());
        verify(scheduleStore, never()).setScheduleEnabled(anyString(), eq(true), any());
        verify(scheduleStore, never()).enableIfTimingUnchanged(anyString(), any(), any(), any());
    }

    @Test
    void create_aRecurringScheduleWithNoCostCapOrRollover_carriesWarnings() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("hb-id");
        var body = new ScheduleConfiguration();
        body.setAgentId("agent-1");
        body.setHeartbeatIntervalSeconds(300L);
        body.setName("Heartbeat");

        var created = (ScheduleConfiguration) rest.createSchedule(body).getEntity();

        assertNotNull(created.getWarnings());
        assertEquals(2, created.getWarnings().size());
        assertTrue(created.getWarnings().get(0).contains("maxCostPerFire"));
        assertTrue(created.getWarnings().get(1).contains("reset-conversation"));
    }

    @Test
    void create_withACostCapAndARollover_carriesNoWarnings() throws Exception {
        setField(rest, "persistentConversationMaxSteps", 500);
        when(scheduleStore.createSchedule(any())).thenReturn("hb-id");
        var body = new ScheduleConfiguration();
        body.setAgentId("agent-1");
        body.setHeartbeatIntervalSeconds(300L);
        body.setName("Heartbeat");
        body.setMaxCostPerFire(0.5);

        var created = (ScheduleConfiguration) rest.createSchedule(body).getEntity();

        assertNull(created.getWarnings());
    }

    @Test
    void resetConversation_detachesAndEndsThePersistentConversation() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("r-1");
        stored.setUserId("editor-1");
        stored.setPersistentConversationId("conv-big");
        stored.setFireId("r-1_last-claim");
        when(scheduleStore.readSchedule("r-1")).thenReturn(stored);
        when(scheduleStore.clearPersistentConversation(any(), any(), any(), any())).thenReturn(true);

        assertEquals(200, rest.resetPersistentConversation("r-1").getStatus());

        verify(scheduleStore).clearPersistentConversation("r-1", "conv-big", stored.getFireStatus(), "r-1_last-claim");
        verify(fireExecutor).endPersistentConversation(stored);
    }

    @Test
    void resetConversation_whileTheScheduleIsFiring_isRefused() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("r-claimed");
        stored.setUserId("editor-1");
        stored.setPersistentConversationId("conv-busy");
        stored.setFireStatus(FireStatus.CLAIMED);
        when(scheduleStore.readSchedule("r-claimed")).thenReturn(stored);

        assertEquals(409, rest.resetPersistentConversation("r-claimed").getStatus());
        verify(scheduleStore, never()).clearPersistentConversation(any(), any(), any(), any());
        verify(fireExecutor, never()).endPersistentConversation(any());
    }

    /**
     * A pending retry whose turn is running in, or stored in, the conversation
     * would go to a new conversation after a reset and run its input again.
     */
    @Test
    void resetConversation_withARetryThatMayStillLandInIt_isRefused_otherwiseAllowed() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("r-failed");
        stored.setUserId("editor-1");
        stored.setPersistentConversationId("conv-retry");
        stored.setFireStatus(FireStatus.FAILED);
        when(scheduleStore.readSchedule("r-failed")).thenReturn(stored);
        when(scheduleStore.clearPersistentConversation(any(), any(), any(), any())).thenReturn(true);

        when(fireExecutor.occurrenceMayStillLandIn(stored)).thenReturn(true);
        assertEquals(409, rest.resetPersistentConversation("r-failed").getStatus());
        verify(scheduleStore, never()).clearPersistentConversation(any(), any(), any(), any());

        // The use the reset exists for: every fire fails because the conversation
        // outgrew
        // the document limit, so no retry's turn is in it.
        when(fireExecutor.occurrenceMayStillLandIn(stored)).thenReturn(false);
        assertEquals(200, rest.resetPersistentConversation("r-failed").getStatus());
        verify(scheduleStore).clearPersistentConversation("r-failed", "conv-retry", FireStatus.FAILED, null);
    }

    @Test
    void resetConversation_whenTheRowChangedSinceItWasRead_isRefused() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("r-raced");
        stored.setUserId("editor-1");
        stored.setPersistentConversationId("conv-raced");
        when(scheduleStore.readSchedule("r-raced")).thenReturn(stored);
        when(scheduleStore.clearPersistentConversation(any(), any(), any(), any())).thenReturn(false);

        assertEquals(409, rest.resetPersistentConversation("r-raced").getStatus());
        verify(fireExecutor, never()).endPersistentConversation(any());
    }

    @Test
    void resetConversation_ofACheckBackBookedIntoTheUsersConversation_isRefused() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("r-cb");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("user-chat");
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "conversationId", "user-chat")));
        when(scheduleStore.readSchedule("r-cb")).thenReturn(stored);

        assertEquals(409, rest.resetPersistentConversation("r-cb").getStatus());

        verify(scheduleStore, never()).clearPersistentConversation(any(), any(), any(), any());
        verify(fireExecutor, never()).endPersistentConversation(any());
    }

    @Test
    void resetConversation_ofACheckBackRelabelledAsAgentTarget_isStillRefused() throws Exception {
        // A genuine agent-target booking records no booked conversation; one that
        // does was relabelled by an old edit and still points at the user's chat.
        asEditor("editor-1");
        var stored = makeCronSchedule("r-cbr");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("user-chat");
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "followupTarget", "agent", "conversationId", "user-chat")));
        when(scheduleStore.readSchedule("r-cbr")).thenReturn(stored);
        when(scheduleStore.clearPersistentConversation(any(), any(), any(), any())).thenReturn(true);

        assertEquals(409, rest.resetPersistentConversation("r-cbr").getStatus());

        verify(scheduleStore, never()).clearPersistentConversation(any(), any(), any(), any());
        verify(fireExecutor, never()).endPersistentConversation(any());
    }

    @Test
    void resetConversation_ofACheckBackWhoseRunFailedWithoutReachingTheUsersConversation_detachesItAndLeavesTheChat() throws Exception {
        // The booked chat outgrew the document limit: the failed run never reached it,
        // so the reset may detach the check-back (its retry goes to a conversation of
        // its own) — but the user's chat is not the schedule's to end.
        asEditor("editor-1");
        var stored = makeCronSchedule("r-cbf");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("user-chat");
        stored.setFireStatus(FireStatus.FAILED);
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "followupTarget", "conversation", "conversationId", "user-chat")));
        when(scheduleStore.readSchedule("r-cbf")).thenReturn(stored);
        when(fireExecutor.occurrenceMayStillLandIn(stored)).thenReturn(false);
        when(scheduleStore.clearPersistentConversation(any(), any(), any(), any())).thenReturn(true);

        assertEquals(200, rest.resetPersistentConversation("r-cbf").getStatus());

        verify(scheduleStore).clearPersistentConversation("r-cbf", "user-chat", FireStatus.FAILED, null);
        verify(fireExecutor, never()).endPersistentConversation(any());
    }

    @Test
    void resetConversation_ofACheckBackWhoseFailedRunMayStillLandInTheUsersConversation_isRefused() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("r-cbl");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("user-chat");
        stored.setFireStatus(FireStatus.FAILED);
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "conversationId", "user-chat")));
        when(scheduleStore.readSchedule("r-cbl")).thenReturn(stored);
        when(fireExecutor.occurrenceMayStillLandIn(stored)).thenReturn(true);

        assertEquals(409, rest.resetPersistentConversation("r-cbl").getStatus());

        verify(scheduleStore, never()).clearPersistentConversation(any(), any(), any(), any());
        verify(fireExecutor, never()).endPersistentConversation(any());
    }

    @Test
    void resetConversation_ofAnAgentTargetCheckBackSwitchedToPersistent_resetsTheConversationItsFireCreated() throws Exception {
        // Booked with target 'agent' (no booked conversation), then edited to
        // persistent: the conversation it points at is one its own fire created.
        asEditor("editor-1");
        var stored = makeCronSchedule("r-cba");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("fire-created");
        stored.setFireId("r-cba_last-claim");
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "followupTarget", "agent", "bookedByAgentId", "agent-1")));
        when(scheduleStore.readSchedule("r-cba")).thenReturn(stored);
        when(scheduleStore.clearPersistentConversation(any(), any(), any(), any())).thenReturn(true);

        assertEquals(200, rest.resetPersistentConversation("r-cba").getStatus());

        verify(scheduleStore).clearPersistentConversation("r-cba", "fire-created", stored.getFireStatus(), "r-cba_last-claim");
        verify(fireExecutor).endPersistentConversation(stored);
    }

    @Test
    void resetConversation_ofADeadLetteredCheckBackWhoseRunNeverReachedTheUsersConversation_detachesItAndLeavesTheChat()
            throws Exception {
        // Retries exhausted because the booked chat cannot take a turn: the same
        // detach-only recovery as while the run was FAILED, so a requeue does not meet
        // that chat again.
        asEditor("editor-1");
        var stored = makeCronSchedule("r-cbd");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("user-chat");
        stored.setFireStatus(FireStatus.DEAD_LETTERED);
        stored.setFireId("r-cbd_claim");
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "followupTarget", "conversation", "conversationId", "user-chat")));
        when(scheduleStore.readSchedule("r-cbd")).thenReturn(stored);
        when(fireExecutor.occurrenceMayStillLandIn(stored)).thenReturn(false);
        when(scheduleStore.clearPersistentConversation(any(), any(), any(), any())).thenReturn(true);

        assertEquals(200, rest.resetPersistentConversation("r-cbd").getStatus());

        verify(scheduleStore).clearPersistentConversation("r-cbd", "user-chat", FireStatus.DEAD_LETTERED, "r-cbd_claim");
        verify(fireExecutor, never()).endPersistentConversation(any());
    }

    @Test
    void resetConversation_ofADeadLetteredCheckBackWhoseRunMayStillLandInTheUsersConversation_isRefused() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("r-cbdl");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("user-chat");
        stored.setFireStatus(FireStatus.DEAD_LETTERED);
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "conversationId", "user-chat")));
        when(scheduleStore.readSchedule("r-cbdl")).thenReturn(stored);
        when(fireExecutor.occurrenceMayStillLandIn(stored)).thenReturn(true);

        Response response = rest.resetPersistentConversation("r-cbdl");

        assertEquals(409, response.getStatus());
        // Its own message: the run is already over, so "wait until it failed for good"
        // would send the operator to wait for a state the row is in.
        String message = String.valueOf(response.getEntity());
        assertTrue(message.contains("dead-lettered") && message.contains("Delete the check-back"), message);
        assertFalse(message.contains("failed for good"), message);
        verify(scheduleStore, never()).clearPersistentConversation(any(), any(), any(), any());
        verify(fireExecutor, never()).endPersistentConversation(any());
    }

    @Test
    void resetConversation_ofACompletedCheckBackInTheUsersConversation_isStillRefused() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("r-cbc");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("user-chat");
        stored.setFireStatus(FireStatus.COMPLETED);
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "conversationId", "user-chat")));
        when(scheduleStore.readSchedule("r-cbc")).thenReturn(stored);

        assertEquals(409, rest.resetPersistentConversation("r-cbc").getStatus());

        verify(scheduleStore, never()).clearPersistentConversation(any(), any(), any(), any());
    }

    @Test
    void resetConversation_ofARowWithACheckBackMarkerButNoBookedConversation_resetsAndEndsItsOwnConversation() throws Exception {
        // The marker alone proves nothing: with no booked conversation recorded, the
        // conversation it points at is the one the schedule's own fire created.
        asEditor("editor-1");
        var stored = makeCronSchedule("r-cbm");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("sched-own");
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "followupTarget", "conversation")));
        when(scheduleStore.readSchedule("r-cbm")).thenReturn(stored);
        when(scheduleStore.clearPersistentConversation(any(), any(), any(), any())).thenReturn(true);

        assertEquals(200, rest.resetPersistentConversation("r-cbm").getStatus());

        verify(fireExecutor).endPersistentConversation(stored);
    }

    @Test
    void create_dropsCheckBackMarkersFromTheBody_soNoWriterCanDeclareAConversationBorrowed() throws Exception {
        when(scheduleStore.createSchedule(any())).thenReturn("new-id");
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCronExpression("0 9 * * *");
        schedule.setMessage("Good morning");
        schedule.setName("Forged check-back");
        schedule.setConversationStrategy("persistent");
        schedule.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "followupTarget", "conversation", "bookedByAgentId",
                "agent-1", "note", "kept")));

        assertEquals(201, rest.createSchedule(schedule).getStatus());

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createSchedule(written.capture());
        Map<String, Object> metadata = written.getValue().getMetadata();
        assertFalse(metadata.containsKey("followupType"));
        assertFalse(metadata.containsKey("followupTarget"));
        assertFalse(metadata.containsKey("bookedByAgentId"));
        assertEquals("kept", metadata.get("note"));
        assertNull(written.getValue().getPersistentConversationId());
    }

    @Test
    void update_ofAScheduleThatIsNoCheckBack_cannotTurnItIntoOne() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("u-plain");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("sched-own");
        stored.setMetadata(new HashMap<>(Map.of("note", "stored")));
        when(scheduleStore.readSchedule("u-plain")).thenReturn(stored);
        var body = makeCronSchedule("u-plain");
        body.setUserId("editor-1");
        body.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "followupTarget", "conversation", "bookedByAgentId",
                "agent-1", "conversationId", "sched-own")));

        assertEquals(200, rest.updateSchedule("u-plain", body).getStatus());

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("u-plain"), written.capture());
        assertFalse(written.getValue().getMetadata().containsKey("followupType"));
        assertFalse(written.getValue().getMetadata().containsKey("followupTarget"));
        assertFalse(written.getValue().getMetadata().containsKey("bookedByAgentId"));
    }

    @Test
    void update_ofAConversationTargetCheckBack_cannotRelabelItAsAgentTarget() throws Exception {
        // The marker that lets a reset through must not be forgeable by an edit:
        // relabelled, the user's chat would be reset and ended.
        asEditor("editor-1");
        var stored = makeCronSchedule("u-cbt");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("user-chat");
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "followupTarget", "conversation", "conversationId", "user-chat")));
        when(scheduleStore.readSchedule("u-cbt")).thenReturn(stored);
        var body = makeCronSchedule("u-cbt");
        body.setUserId("editor-1");
        body.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "followupTarget", "agent")));

        assertEquals(200, rest.updateSchedule("u-cbt", body).getStatus());

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("u-cbt"), written.capture());
        assertEquals("conversation", written.getValue().getMetadata().get("followupTarget"));
        assertEquals("user-chat", written.getValue().getMetadata().get("conversationId"));
    }

    @Test
    void update_ofALegacyCheckBackWithoutATarget_cannotAddOne() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("u-cbl");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("user-chat");
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "conversationId", "user-chat")));
        when(scheduleStore.readSchedule("u-cbl")).thenReturn(stored);
        var body = makeCronSchedule("u-cbl");
        body.setUserId("editor-1");
        body.setMetadata(new HashMap<>(Map.of("followupTarget", "agent")));

        assertEquals(200, rest.updateSchedule("u-cbl", body).getStatus());

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("u-cbl"), written.capture());
        assertFalse(written.getValue().getMetadata().containsKey("followupTarget"));
    }

    @Test
    void update_ofACheckBack_keepsItsMarkers_soALaterDeleteStillSparesTheUsersConversation() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("u-cb");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("user-chat");
        stored.setMetadata(new HashMap<>(Map.of("followupType", "agent_followup", "bookedByAgentId", "agent-1", "conversationId", "user-chat")));
        when(scheduleStore.readSchedule("u-cb")).thenReturn(stored);
        var body = makeCronSchedule("u-cb");
        body.setUserId("editor-1");
        body.setMetadata(new HashMap<>(Map.of("note", "edited")));

        assertEquals(200, rest.updateSchedule("u-cb", body).getStatus());

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("u-cb"), written.capture());
        assertEquals("agent_followup", written.getValue().getMetadata().get("followupType"));
        assertEquals("user-chat", written.getValue().getMetadata().get("conversationId"));
        assertEquals("edited", written.getValue().getMetadata().get("note"), "the edit itself still applies");
    }

    /**
     * PUTs a check-back whose stored metadata carries {@code storedOrigin} (none
     * when null) with {@code bodyMetadata} as the body's metadata, and returns the
     * metadata that reached the store.
     */
    private Map<String, Object> updateCheckBack(String storedOrigin, Map<String, Object> bodyMetadata) throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("u-cbo");
        stored.setUserId("editor-1");
        stored.setConversationStrategy("persistent");
        stored.setPersistentConversationId("user-chat");
        Map<String, Object> storedMetadata = new HashMap<>(
                Map.of("followupType", "agent_followup", "bookedByAgentId", "agent-1", "conversationId", "user-chat"));
        if (storedOrigin != null) {
            storedMetadata.put(TurnOrigin.CONTEXT_KEY, storedOrigin);
        }
        stored.setMetadata(storedMetadata);
        when(scheduleStore.readSchedule("u-cbo")).thenReturn(stored);
        var body = makeCronSchedule("u-cbo");
        body.setUserId("editor-1");
        body.setMetadata(bodyMetadata);

        assertEquals(200, rest.updateSchedule("u-cbo", body).getStatus());

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("u-cbo"), written.capture());
        return written.getValue().getMetadata();
    }

    @Test
    void update_ofAMailBookedCheckBack_replacingItsMetadata_keepsTheEmailOrigin() throws Exception {
        Map<String, Object> written = updateCheckBack(TurnOrigin.EMAIL, new HashMap<>(Map.of("note", "edited")));

        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(written), "an edit must not launder the fire past the escalation guard");
        assertEquals("edited", written.get("note"), "the edit itself still applies");
    }

    @Test
    void update_ofAMailBookedCheckBack_withEmptyMetadata_keepsTheEmailOrigin() throws Exception {
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(updateCheckBack(TurnOrigin.EMAIL, new HashMap<>())));
    }

    @Test
    void update_ofAMailBookedCheckBack_withNullMetadata_keepsTheEmailOrigin() throws Exception {
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(updateCheckBack(TurnOrigin.EMAIL, null)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"web", "", "none"})
    void update_ofAMailBookedCheckBack_cannotOverwriteTheEmailOrigin(String origin) throws Exception {
        Map<String, Object> written = updateCheckBack(TurnOrigin.EMAIL, new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, origin)));

        assertEquals(TurnOrigin.EMAIL, written.get(TurnOrigin.CONTEXT_KEY));
    }

    @Test
    void update_ofAMailBookedCheckBack_cannotNullTheEmailOrigin() throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put(TurnOrigin.CONTEXT_KEY, null);

        assertEquals(TurnOrigin.EMAIL, updateCheckBack(TurnOrigin.EMAIL, body).get(TurnOrigin.CONTEXT_KEY));
    }

    @Test
    void update_ofAnUntaintedCheckBack_cannotForgeAnOrigin() throws Exception {
        Map<String, Object> written = updateCheckBack(null, new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, "note", "edited")));

        assertFalse(written.containsKey(TurnOrigin.CONTEXT_KEY), "only the booking turn decides the origin");
        assertEquals("edited", written.get("note"));
    }

    @Test
    void resetConversation_withoutAPersistentConversation_changesNothing() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("r-2");
        stored.setUserId("editor-1");
        when(scheduleStore.readSchedule("r-2")).thenReturn(stored);

        assertEquals(200, rest.resetPersistentConversation("r-2").getStatus());

        verify(scheduleStore, never()).clearPersistentConversation(any(), any(), any(), any());
        verify(fireExecutor, never()).endPersistentConversation(any());
    }

    @Test
    void resetConversation_ofAnotherUsersSchedule_isForbidden() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("r-3");
        stored.setUserId("victim-42");
        stored.setPersistentConversationId("conv-x");
        when(scheduleStore.readSchedule("r-3")).thenReturn(stored);

        assertEquals(403, rest.resetPersistentConversation("r-3").getStatus());
        verify(scheduleStore, never()).clearPersistentConversation(any(), any(), any(), any());
    }

    /**
     * The taint makes what a schedule starts harmless; a schedule that is gone
     * starts nothing. So a mail may stop only what a mail booked.
     */
    @Test
    void mailTurn_mayNotDeleteOrDisableAScheduleNoMailBooked() throws Exception {
        asAdmin("root");
        var stored = makeCronSchedule("m-1");
        when(scheduleStore.readSchedule("m-1")).thenReturn(stored);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEmailOriginRefusal(rest.deleteSchedule("m-1"));
            assertEmailOriginRefusal(rest.disableSchedule("m-1"));
        }
        verify(scheduleStore, never()).deleteSchedule(any());

        assertEquals(204, rest.deleteSchedule("m-1").getStatus(), "anybody else's turn is not affected");
    }

    /**
     * Firing, enabling or editing taints a schedule. Were that enough, the second
     * request could delete it.
     */
    @Test
    void mailTurn_cannotTaintAScheduleFirstAndStopItThen() throws Exception {
        asAdmin("root");
        var stored = makeCronSchedule("m-2");
        stored.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL)));
        when(scheduleStore.readSchedule("m-2")).thenReturn(stored);
        var body = makeCronSchedule("m-2");
        body.setEnabled(false);
        body.setMetadata(new HashMap<>(Map.of(TurnOrigin.BOOKED_KEY, TurnOrigin.EMAIL)));

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEmailOriginRefusal(rest.deleteSchedule("m-2"));
            try (var approval = TurnOriginTestSupport.inboundApproved(true)) {
                assertEquals(200, rest.updateSchedule("m-2", body).getStatus());
                assertEmailOriginRefusal(rest.deleteSchedule("m-2"));
            }
        }

        ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).updateSchedule(eq("m-2"), written.capture());
        assertFalse(written.getValue().getMetadata().containsKey(TurnOrigin.BOOKED_KEY), "an edit cannot claim the booking");
        assertTrue(written.getValue().isEnabled(), "and a PUT never disables");
    }

    /**
     * A cron that fires once a year stops a schedule as well as a disable does.
     */
    @Test
    void mailTurn_editsAScheduleNoMailBooked_onlyWhenApproved() throws Exception {
        asAdmin("root");
        when(scheduleStore.readSchedule("m-5")).thenReturn(makeCronSchedule("m-5"));
        var yearly = makeCronSchedule("m-5");
        yearly.setCronExpression("0 0 1 1 *");

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEmailOriginRefusal(rest.updateSchedule("m-5", yearly));
            verify(scheduleStore, never()).updateSchedule(any(), any());
            try (var approval = TurnOriginTestSupport.inboundApproved(true)) {
                assertEquals(200, rest.updateSchedule("m-5", yearly).getStatus());
            }
        }
        assertEquals(200, rest.updateSchedule("m-5", makeCronSchedule("m-5")).getStatus(), "anybody else's edit is not affected");
    }

    @Test
    void mailTurn_editsTheScheduleAMailBooked_withoutApproval() throws Exception {
        asAdmin("root");
        var booked = makeCronSchedule("m-6");
        booked.setMetadata(TurnOrigin.stampBooked(null, TurnOrigin.EMAIL));
        when(scheduleStore.readSchedule("m-6")).thenReturn(booked);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEquals(200, rest.updateSchedule("m-6", makeCronSchedule("m-6")).getStatus());
        }
    }

    @Test
    void mailTurn_mayCancelTheScheduleItBooked() throws Exception {
        asAdmin("root");
        when(scheduleStore.createSchedule(any())).thenReturn("m-3");
        var booked = makeCronSchedule(null);
        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEquals(201, rest.createSchedule(booked).getStatus());
            when(scheduleStore.readSchedule("m-3")).thenReturn(booked);

            assertEquals(204, rest.deleteSchedule("m-3").getStatus());
        }
        verify(scheduleStore).deleteSchedule("m-3");
    }

    @Test
    void mailTurn_mayNotTouchAnApprovalTimeoutWhoeverBookedIt() throws Exception {
        asAdmin("root");
        var timeout = makeCronSchedule("m-4");
        timeout.setMetadata(new HashMap<>(Map.of("hitlType", "hitl_timeout", TurnOrigin.BOOKED_KEY, TurnOrigin.EMAIL)));
        when(scheduleStore.readSchedule("m-4")).thenReturn(timeout);

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            assertEmailOriginRefusal(rest.deleteSchedule("m-4"));
            assertEmailOriginRefusal(rest.disableSchedule("m-4"));
            try (var approval = TurnOriginTestSupport.inboundApproved(true)) {
                assertEmailOriginRefusal(rest.updateSchedule("m-4", makeCronSchedule("m-4")));
            }
        }
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    private static void assertEmailOriginRefusal(Response response) {
        assertEquals(403, response.getStatus());
        assertEquals("EMAIL_ORIGIN", ((Map<?, ?>) response.getEntity()).get("errorCode"));
    }

    @Test
    void deleteSchedule_endsItsPersistentConversation() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("d-1");
        stored.setUserId("editor-1");
        stored.setPersistentConversationId("conv-1");
        when(scheduleStore.readSchedule("d-1")).thenReturn(stored);

        assertEquals(204, rest.deleteSchedule("d-1").getStatus());

        verify(scheduleStore).deleteSchedule("d-1");
        verify(fireExecutor).endPersistentConversation(stored);
    }

    @Test
    void deleteSchedule_downstreamStatusIsPreserved_notFlattenedTo500() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("s2");
        stored.setUserId("editor-1");
        when(scheduleStore.readSchedule("s2")).thenReturn(stored);
        doThrow(new NotFoundException("gone")).when(scheduleStore).deleteSchedule("s2");

        assertThrows(NotFoundException.class, () -> rest.deleteSchedule("s2"));
    }

    @Test
    void disableSchedule_ofAnotherUsersSchedule_forbiddenForEditor() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("s3");
        stored.setUserId("victim-42");
        when(scheduleStore.readSchedule("s3")).thenReturn(stored);

        Response response = rest.disableSchedule("s3");

        assertEquals(403, response.getStatus());
        verify(scheduleStore, never()).setScheduleEnabled(anyString(), anyBoolean(), any());
    }

    @Test
    void readSchedule_ofAnotherUsersSchedule_forbiddenForEditor() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("s4");
        stored.setUserId("victim-42");
        when(scheduleStore.readSchedule("s4")).thenReturn(stored);

        assertThrows(ForbiddenException.class, () -> rest.readSchedule("s4"));
    }

    @Test
    void readSchedule_ownSchedule_allowedForEditor() throws Exception {
        asEditor("editor-1");
        var stored = makeCronSchedule("s5");
        stored.setUserId("editor-1");
        when(scheduleStore.readSchedule("s5")).thenReturn(stored);

        assertEquals("s5", rest.readSchedule("s5").getId());
    }

    @Test
    void readAllSchedules_filtersOtherUsersSchedulesForEditor() throws Exception {
        asEditor("editor-1");
        var own = makeCronSchedule("own");
        own.setUserId("editor-1");
        var other = makeCronSchedule("other");
        other.setUserId("victim-42");
        var system = makeCronSchedule("system"); // userId null -> system/shared
        when(scheduleStore.readAllSchedules(anyInt(), anyInt(), eq(true), any())).thenReturn(List.of(own, other, system));

        List<ScheduleConfiguration> visible = rest.readAllSchedules(null, 500, 0);

        assertEquals(2, visible.size());
        assertTrue(visible.stream().noneMatch(s -> "victim-42".equals(s.getUserId())),
                "an editor must not see another user's schedule in the listing");
    }

    @Test
    void readAllSchedules_adminSeesAll() throws Exception {
        asAdmin("root");
        var own = makeCronSchedule("own");
        own.setUserId("editor-1");
        var other = makeCronSchedule("other");
        other.setUserId("victim-42");
        when(scheduleStore.readAllSchedules(anyInt(), anyInt(), eq(false), any())).thenReturn(List.of(own, other));

        assertEquals(2, rest.readAllSchedules(null, 500, 0).size());
        verify(scheduleStore).readAllSchedules(eq(500), eq(0), eq(false), eq(ScheduleOwnerScope.ALL));
    }

    /**
     * The owner filter is part of the store query, so limit/offset count only the
     * rows the caller may see. When it was applied to the fetched page, an editor
     * whose newest rows belonged to other users got a short or empty page, which
     * the documented paging contract (only a response holding exactly 'limit'
     * entries may be truncated) tells a client to treat as the end.
     */
    @Test
    void readAllSchedules_editorPageIsFilledWithOwnSchedules_whenNewerRowsBelongToOthers() throws Exception {
        asEditor("editor-1");
        var rows = new ArrayList<ScheduleConfiguration>(); // newest first, as the store orders them
        for (int i = 0; i < 5; i++) {
            var other = makeCronSchedule("other" + i);
            other.setUserId("victim-42");
            rows.add(other);
        }
        for (int i = 0; i < 3; i++) {
            var own = makeCronSchedule("own" + i);
            own.setUserId("editor-1");
            rows.add(own);
        }
        rows.add(makeCronSchedule("shared")); // no owner
        // A fake store honouring limit/offset and the pushed-down owner scope.
        when(scheduleStore.readAllSchedules(anyInt(), anyInt(), anyBoolean(), any())).thenAnswer(inv -> {
            int limit = inv.getArgument(0);
            int offset = inv.getArgument(1);
            ScheduleOwnerScope scope = inv.getArgument(3);
            return rows.stream().filter(s -> scope.admits(s.getUserId())).skip(offset).limit(limit).toList();
        });

        List<ScheduleConfiguration> firstPage = rest.readAllSchedules(null, 3, 0);
        List<ScheduleConfiguration> secondPage = rest.readAllSchedules(null, 3, 3);

        assertEquals(List.of("own0", "own1", "own2"), firstPage.stream().map(ScheduleConfiguration::getId).toList(),
                "a full first page of the editor's own schedules, not a short page of what survived a post-filter");
        assertEquals(List.of("shared"), secondPage.stream().map(ScheduleConfiguration::getId).toList());
        verify(scheduleStore, times(2)).readAllSchedules(anyInt(), anyInt(), eq(true),
                eq(ScheduleOwnerScope.visibleTo("editor-1").withTeamCadences()));
    }

    @Test
    void readAllSchedules_byAgentId_pushesTheEditorsOwnerScopeIntoTheQuery() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedulesByAgentId(anyString(), anyInt(), anyInt(), anyBoolean(), any())).thenReturn(List.of());

        rest.readAllSchedules("agent-1", 500, 0);

        verify(scheduleStore).readSchedulesByAgentId("agent-1", 500, 0, true, ScheduleOwnerScope.visibleTo("editor-1").withTeamCadences());
    }

    @Test
    void readAllSchedules_anonymousNonAdmin_scopedToSharedSchedulesOnly() throws Exception {
        when(identity.hasRole("eddi-admin")).thenReturn(false);
        when(identity.isAnonymous()).thenReturn(true);
        when(scheduleStore.readAllSchedules(anyInt(), anyInt(), anyBoolean(), any())).thenReturn(List.of());

        rest.readAllSchedules(null, 500, 0);

        verify(scheduleStore).readAllSchedules(500, 0, true, ScheduleOwnerScope.visibleTo(null).withTeamCadences());
    }

    // --- Ported from fix/workspace-authz-scoping: what main's owner scoping does
    // not cover (fire logs, the failed-fires view, HITL reads, team cadences,
    // forged cadence bodies, and the workspace rules for system schedules) ---

    @Test
    void readFireLogs_ofAnotherUsersSchedule_forbiddenForEditor() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("d1")).thenReturn(dreamSchedule("d1", "victim-42"));

        assertThrows(ForbiddenException.class, () -> rest.readFireLogs("d1", 10));
        verify(scheduleStore, never()).readFireLogs(any(), anyInt());
    }

    @Test
    void readFireLogs_ofADeletedSchedule_areAdminOnly() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("gone")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        assertThrows(NotFoundException.class, () -> rest.readFireLogs("gone", 10));

        asAdmin("root");
        when(scheduleStore.readFireLogs("gone", 10)).thenReturn(List.of());
        assertEquals(List.of(), rest.readFireLogs("gone", 10));
    }

    @Test
    void readSchedule_hidesHitlTimeoutsFromNonAdmins_likeTheListing() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("h1")).thenReturn(hitlSchedule("h1"));

        assertThrows(ForbiddenException.class, () -> rest.readSchedule("h1"));

        asAdmin("root");
        assertEquals("h1", rest.readSchedule("h1").getId());
    }

    @Test
    void readFailedFires_showsANonAdminOnlyTheSchedulesTheyCanSee() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readFailedFireLogs(anyInt())).thenReturn(List.of(
                failedFire("s-mine"), failedFire("s-theirs"), failedFire("s-mine"), failedFire("s-gone")));
        when(scheduleStore.readSchedule("s-mine")).thenReturn(dreamSchedule("s-mine", "editor-1"));
        when(scheduleStore.readSchedule("s-theirs")).thenReturn(dreamSchedule("s-theirs", "victim-42"));
        when(scheduleStore.readSchedule("s-gone")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        List<ScheduleFireLog> visible = rest.readFailedFires(50);

        assertEquals(List.of("s-mine", "s-mine"), visible.stream().map(ScheduleFireLog::scheduleId).toList(),
                "another user's failed dream run must not leak its conversation id and error text");
        verify(scheduleStore, times(1)).readSchedule("s-mine");
    }

    @Test
    void readFailedFires_adminSeesEverything() throws Exception {
        asAdmin("root");
        when(scheduleStore.readFailedFireLogs(anyInt())).thenReturn(List.of(failedFire("s-theirs"), failedFire("s-gone")));

        assertEquals(2, rest.readFailedFires(50).size());
        verify(scheduleStore, never()).readSchedule(any());
    }

    @Test
    void enforced_listing_showsOnlyOwnSharedSchedules_unlessTheCallerMayEditTheAgent() throws Exception {
        asEditor("editor-1");
        ResourceAccessGuard guard = enforcedGuard();
        when(guard.hasAccess("team-agent", AccessLevel.EDIT)).thenReturn(true);
        when(scheduleStore.readAllSchedules(anyInt(), anyInt(), anyBoolean(), any())).thenReturn(List.of());
        when(scheduleStore.readSchedulesByAgentId(anyString(), anyInt(), anyInt(), anyBoolean(), any())).thenReturn(List.of());

        rest.readAllSchedules(null, 50, 0);
        rest.readAllSchedules("team-agent", 50, 0);
        rest.readAllSchedules("other-agent", 50, 0);

        var ownShared = ScheduleOwnerScope.visibleTo("editor-1").sharedOnlyIfCreatedByCaller();
        verify(scheduleStore).readAllSchedules(50, 0, true, ownShared);
        verify(scheduleStore).readSchedulesByAgentId("team-agent", 50, 0, true, ScheduleOwnerScope.visibleTo("editor-1"));
        verify(scheduleStore).readSchedulesByAgentId("other-agent", 50, 0, true, ownShared);
    }

    @Test
    void enforced_systemScheduleOfAnotherTeam_cannotBeReadOrDeleted_butItsCreatorCan() throws Exception {
        asEditor("editor-1");
        enforcedGuard();
        when(scheduleStore.readSchedule("s-other")).thenReturn(systemSchedule("s-other", "someone-else"));
        when(scheduleStore.readSchedule("s-mine")).thenReturn(systemSchedule("s-mine", "editor-1"));

        assertThrows(ForbiddenException.class, () -> rest.readSchedule("s-other"));
        assertEquals(403, rest.deleteSchedule("s-other").getStatus());
        assertEquals(204, rest.deleteSchedule("s-mine").getStatus());

        verify(scheduleStore, never()).deleteSchedule("s-other");
        verify(scheduleStore).deleteSchedule("s-mine");
    }

    @Test
    void enforced_systemSchedule_isManageableByAnEditorOfItsAgent() throws Exception {
        asEditor("editor-1");
        ResourceAccessGuard guard = enforcedGuard();
        when(guard.hasAccess("agent-1", AccessLevel.EDIT)).thenReturn(true);
        when(scheduleStore.readSchedule("s-team")).thenReturn(systemSchedule("s-team", "colleague"));

        assertEquals(204, rest.deleteSchedule("s-team").getStatus());
    }

    @Test
    void enforced_systemScheduleOfAnotherTeam_cannotBeUpdated() throws Exception {
        asEditor("editor-1");
        enforcedGuard();
        when(scheduleStore.readSchedule("s-other")).thenReturn(systemSchedule("s-other", "someone-else"));

        assertEquals(403, rest.updateSchedule("s-other", makeCronSchedule("s-other")).getStatus());
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    @Test
    void teamCadence_isReadableWithViewAndManageableWithEditOnTheGroup() throws Exception {
        asEditor("editor-1");
        ResourceAccessGuard guard = enforcedGuard();
        when(scheduleStore.readSchedule("c1")).thenReturn(cadenceSchedule("c1", "creator", "g1"));
        when(guard.hasAccess("g1", AccessLevel.VIEW)).thenReturn(true);

        assertEquals("c1", rest.readSchedule("c1").getId(), "a co-member of the group sees the cadence");
        assertEquals(403, rest.disableSchedule("c1").getStatus(), "VIEW does not let them toggle it");

        when(guard.hasAccess("g1", AccessLevel.EDIT)).thenReturn(true);
        assertEquals(200, rest.disableSchedule("c1").getStatus(), "a co-editor may toggle it");
    }

    @Test
    void teamCadence_withWorkspacesOff_isVisibleToEveryEditor() throws Exception {
        asEditor("editor-1");
        when(scheduleStore.readSchedule("c1")).thenReturn(cadenceSchedule("c1", "creator", "g1"));

        assertEquals("c1", rest.readSchedule("c1").getId());
    }

    @Test
    void anotherUsersPersonalSchedule_isNotAdmittedByGroupAccess() throws Exception {
        // Only a cadence is reachable through its group; a dream schedule is personal.
        asEditor("editor-1");
        when(scheduleStore.readSchedule("d1")).thenReturn(dreamSchedule("d1", "victim-42"));

        assertThrows(ForbiddenException.class, () -> rest.readSchedule("d1"));
    }

    @Test
    void create_withTeamCadenceMetadata_isRejected() throws Exception {
        var forged = makeCronSchedule(null);
        forged.setMetadata(Map.of("teamCadenceType", "team_cadence", "groupId", "victim-group", "cadenceId", "c1"));

        Response response = rest.createSchedule(forged);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void update_toTeamCadenceMetadata_isRejected() throws Exception {
        when(scheduleStore.readSchedule("s1")).thenReturn(makeCronSchedule("s1"));
        var forged = makeCronSchedule("s1");
        forged.setMetadata(Map.of("teamCadenceType", "team_cadence", "groupId", "victim-group", "cadenceId", "c1"));

        Response response = rest.updateSchedule("s1", forged);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(any(), any());
    }

    @Test
    void update_ofACadenceEchoingItsOwnMarkers_isAllowed() throws Exception {
        // A read-modify-write of a cadence's cron sends its markers back; that is not
        // a forgery. guardManagedSchedule has already required EDIT on the group.
        asEditor("editor-1");
        when(scheduleStore.readSchedule("c1")).thenReturn(cadenceSchedule("c1", "editor-1", "g1"));
        var body = cadenceSchedule("c1", "editor-1", "g1");
        body.setCronExpression("0 9 * * 1");

        assertEquals(200, rest.updateSchedule("c1", body).getStatus());
        verify(scheduleStore).updateSchedule(eq("c1"), any());

        var repointed = cadenceSchedule("c1", "editor-1", "other-group");
        assertEquals(400, rest.updateSchedule("c1", repointed).getStatus(), "naming another group is a forgery");
    }

    @Test
    void fireNow_teamCadence_requiresEditOnTheGroup() throws Exception {
        asEditor("editor-1");
        ResourceAccessGuard guard = enforcedGuard();
        var cadence = cadenceSchedule("c-sched", "editor-1", "victim-group");
        when(scheduleStore.readSchedule("c-sched")).thenReturn(cadence);
        doThrow(new ForbiddenException("no")).when(guard)
                .requireAccess("victim-group", AccessLevel.EDIT, "group");

        assertThrows(ForbiddenException.class, () -> rest.fireNow("c-sched"));
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_ingestionWithoutEditOnTheKnowledgeBase_is403NotAServerError() throws Exception {
        asEditor("editor-1");
        ResourceAccessGuard guard = enforcedGuard();
        var ingestion = makeCronSchedule("i1");
        ingestion.setMetadata(RagIngestionSchedules.metadata("kb-1", 1, "src-1"));
        when(scheduleStore.readSchedule("i1")).thenReturn(ingestion);
        doThrow(new ForbiddenException("no")).when(guard).requireAccess("kb-1", AccessLevel.EDIT, "RAG configuration");

        assertThrows(ForbiddenException.class, () -> rest.fireNow("i1"));
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_ingestionWithoutUseOnTheSourceConnection_is403AndDoesNotFire() throws Exception {
        asEditor("editor-1");
        enforcedGuard();
        var ingestion = makeCronSchedule("i2");
        ingestion.setMetadata(RagIngestionSchedules.metadata("kb-1", 3, "src-1"));
        when(scheduleStore.readSchedule("i2")).thenReturn(ingestion);
        var source = new IngestionSource();
        source.setId("src-1");
        var knowledgeBase = new RagConfiguration();
        knowledgeBase.setSources(List.of(source));
        var ragStore = mock(IRagStore.class);
        // The version the fire itself will run, from the schedule's metadata.
        when(ragStore.read("kb-1", 3)).thenReturn(knowledgeBase);
        var access = mock(SourceConnectionAccess.class);
        doThrow(new ForbiddenException("no usable connection")).when(access).requireMayUse(source);
        setField(rest, "ragStore", ragStore);
        setField(rest, "sourceConnectionAccess", access);

        assertThrows(ForbiddenException.class, () -> rest.fireNow("i2"));
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_aPersonalKnowledgeBase_isForItsOwnerOnly() throws Exception {
        asEditor("editor-1");
        enforcedGuard();
        var ingestion = makeCronSchedule("i5");
        ingestion.setMetadata(RagIngestionSchedules.metadata("kb-1", 3, "src-1"));
        when(scheduleStore.readSchedule("i5")).thenReturn(ingestion);
        var ragStore = mock(IRagStore.class);
        when(ragStore.read("kb-1", 3)).thenReturn(PersonalKnowledgeBases.ownedBy("alice"));
        setField(rest, "ragStore", ragStore);
        setField(rest, "sourceConnectionAccess", mock(SourceConnectionAccess.class));

        assertThrows(ForbiddenException.class, () -> rest.fireNow("i5"));
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_continuationChecksTheConnectionOfTheCurrentVersion() throws Exception {
        asEditor("editor-1");
        enforcedGuard();
        var continuation = makeCronSchedule("i4");
        continuation.setMetadata(RagIngestionSchedules.continuationMetadata("kb-1", "src-1"));
        when(scheduleStore.readSchedule("i4")).thenReturn(continuation);
        var source = new IngestionSource();
        source.setId("src-1");
        var current = new RagConfiguration();
        current.setSources(List.of(source));
        var ragStore = mock(IRagStore.class);
        var currentId = mock(IResourceStore.IResourceId.class);
        when(currentId.getVersion()).thenReturn(4);
        when(ragStore.getCurrentResourceId("kb-1")).thenReturn(currentId);
        when(ragStore.read("kb-1", 4)).thenReturn(current);
        var access = mock(SourceConnectionAccess.class);
        doThrow(new ForbiddenException("no usable connection")).when(access).requireMayUse(source);
        setField(rest, "ragStore", ragStore);
        setField(rest, "sourceConnectionAccess", access);

        assertThrows(ForbiddenException.class, () -> rest.fireNow("i4"));
        verify(ragStore, never()).read("kb-1", 1);
        verify(ragStore).read("kb-1", 4);
        verify(access).requireMayUse(source);
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    @Test
    void fireNow_ingestionWhoseKnowledgeBaseCannotBeRead_isRefusedNotWavedThrough() throws Exception {
        asEditor("editor-1");
        enforcedGuard();
        var ingestion = makeCronSchedule("i3");
        ingestion.setMetadata(RagIngestionSchedules.metadata("kb-1", 1, "src-1"));
        when(scheduleStore.readSchedule("i3")).thenReturn(ingestion);
        var ragStore = mock(IRagStore.class);
        when(ragStore.read("kb-1", 1)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        setField(rest, "ragStore", ragStore);
        setField(rest, "sourceConnectionAccess", mock(SourceConnectionAccess.class));

        assertThrows(ForbiddenException.class, () -> rest.fireNow("i3"));
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }

    // --- email poll schedules: minted by the channel store only ---

    @Test
    void createSchedule_declaringAnEmailPoll_isRefused() throws Exception {
        asAdmin("root");
        var forged = makeCronSchedule("e1");
        forged.setName(EmailPollSchedules.scheduleName("someone-elses-integration"));
        forged.setMetadata(EmailPollSchedules.metadata("someone-elses-integration"));

        Response response = rest.createSchedule(forged);

        assertEquals(400, response.getStatus());
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    void updateSchedule_ofStoredEmailPoll_isRefusedEvenWithoutMetadataInTheBody() throws Exception {
        asAdmin("root");
        var stored = makeCronSchedule("e2");
        stored.setName(EmailPollSchedules.scheduleName("int-1"));
        stored.setUserId("system:scheduler");
        stored.setMetadata(EmailPollSchedules.metadata("int-1"));
        when(scheduleStore.readSchedule("e2")).thenReturn(stored);

        Response response = rest.updateSchedule("e2", makeCronSchedule("e2"));

        assertEquals(409, response.getStatus());
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    @Test
    void fireNow_emailPollWithoutEditOnTheIntegration_isForbidden() throws Exception {
        asEditor("editor-1");
        ResourceAccessGuard guard = enforcedGuard();
        var poll = makeCronSchedule("e3");
        poll.setMetadata(EmailPollSchedules.metadata("int-1"));
        when(scheduleStore.readSchedule("e3")).thenReturn(poll);
        doThrow(new ForbiddenException("no")).when(guard).requireAccess("int-1", AccessLevel.EDIT, "channel integration");

        assertThrows(ForbiddenException.class, () -> rest.fireNow("e3"));
        verify(fireExecutor, never()).fire(any(), any(), anyInt());
    }
}
