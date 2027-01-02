/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.alerts.AlertSchedules;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointSchedules;
import ai.labs.eddi.engine.documents.job.DocumentJobSchedules;
import ai.labs.eddi.engine.documents.library.DocumentLibrarySchedules;
import ai.labs.eddi.engine.health.HealthSchedules;
import ai.labs.eddi.engine.hitl.oversight.autonomy.HitlAutonomySchedules;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.ScheduleOwnerScope;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.schedule.model.ScheduleTiming;
import ai.labs.eddi.engine.security.TurnOrigin;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link PostgresScheduleStore} using Testcontainers.
 * <p>
 * Covers the full schedule lifecycle: CRUD, enable/disable, claiming,
 * completion/failure state transitions, dead-lettering, requeue, and fire log
 * persistence.
 *
 * @since 6.0.0
 */
@DisplayName("PostgresScheduleStore IT")
class PostgresScheduleStoreTest extends PostgresTestBase {

    private static PostgresScheduleStore store;
    private static DataSource ds;

    @BeforeAll
    static void init() {
        var dsInstance = createDataSourceInstance();
        ds = dsInstance.get();
        store = new PostgresScheduleStore(dsInstance,
                new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false)),
                100);
    }

    @BeforeEach
    void clean() {
        try {
            truncateTables(ds, "eddi_schedules", "eddi_schedule_fire_logs");
        } catch (SQLException ignored) {
        }
    }

    // ─── CRUD ───────────────────────────────────────────────────

    @Nested
    @DisplayName("CRUD")
    class Crud {

        @Test
        @DisplayName("createSchedule + readSchedule round-trip")
        void createAndRead() throws Exception {
            var config = createCronSchedule("Daily Digest", "agent1", "tenant1");
            String id = store.createSchedule(config);
            assertNotNull(id);

            var found = store.readSchedule(id);
            assertEquals(id, found.getId());
            assertEquals("Daily Digest", found.getName());
            assertEquals("agent1", found.getAgentId());
            assertEquals("tenant1", found.getTenantId());
            assertEquals(TriggerType.CRON, found.getTriggerType());
            assertEquals("0 9 * * MON-FRI", found.getCronExpression());
            assertTrue(found.isEnabled());
            assertEquals(FireStatus.PENDING, found.getFireStatus());
        }

        @Test
        @DisplayName("readSchedule non-existent — throws ResourceNotFoundException")
        void readNonExistent() {
            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> store.readSchedule("nonexistent-id"));
        }

        @Test
        @DisplayName("Finding #5 parity: HITL metadata survives create/read round-trip")
        void metadataRoundTrip() throws Exception {
            var config = createCronSchedule("HITL timeout", "agent1", "t");
            config.setMetadata(Map.of("hitlType", "hitl_timeout", "policy", "AUTO_APPROVE",
                    "surface", "regular", "conversationId", "conv-xyz"));
            String id = store.createSchedule(config);

            var found = store.readSchedule(id);
            assertNotNull(found.getMetadata());
            assertEquals("hitl_timeout", found.getMetadata().get("hitlType"));
            assertEquals("AUTO_APPROVE", found.getMetadata().get("policy"));
            assertEquals("conv-xyz", found.getMetadata().get("conversationId"));
        }

        @Test
        @DisplayName("updateSchedule — modifies fields")
        void updateSchedule() throws Exception {
            var config = createCronSchedule("Original", "agent1", "t");
            String id = store.createSchedule(config);

            config.setName("Updated Name");
            store.updateSchedule(id, config);

            var found = store.readSchedule(id);
            assertEquals("Updated Name", found.getName());
        }

        @Test
        @DisplayName("updateSchedule — a disable between snapshot and save is not overwritten")
        void updateKeepsAConcurrentDisable() throws Exception {
            String id = store.createSchedule(createCronSchedule("Race", "agent1", "t"));

            // An editor reads the schedule (enabled) ...
            var snapshot = store.readSchedule(id);
            assertTrue(snapshot.isEnabled());
            // ... another operator disables it ...
            store.setScheduleEnabled(id, false, null);
            // ... and the editor saves the stale copy.
            snapshot.setName("Edited");
            store.updateSchedule(id, snapshot);

            var found = store.readSchedule(id);
            assertEquals("Edited", found.getName(), "the edit itself lands");
            assertFalse(found.isEnabled(), "the stale enabled=true must not re-enable the schedule");
        }

        @Test
        @DisplayName("updateSchedule — never disables either; enabled changes only via setScheduleEnabled")
        void updateDoesNotDisable() throws Exception {
            String id = store.createSchedule(createCronSchedule("Stay on", "agent1", "t"));
            var body = store.readSchedule(id);
            body.setEnabled(false);
            store.updateSchedule(id, body);

            assertTrue(store.readSchedule(id).isEnabled());
        }

        @Test
        @DisplayName("update — a stored origin taint survives a clean write from a copy read before it was set")
        void updateKeepsStoredTurnOrigin() throws Exception {
            String id = store.createSchedule(createCronSchedule("Taint", "agent1", "t"));
            var staleCopy = store.readSchedule(id);

            // A tainted turn's edit lands (stored as a caller sent it: not canonical) ...
            var tainted = store.readSchedule(id);
            tainted.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, " Email ")));
            store.updateSchedule(id, tainted);
            // ... then a clean edit of the copy read before it.
            staleCopy.setName("Edited");
            staleCopy.setMetadata(new HashMap<>(Map.of("note", "clean")));
            store.updateSchedule(id, staleCopy);

            var found = store.readSchedule(id);
            assertEquals("Edited", found.getName(), "the edit itself lands");
            assertEquals("clean", found.getMetadata().get("note"));
            assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(found.getMetadata()), "the taint is sticky");

            // A copy that carries no metadata at all keeps it too.
            staleCopy.setMetadata(null);
            store.updateSchedule(id, staleCopy);
            assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(store.readSchedule(id).getMetadata()));
        }

        @Test
        @DisplayName("origin taint — feed is kept like email, and no write lowers email to feed")
        void originIsOnlyEverRaised() throws Exception {
            String id = store.createSchedule(createCronSchedule("Feed", "agent1", "t"));
            var body = store.readSchedule(id);
            body.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.FEED)));
            store.updateSchedule(id, body);

            var clean = store.readSchedule(id);
            clean.setMetadata(new HashMap<>(Map.of("note", "clean")));
            store.updateSchedule(id, clean);
            assertEquals(TurnOrigin.FEED, TurnOrigin.fromMetadata(store.readSchedule(id).getMetadata()), "feed is sticky");
            assertEquals("clean", store.readSchedule(id).getMetadata().get("note"));

            store.setTurnOrigin(id, TurnOrigin.EMAIL);
            assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(store.readSchedule(id).getMetadata()));
            store.setTurnOrigin(id, TurnOrigin.FEED);
            assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(store.readSchedule(id).getMetadata()), "set does not lower");

            var lower = store.readSchedule(id);
            lower.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.FEED)));
            store.updateSchedule(id, lower);
            assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(store.readSchedule(id).getMetadata()), "an edit does not lower");

            assertTrue(store.enableIfTimingUnchanged(id, Instant.now().plusSeconds(60),
                    ScheduleTiming.of(store.readSchedule(id)), TurnOrigin.FEED));
            assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(store.readSchedule(id).getMetadata()), "enable does not lower");

            String fresh = store.createSchedule(createCronSchedule("Fresh", "agent1", "t"));
            store.setTurnOrigin(fresh, TurnOrigin.FEED);
            assertEquals(TurnOrigin.FEED, TurnOrigin.fromMetadata(store.readSchedule(fresh).getMetadata()));
        }

        @Test
        @DisplayName("update — a clean schedule's clean write stays clean")
        void updateOfCleanScheduleStaysClean() throws Exception {
            String id = store.createSchedule(createCronSchedule("Taint", "agent1", "t"));
            var body = store.readSchedule(id);
            body.setMetadata(new HashMap<>(Map.of("note", "x")));
            store.updateSchedule(id, body);

            var found = store.readSchedule(id);
            assertNull(TurnOrigin.fromMetadata(found.getMetadata()));
            assertEquals("x", found.getMetadata().get("note"));
        }

        @Test
        @DisplayName("setTurnOrigin — stamps the origin alone: an edit committed after the stamping path read the schedule survives")
        void setTurnOriginKeepsAConcurrentEdit() throws Exception {
            var created = createCronSchedule("Taint", "agent1", "t");
            created.setMetadata(new HashMap<>(Map.of("note", "kept")));
            String id = store.createSchedule(created);
            // The retry/enable/dismiss path reads the schedule to decide whether to stamp
            // ...
            var readByStampingPath = store.readSchedule(id);
            // ... a configuration edit lands in between ...
            var edit = store.readSchedule(id);
            edit.setName("Edited");
            edit.setMessage("edited message");
            edit.setCronExpression("0 30 * * * ?");
            store.updateSchedule(id, edit);
            // ... and the stamp follows.
            assertNull(TurnOrigin.fromMetadata(readByStampingPath.getMetadata()));
            store.setTurnOrigin(id, TurnOrigin.EMAIL);

            var found = store.readSchedule(id);
            assertEquals("Edited", found.getName(), "the edit is not reverted");
            assertEquals("edited message", found.getMessage());
            assertEquals("0 30 * * * ?", found.getCronExpression());
            assertEquals("kept", found.getMetadata().get("note"), "other metadata stays");
            assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(found.getMetadata()));
        }

        @Test
        @DisplayName("setTurnOrigin — a schedule stored without metadata gets one holding the origin; a null origin writes nothing")
        void setTurnOriginWithoutMetadata() throws Exception {
            var created = createCronSchedule("Taint", "agent1", "t");
            created.setMetadata(null);
            String id = store.createSchedule(created);

            store.setTurnOrigin(id, null);
            assertNull(TurnOrigin.fromMetadata(store.readSchedule(id).getMetadata()));

            store.setTurnOrigin(id, TurnOrigin.EMAIL);
            assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(store.readSchedule(id).getMetadata()));
        }

        @Test
        @DisplayName("setTurnOrigin non-existent — throws ResourceNotFoundException")
        void setTurnOriginNotFound() {
            assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.setTurnOrigin("ghost", TurnOrigin.EMAIL));
        }

        @Test
        @DisplayName("updateSchedule non-existent — throws ResourceNotFoundException")
        void updateNonExistent() {
            var config = createCronSchedule("N/A", "a", "t");
            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> store.updateSchedule("nonexistent", config));
        }

        @Test
        @DisplayName("readScheduleByName — finds the schedule a system writer named, and nothing for an unknown name")
        void readByName() throws Exception {
            String id = store.createSchedule(createCronSchedule("rag-ingestion:kb-1:src-1", "a", "t"));

            assertEquals(id, store.readScheduleByName("rag-ingestion:kb-1:src-1").orElseThrow().getId());
            assertTrue(store.readScheduleByName("rag-ingestion:kb-1:src-2").isEmpty());
        }

        @Test
        @DisplayName("deleteSchedule — removes schedule")
        void deleteSchedule() throws Exception {
            String id = store.createSchedule(createCronSchedule("Temp", "a", "t"));
            store.deleteSchedule(id);

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> store.readSchedule(id));
        }

        @Test
        @DisplayName("deleteSchedulesByAgentId — cascades correctly")
        void deleteByAgent() throws Exception {
            store.createSchedule(createCronSchedule("S1", "agentX", "t"));
            store.createSchedule(createCronSchedule("S2", "agentX", "t"));
            store.createSchedule(createCronSchedule("S3", "agentY", "t"));

            int deleted = store.deleteSchedulesByAgentId("agentX");
            assertEquals(2, deleted);

            assertEquals(0, store.readSchedulesByAgentId("agentX").size());
            assertEquals(1, store.readSchedulesByAgentId("agentY").size());
        }
    }

    // ─── List queries ───────────────────────────────────────────

    @Nested
    @DisplayName("List queries")
    class ListQueries {

        @Test
        @DisplayName("readAllSchedules — respects limit")
        void readAll() throws Exception {
            for (int i = 0; i < 5; i++) {
                store.createSchedule(createCronSchedule("S" + i, "a" + i, "t"));
            }

            assertEquals(5, store.readAllSchedules(10).size());
            assertEquals(3, store.readAllSchedules(3).size());
        }

        @Test
        @DisplayName("readSchedulesByAgentId — filters by agent")
        void readByAgent() throws Exception {
            store.createSchedule(createCronSchedule("S1", "agentA", "t"));
            store.createSchedule(createCronSchedule("S2", "agentA", "t"));
            store.createSchedule(createCronSchedule("S3", "agentB", "t"));

            assertEquals(2, store.readSchedulesByAgentId("agentA").size());
            assertEquals(1, store.readSchedulesByAgentId("agentB").size());
            assertEquals(0, store.readSchedulesByAgentId("agentC").size());
        }

        @Test
        @DisplayName("owner scope is part of the query: limit/offset count only the caller's own and shared schedules")
        void ownerScopedPaging() throws Exception {
            for (int i = 0; i < 5; i++) {
                store.createSchedule(owned(createCronSchedule("other" + i, "a", "t"), "victim-42"));
            }
            for (int i = 0; i < 3; i++) {
                store.createSchedule(owned(createCronSchedule("own" + i, "a", "t"), "editor-1"));
            }
            store.createSchedule(createCronSchedule("unowned", "a", "t"));
            store.createSchedule(owned(createCronSchedule("blank", "a", "t"), "  "));
            store.createSchedule(owned(createCronSchedule("system", "a", "t"), ScheduleOwnerScope.SHARED_OWNER));
            store.createSchedule(owned(createCronSchedule("own-other-agent", "b", "t"), "editor-1"));

            var editor = ScheduleOwnerScope.visibleTo("editor-1");
            // excludeHitlTimeouts=true as well, so the two clauses are composed
            var firstPage = store.readAllSchedules(4, 0, true, editor);
            var secondPage = store.readAllSchedules(4, 4, true, editor);
            assertEquals(4, firstPage.size(), "a full first page of the caller's visible rows");
            assertEquals(3, secondPage.size());
            var seen = new HashSet<String>();
            firstPage.forEach(s -> seen.add(s.getName()));
            secondPage.forEach(s -> seen.add(s.getName()));
            assertEquals(Set.of("own0", "own1", "own2", "unowned", "blank", "system", "own-other-agent"), seen);

            assertEquals(4, store.readAllSchedules(4, 0, false, editor).size(), "owner clause alone, as the WHERE");

            var byAgent = store.readSchedulesByAgentId("a", 100, 0, true, editor);
            assertEquals(6, byAgent.size());
            assertTrue(byAgent.stream().noneMatch(s -> "victim-42".equals(s.getUserId())));
            assertEquals(6, store.readSchedulesByAgentId("a", 100, 0, false, editor).size());

            assertEquals(3, store.readAllSchedules(100, 0, true, ScheduleOwnerScope.visibleTo(null)).size(),
                    "a caller with no id sees only shared schedules");
            assertEquals(12, store.readAllSchedules(100, 0, false, ScheduleOwnerScope.ALL).size());
            assertEquals(12, store.readAllSchedules(100, 0, false).size(), "the unscoped overload filters nothing");
        }

        /**
         * The workspace refinements of the owner scope run in the query against a real
         * database: shared rows only when the caller created them, and every team
         * cadence only when asked.
         */
        @Test
        @DisplayName("owner scope refinements — shared rows by creator, team cadences on request")
        void ownerScopeRefinements() throws Exception {
            var mine = owned(createCronSchedule("mine", "a", "t"), "alice");
            var theirs = owned(createCronSchedule("theirs", "a", "t"), "bob");
            var systemByAlice = owned(createCronSchedule("system-by-alice", "a", "t"), ScheduleOwnerScope.SHARED_OWNER);
            systemByAlice.setCreatedBy("alice");
            var systemByBob = owned(createCronSchedule("system-by-bob", "a", "t"), ScheduleOwnerScope.SHARED_OWNER);
            systemByBob.setCreatedBy("bob");
            var legacy = createCronSchedule("legacy-no-user", "a", "t");
            var bobsCadence = owned(createCronSchedule("bobs-cadence", "a", "t"), "bob");
            bobsCadence.setMetadata(Map.of("teamCadenceType", "team_cadence", "groupId", "g1", "cadenceId", "c1"));
            for (var s : List.of(mine, theirs, systemByAlice, systemByBob, legacy, bobsCadence)) {
                store.createSchedule(s);
            }

            var alice = ScheduleOwnerScope.visibleTo("alice");
            assertEquals(Set.of("mine", "system-by-alice"),
                    names(store.readAllSchedules(100, 0, false, alice.sharedOnlyIfCreatedByCaller())));
            assertEquals(Set.of("mine", "system-by-alice", "system-by-bob", "legacy-no-user"),
                    names(store.readAllSchedules(100, 0, false, alice)));
            assertEquals(Set.of("mine", "system-by-alice", "system-by-bob", "legacy-no-user", "bobs-cadence"),
                    names(store.readAllSchedules(100, 0, false, alice.withTeamCadences())));
            assertEquals(Set.of("mine", "system-by-alice"), names(store.readSchedulesByAgentId("a", 100, 0, true,
                    alice.sharedOnlyIfCreatedByCaller())));
            assertEquals(Set.of(), names(store.readAllSchedules(100, 0, false,
                    ScheduleOwnerScope.visibleTo(null).sharedOnlyIfCreatedByCaller())),
                    "no caller id and shared rows restricted to their creator admits nothing");
        }

        private Set<String> names(List<ScheduleConfiguration> schedules) {
            Set<String> names = new HashSet<>();
            schedules.forEach(s -> names.add(s.getName()));
            return names;
        }
    }

    @Test
    @DisplayName("the startup count of ownerless schedules leaves out the deployment's maintenance schedules")
    void maintenanceSchedulesAreNotUnattributable() throws Exception {
        var alerts = createCronSchedule(AlertSchedules.SCHEDULE_NAME, "a", "t");
        alerts.setMetadata(AlertSchedules.maintenanceMetadata());
        store.createSchedule(alerts);
        var autonomy = createCronSchedule(HitlAutonomySchedules.SCHEDULE_NAME, "a", "t");
        autonomy.setMetadata(HitlAutonomySchedules.maintenanceMetadata());
        store.createSchedule(autonomy);
        for (var system : Map.of(HealthSchedules.SCHEDULE_NAME, HealthSchedules.rollupMetadata(),
                DocumentJobSchedules.SCHEDULE_NAME, DocumentJobSchedules.sweeperMetadata(),
                DocumentLibrarySchedules.SCHEDULE_NAME, DocumentLibrarySchedules.reaperMetadata(),
                AuditCheckpointSchedules.SCHEDULE_NAME, AuditCheckpointSchedules.checkpointMetadata()).entrySet()) {
            var schedule = createCronSchedule(system.getKey(), "a", "t");
            schedule.setMetadata(system.getValue());
            store.createSchedule(schedule);
        }
        var hitl = createCronSchedule("HITL timeout", "a", "t");
        hitl.setMetadata(Map.of("hitlType", "hitl_timeout"));
        store.createSchedule(hitl);
        store.createSchedule(createCronSchedule("legacy", "a", "t"));
        store.createSchedule(owned(createCronSchedule("mine", "a", "t"), "alice"));

        try (var conn = ds.getConnection();
                var stmt = conn.createStatement();
                var rs = stmt.executeQuery(PostgresScheduleStore.UNATTRIBUTABLE_SCHEDULES_QUERY)) {
            assertTrue(rs.next());
            assertEquals(2, rs.getLong(1), "the ownerless HITL timeout and legacy rows count, the maintenance schedules do not");
        }
    }

    private static ScheduleConfiguration owned(ScheduleConfiguration cfg, String userId) {
        cfg.setUserId(userId);
        return cfg;
    }

    // ─── Enable/Disable ─────────────────────────────────────────

    @Nested
    @DisplayName("Enable/Disable")
    class EnableDisable {

        @Test
        @DisplayName("setScheduleEnabled — enables with nextFire")
        void enableWithNextFire() throws Exception {
            var config = createCronSchedule("S1", "a", "t");
            config.setEnabled(false);
            String id = store.createSchedule(config);

            Instant nextFire = Instant.now().plus(1, ChronoUnit.HOURS);
            store.setScheduleEnabled(id, true, nextFire);

            var found = store.readSchedule(id);
            assertTrue(found.isEnabled());
            assertNotNull(found.getNextFire());
            assertEquals(FireStatus.PENDING, found.getFireStatus());
        }

        @Test
        @DisplayName("setScheduleEnabled — disables")
        void disable() throws Exception {
            String id = store.createSchedule(createCronSchedule("S", "a", "t"));
            store.setScheduleEnabled(id, false, null);

            assertFalse(store.readSchedule(id).isEnabled());
        }

        @Test
        @DisplayName("setScheduleEnabled non-existent — throws ResourceNotFoundException")
        void nonExistent() {
            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> store.setScheduleEnabled("ghost", true, Instant.now()));
        }

        @Test
        @DisplayName("setScheduleEnabled true (the deploy hook) — a row a fire holds keeps its claim, so that fire can still complete it")
        void enableKeepsRunningFiresClaim() throws Exception {
            var config = createCronSchedule("Running", "a", "t");
            Instant due = Instant.now().minusSeconds(60);
            config.setNextFire(due);
            String id = store.createSchedule(config);
            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            String fireId = store.readSchedule(id).getFireId();
            assertTrue(store.recordOccurrenceConversation(id, id + "@1000", "conv-1", null, fireId));

            // The agent is undeployed and deployed again while the fire runs.
            store.setScheduleEnabled(id, false, null, ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
            store.setScheduleEnabled(id, true, Instant.now().plusSeconds(3600));

            var read = store.readSchedule(id);
            assertTrue(read.isEnabled());
            assertNull(read.getDisabledReason());
            assertEquals(FireStatus.CLAIMED, read.getFireStatus(), "a PENDING row would be claimed a second time while the fire runs");
            assertEquals(fireId, read.getFireId());
            assertEquals(due.toEpochMilli(), read.getNextFire().toEpochMilli(), "the running fire sets the next fire when it ends");
            assertEquals(id + "@1000", read.getOccurrenceRunId(), "the running fire's retries still need its occurrence");
            assertEquals("conv-1", read.getOccurrenceConversationId());
            assertFalse(store.tryClaim(id, "node-2", Instant.now(), Duration.ofMinutes(5)).isPresent());

            Instant next = Instant.now().plusSeconds(7200);
            store.markCompleted(id, fireId, next);
            assertEquals(FireStatus.PENDING, store.readSchedule(id).getFireStatus(), "the fire's own completion still matches its claim");
            assertEquals(next.toEpochMilli(), store.readSchedule(id).getNextFire().toEpochMilli());
        }

        @Test
        @DisplayName("setScheduleEnabled true — a failed row is still reset to PENDING, with and without a nextFire")
        void enableResetsFailedRow() throws Exception {
            for (Instant nextFire : new Instant[]{null, Instant.now().plusSeconds(3600)}) {
                var config = createCronSchedule("Failed", "a", "t");
                config.setNextFire(Instant.now().minusSeconds(60));
                String id = store.createSchedule(config);
                assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
                store.markFailed(id, Instant.now().plusSeconds(600));
                store.setScheduleEnabled(id, false, null);

                store.setScheduleEnabled(id, true, nextFire);

                var read = store.readSchedule(id);
                assertEquals(FireStatus.PENDING, read.getFireStatus());
                assertEquals(0, read.getFailCount());
                assertNull(read.getNextRetryAt());
                if (nextFire != null) {
                    assertEquals(nextFire.toEpochMilli(), read.getNextFire().toEpochMilli());
                }
            }
        }

        @Test
        @DisplayName("readSchedulesByAgentId(agentId) — returns every row of the agent, also beyond 500")
        void readsEveryScheduleOfAnAgent() throws Exception {
            for (int i = 0; i < 510; i++) {
                store.createSchedule(createCronSchedule("bulk-" + i, "busy-agent", "t"));
            }
            store.createSchedule(createCronSchedule("other", "other-agent", "t"));

            assertEquals(510, store.readSchedulesByAgentId("busy-agent").size());
        }
    }

    // ─── Claiming + State Machine ───────────────────────────────

    @Nested
    @DisplayName("Claiming and State Transitions")
    class StateMachine {

        @Test
        @DisplayName("tryClaim — claims PENDING schedule")
        void claimPending() throws Exception {
            var config = createCronSchedule("S", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);

            // A fresh PENDING row is claimed via the PENDING clause, never the
            // lease-steal clause.
            boolean claimed = store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent();
            assertTrue(claimed);

            var found = store.readSchedule(id);
            assertEquals(FireStatus.CLAIMED, found.getFireStatus());
            assertEquals("node-1", found.getClaimedBy());
            assertNotNull(found.getClaimedAt());
            assertNotNull(found.getFireId());
        }

        @Test
        @DisplayName("tryClaim — cannot double-claim")
        void cannotDoubleClaim() throws Exception {
            var config = createCronSchedule("S", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);

            // node-1's claim is seconds old against a 5-minute lease, so node-2 cannot
            // steal it.
            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            // Second claim should fail — already CLAIMED with a still-valid lease
            assertFalse(store.tryClaim(id, "node-2", Instant.now(), Duration.ofMinutes(5)).isPresent());
        }

        @Test
        @DisplayName("tryClaim steals a CLAIMED schedule whose lease expired")
        void claimStealsExpiredLease() throws Exception {
            var config = createCronSchedule("Steal", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);

            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            assertEquals("node-1", store.readSchedule(id).getClaimedBy());

            // claimed_at is written by the database's clock, so a lease cannot be
            // backdated from here; a zero lease has expired the moment it was taken.
            assertTrue(store.tryClaim(id, "node-2", Instant.now(), Duration.ZERO).isPresent(),
                    "an expired-lease CLAIMED schedule must be reclaimable");
            var found = store.readSchedule(id);
            assertEquals(FireStatus.CLAIMED, found.getFireStatus());
            assertEquals("node-2", found.getClaimedBy(), "the stolen lease is now owned by node-2");
        }

        @Test
        @DisplayName("recordOccurrenceConversation is fenced to the attempt's claim")
        void recordOccurrenceConversationIsFencedToTheClaim() throws Exception {
            var config = createCronSchedule("Fence", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);

            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            String staleFireId = store.readSchedule(id).getFireId();
            Thread.sleep(5); // the fire id is keyed on the claim time
            assertTrue(store.tryClaim(id, "node-2", Instant.now(), Duration.ZERO).isPresent());
            String currentFireId = store.readSchedule(id).getFireId();
            assertNotEquals(staleFireId, currentFireId);

            assertTrue(store.recordOccurrenceConversation(id, id + "@2000", "conv-later", null, currentFireId));
            assertFalse(store.recordOccurrenceConversation(id, id + "@1000", "conv-stale", null, staleFireId),
                    "an attempt whose claim was taken over must not replace the record");
            var found = store.readSchedule(id);
            assertEquals(id + "@2000", found.getOccurrenceRunId());
            assertEquals("conv-later", found.getOccurrenceConversationId());

            assertTrue(store.recordOccurrenceConversation(id, id + "@3000", "conv-next", null, currentFireId),
                    "the claim holder still records a new run");
            assertEquals("conv-next", store.readSchedule(id).getOccurrenceConversationId());
        }

        @Test
        @DisplayName("recordPersistentConversation is fenced to the attempt's claim and reports a row it did not write")
        void recordPersistentConversationIsFencedToTheClaim() throws Exception {
            var config = createCronSchedule("PersistentFence", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);

            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            String staleFireId = store.readSchedule(id).getFireId();
            Thread.sleep(5); // the fire id is keyed on the claim time
            assertTrue(store.tryClaim(id, "node-2", Instant.now(), Duration.ZERO).isPresent());
            String currentFireId = store.readSchedule(id).getFireId();
            assertNotEquals(staleFireId, currentFireId);

            assertFalse(store.recordPersistentConversation(id, "conv-stale", staleFireId),
                    "an attempt whose claim was taken over must not write the pointer");
            assertTrue(store.recordPersistentConversation(id, "conv-current", currentFireId));
            assertEquals("conv-current", store.readSchedule(id).getPersistentConversationId());

            store.deleteSchedule(id);
            assertFalse(store.recordPersistentConversation(id, "conv-gone", currentFireId), "a deleted schedule records nothing");
        }

        @Test
        @DisplayName("clearPersistentConversation clears only the conversation and status that were read")
        void clearPersistentConversationIsConditional() throws Exception {
            var config = createCronSchedule("ResetCas", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);
            store.setPersistentConversationId(id, "conv-1");
            FireStatus status = store.readSchedule(id).getFireStatus();
            FireStatus other = status == FireStatus.FAILED ? FireStatus.PENDING : FireStatus.FAILED;

            assertFalse(store.clearPersistentConversation(id, "conv-other", status, null), "another conversation is recorded");
            assertFalse(store.clearPersistentConversation(id, "conv-1", other, null), "the status moved on");
            assertFalse(store.clearPersistentConversation(id, "conv-1", status, "s_some-claim"), "a claim came in between");
            assertEquals("conv-1", store.readSchedule(id).getPersistentConversationId());

            assertTrue(store.clearPersistentConversation(id, "conv-1", status, null));
            assertNull(store.readSchedule(id).getPersistentConversationId());
        }

        /**
         * A reset reads a FAILED row, a retry claims it and fails back to FAILED before
         * the clear lands, with its turn still able to commit in the old conversation.
         * The status matches again; the fire_id the retry's claim wrote does not.
         */
        @Test
        @DisplayName("clearPersistentConversation refuses a row a retry claimed since it was read, though its status is FAILED again")
        void clearPersistentConversationIsFencedOnTheClaim() throws Exception {
            var config = createCronSchedule("ResetFence", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);
            store.setPersistentConversationId(id, "conv-1");
            Instant first = Instant.now().minusSeconds(30);
            assertTrue(store.tryClaim(id, "inst", first, Duration.ofMinutes(5)).isPresent());
            store.markFailed(id, IScheduleStore.fireIdOf(id, first), Instant.now().minusSeconds(1));
            ScheduleConfiguration read = store.readSchedule(id);
            assertEquals(FireStatus.FAILED, read.getFireStatus());

            Instant retry = Instant.now();
            assertTrue(store.tryClaim(id, "inst", retry, Duration.ofMinutes(5)).isPresent());
            store.markFailed(id, IScheduleStore.fireIdOf(id, retry), Instant.now().plusSeconds(60));

            assertFalse(store.clearPersistentConversation(id, "conv-1", FireStatus.FAILED, read.getFireId()),
                    "the retry claimed the row after the reset read it");
            assertEquals("conv-1", store.readSchedule(id).getPersistentConversationId());
            assertTrue(store.clearPersistentConversation(id, "conv-1", FireStatus.FAILED, IScheduleStore.fireIdOf(id, retry)));
            assertNull(store.readSchedule(id).getPersistentConversationId());
        }

        @Test
        @DisplayName("releaseClaim frees only the held claim, counts no failure and leaves the run due again")
        void releaseClaim() throws Exception {
            var cfg = createCronSchedule("Release", "a", "t");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            String id = store.createSchedule(cfg);
            Instant claimedAt = Instant.now().minusSeconds(30);
            assertTrue(store.tryClaim(id, "node-1", claimedAt, Duration.ofMinutes(5)).isPresent());
            String fireId = IScheduleStore.fireIdOf(id, claimedAt);

            store.releaseClaim(id, "another-fire", Instant.now().minusSeconds(1));
            assertEquals(FireStatus.CLAIMED, store.readSchedule(id).getFireStatus(), "a stale fire releases nothing");

            Instant retryAt = Instant.now().minusSeconds(1);
            store.releaseClaim(id, fireId, retryAt);

            var read = store.readSchedule(id);
            assertEquals(FireStatus.FAILED, read.getFireStatus());
            assertEquals(0, read.getFailCount());
            assertNull(read.getClaimedBy());
            assertEquals(retryAt.toEpochMilli(), read.getNextRetryAt().toEpochMilli());
            assertTrue(store.tryClaim(id, "node-2", Instant.now(), Duration.ofMinutes(5)).isPresent(), "another node takes the run over");
        }

        /**
         * The poller fires the row the claim matched, not the copy it polled: the claim
         * hands back that row as it stood before the claim.
         */
        @Test
        @DisplayName("tryClaim returns the claimed row as it stood before the claim")
        void tryClaimReturnsThePreClaimRow() throws Exception {
            var config = createCronSchedule("ClaimRow", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);
            store.setPersistentConversationId(id, "conv-primary");
            Instant first = Instant.now().minusSeconds(30);
            assertTrue(store.tryClaim(id, "inst", first, Duration.ofMinutes(5)).isPresent());
            store.markFailed(id, IScheduleStore.fireIdOf(id, first), Instant.now().minusSeconds(1));

            ScheduleConfiguration claimed = store.tryClaim(id, "inst", Instant.now(), Duration.ofMinutes(5)).orElseThrow();

            assertEquals(FireStatus.FAILED, claimed.getFireStatus(), "the status before the claim, which the run id derives from");
            assertEquals(1, claimed.getFailCount());
            assertEquals("conv-primary", claimed.getPersistentConversationId());
            assertEquals(IScheduleStore.fireIdOf(id, first), claimed.getFireId(), "the claim fields as they were before it");
            assertEquals(FireStatus.CLAIMED, store.readSchedule(id).getFireStatus());
        }

        @Test
        @DisplayName("tryClaim with the due time read refuses a row whose nextFire has moved")
        void tryClaimIsConditionalOnTheDueTimeRead() throws Exception {
            var config = createCronSchedule("DueRead", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);
            Instant read = store.readSchedule(id).getNextFire();

            assertFalse(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5), read.minusSeconds(30)).isPresent(),
                    "an edit moved nextFire after the read: the claim must miss");
            assertEquals(FireStatus.PENDING, store.readSchedule(id).getFireStatus());
            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5), read).isPresent());
            assertEquals(FireStatus.CLAIMED, store.readSchedule(id).getFireStatus());
        }

        @Test
        @DisplayName("a completed or skipped occurrence clears its record; a failed one keeps it")
        void endingAnOccurrenceClearsItsRecord() throws Exception {
            var config = createCronSchedule("Clear", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);

            Instant claimTime = Instant.now();
            assertTrue(store.tryClaim(id, "node-1", claimTime, Duration.ofMinutes(5)).isPresent());
            String fireId = IScheduleStore.fireIdOf(id, claimTime);
            assertTrue(store.recordOccurrenceConversation(id, id + "@1000#manual", "conv-m", null, fireId));
            store.markFailed(id, fireId, Instant.now().minusSeconds(1));
            assertEquals(id + "@1000#manual", store.readSchedule(id).getOccurrenceRunId(), "a retry needs it");

            Instant retryTime = Instant.now().plusMillis(5);
            assertTrue(store.tryClaim(id, "node-1", retryTime, Duration.ofMinutes(5)).isPresent());
            store.markSkipped(id, IScheduleStore.fireIdOf(id, retryTime), Instant.now().plusSeconds(3600));
            var skipped = store.readSchedule(id);
            assertNull(skipped.getOccurrenceRunId(), "the next occurrence must not inherit it");
            assertNull(skipped.getOccurrenceConversationId());

            store.markCompleted(id, null, Instant.now().minusSeconds(1));
            Instant thirdTime = Instant.now().plusMillis(10);
            assertTrue(store.tryClaim(id, "node-1", thirdTime, Duration.ofMinutes(5)).isPresent());
            String thirdFireId = IScheduleStore.fireIdOf(id, thirdTime);
            assertTrue(store.recordOccurrenceConversation(id, id + "@2000", "conv-2", null, thirdFireId));
            store.markCompleted(id, thirdFireId, Instant.now().plusSeconds(3600));
            assertNull(store.readSchedule(id).getOccurrenceRunId());

            // a failed run whose schedule is then re-enabled: a fresh start, no inherited
            // record
            store.markCompleted(id, null, Instant.now().minusSeconds(1));
            Instant fourthTime = Instant.now().plusMillis(15);
            assertTrue(store.tryClaim(id, "node-1", fourthTime, Duration.ofMinutes(5)).isPresent());
            String fourthFireId = IScheduleStore.fireIdOf(id, fourthTime);
            assertTrue(store.recordOccurrenceConversation(id, id + "@3000#manual", "conv-3", null, fourthFireId));
            store.markFailed(id, fourthFireId, Instant.now().plusSeconds(60));
            store.setScheduleEnabled(id, true, Instant.now().plusSeconds(3600));
            assertNull(store.readSchedule(id).getOccurrenceRunId(), "enable is a fresh start");
        }

        @Test
        @DisplayName("tryClaim does NOT steal a CLAIMED schedule whose lease is still valid")
        void claimDoesNotStealValidLease() throws Exception {
            var config = createCronSchedule("NoSteal", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);

            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());

            // node-1's claim is seconds old against a 5-minute lease → still valid → no
            // steal.
            assertFalse(store.tryClaim(id, "node-2", Instant.now(), Duration.ofMinutes(5)).isPresent(),
                    "a still-valid lease must not be stolen");
            assertEquals("node-1", store.readSchedule(id).getClaimedBy(), "node-1 keeps its valid lease");
        }

        /**
         * A poll batch is read once and claimed row by row. If another instance
         * claimed, fired and re-armed a row in between, that row is PENDING again with
         * a future nextFire; a claim on state alone took it and fired the same slot a
         * second time, under a new fireId.
         */
        @Test
        @DisplayName("tryClaim does NOT claim a row another instance fired and re-armed since this poll read it")
        void claimRequiresTheRowToStillBeDue() throws Exception {
            var config = createCronSchedule("Rearmed", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);
            Instant pollTime = Instant.now();

            assertTrue(store.tryClaim(id, "node-1", pollTime, Duration.ofMinutes(5)).isPresent());
            store.markCompleted(id, IScheduleStore.fireIdOf(id, pollTime), Instant.now().plus(1, ChronoUnit.HOURS));

            assertFalse(store.tryClaim(id, "node-2", pollTime, Duration.ofMinutes(5)).isPresent(),
                    "a re-armed row is not due any more and must not fire twice");
            assertEquals(FireStatus.PENDING, store.readSchedule(id).getFireStatus());

            // A manual fire may fire before the due time, so its claim has no due check.
            assertTrue(store.tryClaimAnyTime(id, "operator", Instant.now(), Duration.ofMinutes(5)).isPresent(),
                    "Fire now must still be able to fire a schedule that is not due yet");
            assertEquals("operator", store.readSchedule(id).getClaimedBy());
        }

        /**
         * claimedAt is written by one instance and compared by another. Judged on the
         * claimers' own clocks, an instance whose clock runs ahead by more than the
         * lease took a live claim and fired a duplicate.
         */
        @Test
        @DisplayName("tryClaim does NOT steal a live lease from an instance whose clock runs ahead")
        void skewedClockDoesNotStealLiveClaim() throws Exception {
            var config = createCronSchedule("Skew", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);

            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(10)).isPresent());

            Instant fastClock = Instant.now().plus(11, ChronoUnit.MINUTES);
            assertFalse(store.tryClaim(id, "node-2", fastClock, Duration.ofMinutes(10)).isPresent(),
                    "a claim one second old must not be stealable because another node's clock is fast");
            assertEquals("node-1", store.readSchedule(id).getClaimedBy());
        }

        @Test
        @DisplayName("markCompleted with nextFire — resets to PENDING + reschedules")
        void markCompletedWithReschedule() throws Exception {
            var config = createCronSchedule("S", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);
            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());

            Instant nextFire = Instant.now().plus(1, ChronoUnit.DAYS);
            store.markCompleted(id, nextFire);

            var found = store.readSchedule(id);
            assertEquals(FireStatus.PENDING, found.getFireStatus());
            assertTrue(found.isEnabled());
            assertNull(found.getClaimedBy());
            assertNotNull(found.getLastFired());
            assertEquals(0, found.getFailCount());
        }

        @Test
        @DisplayName("markCompleted without nextFire — disables schedule")
        void markCompletedOneShot() throws Exception {
            var config = createCronSchedule("OneShot", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);
            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());

            store.markCompleted(id, null);

            var found = store.readSchedule(id);
            assertFalse(found.isEnabled());
            assertNull(found.getNextFire());
        }

        @Test
        @DisplayName("markFailed — sets FAILED + increments failCount")
        void markFailed() throws Exception {
            var config = createCronSchedule("S", "a", "t");
            config.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            String id = store.createSchedule(config);
            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());

            Instant retry = Instant.now().plus(5, ChronoUnit.MINUTES);
            store.markFailed(id, retry);

            var found = store.readSchedule(id);
            assertEquals(FireStatus.FAILED, found.getFireStatus());
            assertEquals(1, found.getFailCount());
            assertNull(found.getClaimedBy());
        }

        @Test
        @DisplayName("markDeadLettered — transitions to DEAD_LETTERED")
        void markDeadLettered() throws Exception {
            var config = createCronSchedule("S", "a", "t");
            String id = store.createSchedule(config);

            store.markDeadLettered(id);

            assertEquals(FireStatus.DEAD_LETTERED, store.readSchedule(id).getFireStatus());
        }

        @Test
        @DisplayName("requeueDeadLetter — resets DEAD_LETTERED to PENDING")
        void requeueDeadLetter() throws Exception {
            var config = createCronSchedule("S", "a", "t");
            String id = store.createSchedule(config);
            store.markDeadLettered(id);

            store.requeueDeadLetter(id);

            var found = store.readSchedule(id);
            assertEquals(FireStatus.PENDING, found.getFireStatus());
            assertEquals(0, found.getFailCount());
        }

        @Test
        @DisplayName("requeueDeadLetter non-DEAD_LETTERED — throws ResourceNotFoundException")
        void requeueNonDeadLettered() throws Exception {
            String id = store.createSchedule(createCronSchedule("S", "a", "t"));
            // Schedule is PENDING, not DEAD_LETTERED
            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> store.requeueDeadLetter(id));
        }
    }

    // ─── findDueSchedules ───────────────────────────────────────

    @Nested
    @DisplayName("findDueSchedules")
    class FindDue {

        @Test
        @DisplayName("returns only due schedules")
        void returnsOnlyDue() throws Exception {
            var due = createCronSchedule("Due", "a", "t");
            due.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            store.createSchedule(due);

            var notDue = createCronSchedule("NotDue", "a", "t");
            notDue.setNextFire(Instant.now().plus(1, ChronoUnit.HOURS));
            store.createSchedule(notDue);

            var disabled = createCronSchedule("Disabled", "a", "t");
            disabled.setEnabled(false);
            disabled.setNextFire(Instant.now().minus(1, ChronoUnit.MINUTES));
            store.createSchedule(disabled);

            List<ScheduleConfiguration> dueList = store.findDueSchedules(
                    Instant.now(),
                    Duration.ofMinutes(30),
                    3);

            assertEquals(1, dueList.size());
            assertEquals("Due", dueList.getFirst().getName());
        }
    }

    // ─── Fire Logs ──────────────────────────────────────────────

    @Nested
    @DisplayName("Fire Logs")
    class FireLogs {

        @Test
        @DisplayName("logFire + readFireLogs round-trip")
        void logAndRead() throws Exception {
            String scheduleId = store.createSchedule(createCronSchedule("S", "a", "t"));

            var log = new ScheduleFireLog(
                    UUID.randomUUID().toString(), scheduleId, "fire_1",
                    Instant.now(), Instant.now(), Instant.now().plus(5, ChronoUnit.SECONDS),
                    "COMPLETED", "node-1", "conv-123", null, 1, 0.05);
            store.logFire(log);

            List<ScheduleFireLog> logs = store.readFireLogs(scheduleId, 10);
            assertEquals(1, logs.size());
            assertEquals(scheduleId, logs.getFirst().scheduleId());
            assertEquals("COMPLETED", logs.getFirst().status());
            assertEquals("conv-123", logs.getFirst().conversationId());
        }

        /**
         * The write-side half of the erasure guarantee: the insert is conditional on
         * the schedule still existing, so a fire that is in flight when a cascade
         * delete or GDPR erasure runs cannot commit its log afterwards. That log would
         * carry a conversationId findable only by a scheduleId that no longer resolves
         * — personal data no erasure path could reach again. Exercises the real
         * {@code WHERE EXISTS} against PostgreSQL, which the mocked-driver unit test
         * cannot.
         */
        @Test
        @DisplayName("logFire — writes no row once the schedule is gone")
        void logFireAfterScheduleDeleted() throws Exception {
            String scheduleId = store.createSchedule(createCronSchedule("Erased", "a", "t"));
            store.deleteSchedule(scheduleId);

            store.logFire(new ScheduleFireLog(
                    UUID.randomUUID().toString(), scheduleId, "fire_late",
                    Instant.now(), Instant.now(), Instant.now(),
                    "COMPLETED", "node-1", "conv-erased", null, 1, 0.0));

            assertTrue(store.readFireLogs(scheduleId, 10).isEmpty(),
                    "a fire log must not outlive the schedule it belongs to");
        }

        @Test
        @DisplayName("readFailedFireLogs — filters FAILED and DEAD_LETTERED")
        void readFailed() throws Exception {
            String scheduleId = store.createSchedule(createCronSchedule("S", "a", "t"));

            store.logFire(new ScheduleFireLog(
                    UUID.randomUUID().toString(), scheduleId, "fire_ok",
                    Instant.now(), Instant.now(), Instant.now(),
                    "COMPLETED", "n1", "c1", null, 1, 0.0));

            store.logFire(new ScheduleFireLog(
                    UUID.randomUUID().toString(), scheduleId, "fire_err",
                    Instant.now(), Instant.now(), null,
                    "FAILED", "n1", null, "NullPointerException", 1, 0.0));

            store.logFire(new ScheduleFireLog(
                    UUID.randomUUID().toString(), scheduleId, "fire_dead",
                    Instant.now(), Instant.now(), null,
                    "DEAD_LETTERED", "n1", null, "Max retries", 3, 0.0));

            List<ScheduleFireLog> failed = store.readFailedFireLogs(10);
            assertEquals(2, failed.size());
            assertTrue(failed.stream().allMatch(f -> "FAILED".equals(f.status()) || "DEAD_LETTERED".equals(f.status())));
        }

        @Test
        @DisplayName("readFireLogs — respects limit")
        void respectsLimit() throws Exception {
            String scheduleId = store.createSchedule(createCronSchedule("S", "a", "t"));
            for (int i = 0; i < 5; i++) {
                store.logFire(new ScheduleFireLog(
                        UUID.randomUUID().toString(), scheduleId, "fire_" + i,
                        Instant.now(), Instant.now(), Instant.now(),
                        "COMPLETED", "n1", "c" + i, null, 1, 0.01));
            }

            assertEquals(3, store.readFireLogs(scheduleId, 3).size());
        }
    }

    // ─── Heartbeat trigger type ─────────────────────────────────

    @Nested
    @DisplayName("Heartbeat trigger")
    class HeartbeatTrigger {

        @Test
        @DisplayName("heartbeat schedule round-trip preserves interval")
        void heartbeatRoundTrip() throws Exception {
            var config = new ScheduleConfiguration();
            config.setName("Health Check");
            config.setAgentId("health-agent");
            config.setTenantId("ops");
            config.setTriggerType(TriggerType.HEARTBEAT);
            config.setHeartbeatIntervalSeconds(300L);
            config.setConversationStrategy("persistent");
            config.setEnabled(true);
            config.setNextFire(Instant.now().plus(5, ChronoUnit.MINUTES));

            String id = store.createSchedule(config);
            var found = store.readSchedule(id);

            assertEquals(TriggerType.HEARTBEAT, found.getTriggerType());
            assertEquals(300L, found.getHeartbeatIntervalSeconds());
            assertEquals("persistent", found.getConversationStrategy());
        }
    }

    // ─── Helpers ────────────────────────────────────────────────

    // ─── Used-up one-shot pruning ───────────────────────────────

    @Nested
    @DisplayName("deleteUsedUpOneShotsByName")
    class PruneUsedUpOneShots {

        private static final String NAME = "continuation-conv-1";

        /** A one-shot due a minute ago, as the engine arms a continuation. */
        private String oneShot(String name) throws Exception {
            var cfg = new ScheduleConfiguration();
            cfg.setName(name);
            cfg.setAgentId("agent-1");
            cfg.setTriggerType(TriggerType.CRON);
            Instant due = Instant.now().minusSeconds(60);
            cfg.setOneTimeAt(due.toString());
            cfg.setNextFire(due);
            cfg.setEnabled(true);
            cfg.setFireStatus(FireStatus.PENDING);
            return store.createSchedule(cfg);
        }

        /** Claim and complete it as the poller does for a fired one-shot. */
        private String usedUp(String name) throws Exception {
            String id = oneShot(name);
            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            store.markCompleted(id, null);
            return id;
        }

        @Test
        @DisplayName("deletes exactly the used-up one-shots of the name, with their fire logs, and keeps every other row")
        void prunesOnlyUsedUpRows() throws Exception {
            String spent = usedUp(NAME);
            store.logFire(new ScheduleFireLog("fire-spent", spent, "fk-spent", Instant.now(), Instant.now(), Instant.now(),
                    "COMPLETED", "node-1", "conv-1", null, 1, 0.0));

            String pending = oneShot(NAME);

            String claimed = oneShot(NAME);
            assertTrue(store.tryClaim(claimed, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());

            String deadLettered = oneShot(NAME);
            assertTrue(store.tryClaim(deadLettered, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            store.markDeadLettered(deadLettered);

            // Fired and completed, then switched off by an undeploy: only the reason
            // differs.
            String undeployDisabled = usedUp(NAME);
            store.setScheduleEnabled(undeployDisabled, false, null, ScheduleConfiguration.DISABLED_BY_UNDEPLOY);

            // Fired once as a recurring schedule, then disabled by hand: it keeps its next
            // fire.
            String handDisabled = oneShot(NAME);
            assertTrue(store.tryClaim(handDisabled, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            store.markCompleted(handDisabled, Instant.now().plusSeconds(3600));
            store.setScheduleEnabled(handDisabled, false, null);

            String otherName = usedUp("continuation-conv-2");

            assertEquals(1, store.deleteUsedUpOneShotsByName(NAME));

            assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.readSchedule(spent));
            assertTrue(store.readFireLogs(spent, 10).isEmpty(), "the pruned row's fire log goes with it");
            for (String kept : List.of(pending, claimed, deadLettered, undeployDisabled, handDisabled, otherName)) {
                assertEquals(kept, store.readSchedule(kept).getId());
            }
            assertEquals(0, store.deleteUsedUpOneShotsByName(NAME), "nothing used up is left");
        }
    }

    @Test
    @DisplayName("a long, poorly compressible name is stored and found by name, and the name index is a hash index")
    void longIncompressibleNameIsStoredAndFound() throws Exception {
        // repeated characters compress away and would hide a B-tree entry-size failure
        var random = new Random(42);
        var sb = new StringBuilder();
        for (int i = 0; i < 6000; i++) {
            sb.append((char) ('a' + random.nextInt(26))).append((char) ('0' + random.nextInt(10)));
        }
        String name = sb.toString();

        String id = store.createSchedule(createCronSchedule(name, "agent1", "tenant1"));

        assertEquals(id, store.readScheduleByName(name).orElseThrow().getId());
        try (var c = ds.getConnection();
                var s = c.createStatement();
                var rs = s.executeQuery(
                        "SELECT indexname, indexdef FROM pg_indexes WHERE tablename = 'eddi_schedules' AND indexname LIKE 'idx_schedules_name%'")) {
            assertTrue(rs.next(), "the name index exists");
            assertEquals("idx_schedules_name_hash", rs.getString(1));
            assertTrue(rs.getString(2).toLowerCase().contains("using hash"), rs.getString(2));
            assertFalse(rs.next(), "the old B-tree index is gone");
        }
    }

    // ─── An edit during a run, and the run's resolution ──────────

    @Nested
    @DisplayName("Edit during a run")
    class EditDuringARun {

        /** A due row, claimed: the fire is in flight. Returns its fireId. */
        private String claimed(String id, Instant claimAt) throws Exception {
            assertTrue(store.tryClaim(id, "node-1", claimAt, Duration.ofMinutes(5)).isPresent());
            return IScheduleStore.fireIdOf(id, claimAt);
        }

        private String dueSchedule(String name) throws Exception {
            var cfg = createCronSchedule(name, "a", "t");
            cfg.setEnabled(true);
            cfg.setFireStatus(FireStatus.PENDING);
            cfg.setNextFire(Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MILLIS));
            cfg.setMessage("original");
            return store.createSchedule(cfg);
        }

        @Test
        @DisplayName("update of a claimed row — the configuration lands, the run's due time stays, in one write")
        void updateOfAClaimedRowKeepsTheDueTime() throws Exception {
            String id = dueSchedule("claimed-edit");
            Instant due = store.readSchedule(id).getNextFire();
            claimed(id, Instant.now());

            var body = store.readSchedule(id);
            body.setMessage("edited");
            body.setCronExpression("*/5 * * * *");
            body.setNextFire(Instant.now().plusSeconds(300).truncatedTo(ChronoUnit.MILLIS));
            store.updateSchedule(id, body);

            var found = store.readSchedule(id);
            assertEquals("edited", found.getMessage());
            assertEquals("*/5 * * * *", found.getCronExpression());
            assertEquals(due, found.getNextFire(), "the due time names the run in flight");
            assertEquals(FireStatus.CLAIMED, found.getFireStatus());
        }

        /**
         * The interleaving: the editor reads the row CLAIMED, the fire completes and
         * re-arms it, and only then does the edit land. The store judges the status at
         * the write - PENDING by then - and takes the edit's own due time. (The REST
         * layer used to write the due time it had read, which re-armed the completed
         * occurrence.)
         */
        @Test
        @DisplayName("update after the run completed between the editor's read and write — the edit's due time applies")
        void updateAfterACompletionInBetweenTakesTheEditsDueTime() throws Exception {
            String id = dueSchedule("completed-between");
            Instant due = store.readSchedule(id).getNextFire();
            String fireId = claimed(id, Instant.now());
            var snapshot = store.readSchedule(id);
            assertEquals(FireStatus.CLAIMED, snapshot.getFireStatus());

            Instant rearmed = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MILLIS);
            store.markCompleted(id, fireId, rearmed);
            Instant edited = Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.MILLIS);
            snapshot.setNextFire(edited);
            snapshot.setMessage("edited");
            store.updateSchedule(id, snapshot);

            var found = store.readSchedule(id);
            assertEquals(edited, found.getNextFire(), "the edit's time, never the completed occurrence's");
            assertNotEquals(due, found.getNextFire());
            assertEquals("edited", found.getMessage());
        }

        @Test
        @DisplayName("update — metadata is replaced, not merged, and '$' values are stored as they are")
        void updateReplacesMetadataAndKeepsDollarValues() throws Exception {
            var cfg = createCronSchedule("literal", "a", "t");
            cfg.setMetadata(Map.of("a", "1", "b", "2"));
            String id = store.createSchedule(cfg);

            var body = store.readSchedule(id);
            body.setMetadata(Map.of("a", "9"));
            body.setMessage("$name");
            body.setName("$message");
            store.updateSchedule(id, body);

            var found = store.readSchedule(id);
            assertEquals(Map.of("a", "9"), found.getMetadata());
            assertEquals("$name", found.getMessage());
            assertEquals("$message", found.getName());
        }

        /**
         * The completion re-arms from the stored timing, conditionally: a timing edited
         * since the completion read it makes the write match nothing, and the row stays
         * claimed for the completion to read again.
         */
        @Test
        @DisplayName("completeIfTimingUnchanged — misses on an edited timing, writes on the current one")
        void completeIfTimingUnchanged() throws Exception {
            String id = dueSchedule("complete-timing");
            String fireId = claimed(id, Instant.now());
            var read = store.readSchedule(id);
            ScheduleTiming before = ScheduleTiming.of(read);

            read.setCronExpression("*/5 * * * *");
            store.updateSchedule(id, read);
            Instant next = Instant.now().plusSeconds(300).truncatedTo(ChronoUnit.MILLIS);

            assertFalse(store.completeIfTimingUnchanged(id, fireId, next, null, before));
            assertEquals(FireStatus.CLAIMED, store.readSchedule(id).getFireStatus(), "a miss writes nothing");

            ScheduleTiming current = ScheduleTiming.of(store.readSchedule(id));
            assertTrue(store.completeIfTimingUnchanged(id, fireId, next, null, current));
            var found = store.readSchedule(id);
            assertEquals(FireStatus.PENDING, found.getFireStatus());
            assertEquals(next, found.getNextFire());
            assertFalse(store.completeIfTimingUnchanged(id, fireId, next, null, current), "the claim is gone: fenced");
        }

        /**
         * {@code /enable} ({@code enableIfTimingUnchanged}) releases a claim without
         * clearing its fireId: a fire still running then (a manual "fire now" of a
         * one-shot) must not undo the release with its late outcome, or a finished
         * one-shot disables the schedule /enable just re-armed. A held claim's
         * completion still lands. (The deploy hook's {@code setScheduleEnabled} keeps a
         * running fire's claim instead: {@code enableKeepsRunningFiresClaim}.)
         */
        @Test
        @DisplayName("outcome writes — only while the claim is still held, not after /enable released it")
        void outcomeAfterEnableReleasedTheClaimWritesNothing() throws Exception {
            String id = dueSchedule("released-by-enable");
            String fireId = claimed(id, Instant.now());
            ScheduleTiming timing = ScheduleTiming.of(store.readSchedule(id));
            Instant rearmed = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MILLIS);

            assertTrue(store.enableIfTimingUnchanged(id, rearmed, timing));
            assertEquals(FireStatus.PENDING, store.readSchedule(id).getFireStatus(), "/enable releases the claim");
            assertEquals(fireId, store.readSchedule(id).getFireId(), "the release leaves the fireId behind");

            assertFalse(store.completeIfTimingUnchanged(id, fireId, null, null, timing));
            store.markCompleted(id, fireId, null);
            store.markFailed(id, fireId, Instant.now().plusSeconds(60));
            store.markSkipped(id, fireId, Instant.now().plusSeconds(60));
            store.markDeadLettered(id, fireId);
            var found = store.readSchedule(id);
            assertTrue(found.isEnabled(), "the late outcome must not disable the re-armed schedule");
            assertEquals(FireStatus.PENDING, found.getFireStatus());
            assertEquals(rearmed, found.getNextFire());
            assertEquals(0, found.getFailCount());

            // A held claim (here a manual fire's, the row not being due) is still resolved.
            Instant at = Instant.now();
            assertTrue(store.tryClaimAnyTime(id, "node-1", at, Duration.ofMinutes(5)).isPresent());
            String next = IScheduleStore.fireIdOf(id, at);
            store.markFailed(id, next, Instant.now().minusSeconds(1));
            assertEquals(FireStatus.FAILED, store.readSchedule(id).getFireStatus());
        }

        @Test
        @DisplayName("skip, dismiss and enable — conditional on the timing too")
        void otherResolutionsAreConditionalOnTheTiming() throws Exception {
            String id = dueSchedule("others");
            String fireId = claimed(id, Instant.now());
            ScheduleTiming current = ScheduleTiming.of(store.readSchedule(id));
            ScheduleTiming stale = new ScheduleTiming(current.triggerType(), "1 1 1 1 *", current.heartbeatIntervalSeconds(),
                    current.timeZone(), current.oneTimeAt());
            Instant next = Instant.now().plusSeconds(300).truncatedTo(ChronoUnit.MILLIS);

            assertFalse(store.skipIfTimingUnchanged(id, fireId, next, stale));
            assertTrue(store.skipIfTimingUnchanged(id, fireId, next, current));
            assertEquals(next, store.readSchedule(id).getNextFire());

            store.markDeadLettered(id, IScheduleStore.UNFENCED);
            assertFalse(store.dismissDeadLetterIfTimingUnchanged(id, next, stale));
            assertEquals(FireStatus.DEAD_LETTERED, store.readSchedule(id).getFireStatus());
            assertTrue(store.dismissDeadLetterIfTimingUnchanged(id, next, current));
            assertEquals(FireStatus.PENDING, store.readSchedule(id).getFireStatus());

            store.setScheduleEnabled(id, false, null);
            assertFalse(store.enableIfTimingUnchanged(id, next, stale));
            assertFalse(store.readSchedule(id).isEnabled());
            assertTrue(store.enableIfTimingUnchanged(id, next, current));
            assertTrue(store.readSchedule(id).isEnabled());
        }
    }

    private static ScheduleConfiguration createCronSchedule(String name, String agentId, String tenantId) {
        var config = new ScheduleConfiguration();
        config.setName(name);
        config.setAgentId(agentId);
        config.setTenantId(tenantId);
        config.setTriggerType(TriggerType.CRON);
        config.setCronExpression("0 9 * * MON-FRI");
        config.setConversationStrategy("new");
        config.setEnabled(true);
        config.setNextFire(Instant.now().plus(1, ChronoUnit.DAYS));
        return config;
    }
}
