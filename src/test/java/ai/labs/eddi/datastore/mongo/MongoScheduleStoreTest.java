/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.ScheduleOwnerScope;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.schedule.model.ScheduleTiming;
import ai.labs.eddi.engine.schedule.mongo.MongoScheduleStore;
import ai.labs.eddi.engine.security.TurnOrigin;
import org.junit.jupiter.api.*;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link MongoScheduleStore} using Testcontainers.
 *
 * @since 6.0.0
 */
@DisplayName("MongoScheduleStore IT")
class MongoScheduleStoreTest extends MongoTestBase {

    private static MongoScheduleStore store;

    @BeforeAll
    static void init() {
        store = new MongoScheduleStore(getDatabase(), jsonSerialization, documentBuilder, 100);
    }

    @BeforeEach
    void clean() {
        dropCollections("eddi_schedules", "eddi_schedule_fire_logs");
    }

    // ─── CRUD ───────────────────────────────────────────────────

    @Nested
    @DisplayName("CRUD")
    class Crud {

        @Test
        @DisplayName("create + read round-trip")
        void createAndRead() throws Exception {
            var cfg = newSchedule("Test Schedule", "agent-1");
            String id = store.createSchedule(cfg);
            assertNotNull(id);

            var read = store.readSchedule(id);
            assertEquals("Test Schedule", read.getName());
            assertEquals("agent-1", read.getAgentId());
        }

        @Test
        @DisplayName("readScheduleByName — finds the schedule a system writer named, and nothing for an unknown name")
        void readByName() throws Exception {
            String id = store.createSchedule(newSchedule("rag-ingestion:kb-1:src-1", "agent-1"));

            assertEquals(id, store.readScheduleByName("rag-ingestion:kb-1:src-1").orElseThrow().getId());
            assertTrue(store.readScheduleByName("rag-ingestion:kb-1:src-2").isEmpty());
        }

        @Test
        @DisplayName("read non-existent — throws ResourceNotFoundException")
        void readNotFound() {
            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> store.readSchedule("no-such-id"));
        }

        @Test
        @DisplayName("update schedule")
        void update() throws Exception {
            var cfg = newSchedule("Original", "agent-1");
            String id = store.createSchedule(cfg);

            cfg.setName("Updated");
            store.updateSchedule(id, cfg);

            assertEquals("Updated", store.readSchedule(id).getName());
        }

        @Test
        @DisplayName("update — a disable between snapshot and save is not overwritten")
        void updateKeepsAConcurrentDisable() throws Exception {
            var created = newSchedule("Race", "agent-1");
            created.setEnabled(true);
            String id = store.createSchedule(created);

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
        @DisplayName("update — never disables either; enabled changes only via setScheduleEnabled")
        void updateDoesNotDisable() throws Exception {
            var created = newSchedule("Stay on", "agent-1");
            created.setEnabled(true);
            String id = store.createSchedule(created);
            var body = store.readSchedule(id);
            body.setEnabled(false);
            store.updateSchedule(id, body);

            assertTrue(store.readSchedule(id).isEnabled());
        }

        @Test
        @DisplayName("update — a stored origin taint survives a clean write from a copy read before it was set")
        void updateKeepsStoredTurnOrigin() throws Exception {
            String id = store.createSchedule(newSchedule("Taint", "agent-1"));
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
            String id = store.createSchedule(newSchedule("Feed", "agent-1"));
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

            String fresh = store.createSchedule(newSchedule("Fresh", "agent-1"));
            store.setTurnOrigin(fresh, TurnOrigin.FEED);
            assertEquals(TurnOrigin.FEED, TurnOrigin.fromMetadata(store.readSchedule(fresh).getMetadata()));
        }

        @Test
        @DisplayName("update — a clean schedule's clean write stays clean")
        void updateOfCleanScheduleStaysClean() throws Exception {
            String id = store.createSchedule(newSchedule("Taint", "agent-1"));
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
            var created = newSchedule("Taint", "agent-1");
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
            var created = newSchedule("Taint", "agent-1");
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
        @DisplayName("update non-existent — throws ResourceNotFoundException")
        void updateNotFound() {
            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> store.updateSchedule("ghost", newSchedule("x", "a")));
        }

        @Test
        @DisplayName("delete schedule")
        void delete() throws Exception {
            String id = store.createSchedule(newSchedule("Del", "a"));
            store.deleteSchedule(id);
            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> store.readSchedule(id));
        }

        @Test
        @DisplayName("deleteByAgentId — cascade")
        void deleteByAgent() throws Exception {
            store.createSchedule(newSchedule("S1", "agent-x"));
            store.createSchedule(newSchedule("S2", "agent-x"));
            store.createSchedule(newSchedule("S3", "agent-y"));

            int deleted = store.deleteSchedulesByAgentId("agent-x");
            assertEquals(2, deleted);
            assertEquals(1, store.readAllSchedules(100).size());
        }
    }

    // ─── List Queries ───────────────────────────────────────────

    @Nested
    @DisplayName("List Queries")
    class ListQueries {

        @Test
        @DisplayName("readAllSchedules with limit")
        void readAll() throws Exception {
            for (int i = 0; i < 5; i++) {
                store.createSchedule(newSchedule("S" + i, "a"));
            }
            assertEquals(3, store.readAllSchedules(3).size());
            assertEquals(5, store.readAllSchedules(100).size());
        }

        @Test
        @DisplayName("readSchedulesByAgentId")
        void readByAgent() throws Exception {
            store.createSchedule(newSchedule("S1", "a1"));
            store.createSchedule(newSchedule("S2", "a1"));
            store.createSchedule(newSchedule("S3", "a2"));

            assertEquals(2, store.readSchedulesByAgentId("a1").size());
        }

        @Test
        @DisplayName("owner scope is part of the query: limit/offset count only the caller's own and shared schedules")
        void ownerScopedPaging() throws Exception {
            for (int i = 0; i < 5; i++) {
                store.createSchedule(owned(newSchedule("other" + i, "a"), "victim-42"));
            }
            for (int i = 0; i < 3; i++) {
                store.createSchedule(owned(newSchedule("own" + i, "a"), "editor-1"));
            }
            store.createSchedule(newSchedule("unowned", "a"));
            store.createSchedule(owned(newSchedule("blank", "a"), "  "));
            store.createSchedule(owned(newSchedule("system", "a"), ScheduleOwnerScope.SHARED_OWNER));
            store.createSchedule(owned(newSchedule("own-other-agent", "b"), "editor-1"));

            var editor = ScheduleOwnerScope.visibleTo("editor-1");
            var firstPage = store.readAllSchedules(4, 0, true, editor);
            var secondPage = store.readAllSchedules(4, 4, true, editor);
            assertEquals(4, firstPage.size(), "a full first page of the caller's visible rows");
            assertEquals(3, secondPage.size());
            var seen = new HashSet<String>();
            firstPage.forEach(s -> seen.add(s.getName()));
            secondPage.forEach(s -> seen.add(s.getName()));
            assertEquals(Set.of("own0", "own1", "own2", "unowned", "blank", "system", "own-other-agent"), seen);

            var byAgent = store.readSchedulesByAgentId("a", 100, 0, true, editor);
            assertEquals(6, byAgent.size());
            assertTrue(byAgent.stream().noneMatch(s -> "victim-42".equals(s.getUserId())));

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
            var mine = owned(newSchedule("mine", "a"), "alice");
            var theirs = owned(newSchedule("theirs", "a"), "bob");
            var systemByAlice = owned(newSchedule("system-by-alice", "a"), ScheduleOwnerScope.SHARED_OWNER);
            systemByAlice.setCreatedBy("alice");
            var systemByBob = owned(newSchedule("system-by-bob", "a"), ScheduleOwnerScope.SHARED_OWNER);
            systemByBob.setCreatedBy("bob");
            var legacy = newSchedule("legacy-no-user", "a");
            var bobsCadence = owned(newSchedule("bobs-cadence", "a"), "bob");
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

    private static ScheduleConfiguration owned(ScheduleConfiguration cfg, String userId) {
        cfg.setUserId(userId);
        return cfg;
    }

    // ─── Claiming & State ───────────────────────────────────────

    @Nested
    @DisplayName("Claiming and State")
    class ClaimingAndState {

        @Test
        @DisplayName("tryClaim PENDING schedule — succeeds")
        void claimPending() throws Exception {
            var cfg = newSchedule("Claimable", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);

            // A fresh PENDING row is claimed via the PENDING clause, never the
            // lease-steal clause.
            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            assertEquals(FireStatus.CLAIMED, store.readSchedule(id).getFireStatus());
        }

        @Test
        @DisplayName("recordOccurrenceConversation is fenced to the attempt's claim")
        void recordOccurrenceConversationIsFencedToTheClaim() throws Exception {
            var cfg = newSchedule("Fence", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);

            Instant first = Instant.now();
            assertTrue(store.tryClaim(id, "node-1", first, Duration.ofMinutes(5)).isPresent());
            Instant second = first.plusMillis(5);
            assertTrue(store.tryClaim(id, "node-2", second, Duration.ZERO).isPresent());
            String staleFireId = IScheduleStore.fireIdOf(id, first);
            String currentFireId = IScheduleStore.fireIdOf(id, second);

            assertTrue(store.recordOccurrenceConversation(id, id + "@2000", "conv-later", null, currentFireId));
            assertFalse(store.recordOccurrenceConversation(id, id + "@1000", "conv-stale", null, staleFireId),
                    "an attempt whose claim was taken over must not replace the record");
            var read = store.readSchedule(id);
            assertEquals(id + "@2000", read.getOccurrenceRunId());
            assertEquals("conv-later", read.getOccurrenceConversationId());
        }

        @Test
        @DisplayName("recordPersistentConversation is fenced to the attempt's claim and reports a row it did not write")
        void recordPersistentConversationIsFencedToTheClaim() throws Exception {
            var cfg = newSchedule("PersistentFence", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);

            Instant first = Instant.now();
            assertTrue(store.tryClaim(id, "node-1", first, Duration.ofMinutes(5)).isPresent());
            Instant second = first.plusMillis(5);
            assertTrue(store.tryClaim(id, "node-2", second, Duration.ZERO).isPresent());
            String staleFireId = IScheduleStore.fireIdOf(id, first);
            String currentFireId = IScheduleStore.fireIdOf(id, second);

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
            var cfg = newSchedule("ResetCas", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);
            store.setPersistentConversationId(id, "conv-1");

            assertFalse(store.clearPersistentConversation(id, "conv-other", FireStatus.PENDING, null), "another conversation is recorded");
            assertFalse(store.clearPersistentConversation(id, "conv-1", FireStatus.FAILED, null), "the status moved on");
            assertFalse(store.clearPersistentConversation(id, "conv-1", FireStatus.PENDING, "s_some-claim"), "a claim came in between");
            assertEquals("conv-1", store.readSchedule(id).getPersistentConversationId());

            assertTrue(store.clearPersistentConversation(id, "conv-1", FireStatus.PENDING, null));
            assertNull(store.readSchedule(id).getPersistentConversationId());
        }

        /**
         * A reset reads a FAILED row, a retry claims it and fails back to FAILED before
         * the clear lands, with its turn still able to commit in the old conversation.
         * The status matches again; the fireId the retry's claim wrote does not.
         */
        @Test
        @DisplayName("clearPersistentConversation refuses a row a retry claimed since it was read, though its status is FAILED again")
        void clearPersistentConversationIsFencedOnTheClaim() throws Exception {
            var cfg = newSchedule("ResetFence", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);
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

        /**
         * The poller fires the row the claim matched, not the copy it polled: the claim
         * hands back that row as it stood before the claim.
         */
        @Test
        @DisplayName("tryClaim returns the claimed row as it stood before the claim")
        void tryClaimReturnsThePreClaimRow() throws Exception {
            var cfg = newSchedule("ClaimRow", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);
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
            var cfg = newSchedule("DueRead", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);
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
            var cfg = newSchedule("Clear", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);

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
        @DisplayName("double-claim — second claim fails")
        void doubleClaim() throws Exception {
            var cfg = newSchedule("Claimable", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);

            // node-1's claim is seconds old against a 5-minute lease, so node-2 cannot
            // steal it and its claim correctly fails.
            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            assertFalse(store.tryClaim(id, "node-2", Instant.now(), Duration.ofMinutes(5)).isPresent());
        }

        @Test
        @DisplayName("tryClaim steals a CLAIMED schedule whose lease expired")
        void claimStealsExpiredLease() throws Exception {
            var cfg = newSchedule("Steal", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);

            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            assertEquals("node-1", store.readSchedule(id).getClaimedBy());

            // claimedAt is written by the database's clock, so a lease cannot be
            // backdated from here; a zero lease has expired the moment it was taken.
            assertTrue(store.tryClaim(id, "node-2", Instant.now(), Duration.ZERO).isPresent(),
                    "an expired-lease CLAIMED schedule must be reclaimable");
            var read = store.readSchedule(id);
            assertEquals(FireStatus.CLAIMED, read.getFireStatus());
            assertEquals("node-2", read.getClaimedBy(), "the stolen lease is now owned by node-2");
        }

        @Test
        @DisplayName("tryClaim does NOT steal a CLAIMED schedule whose lease is still valid")
        void claimDoesNotStealValidLease() throws Exception {
            var cfg = newSchedule("NoSteal", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);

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
            var cfg = newSchedule("Rearmed", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            String id = store.createSchedule(cfg);
            Instant pollTime = Instant.now();

            assertTrue(store.tryClaim(id, "node-1", pollTime, Duration.ofMinutes(5)).isPresent());
            store.markCompleted(id, IScheduleStore.fireIdOf(id, pollTime), Instant.now().plusSeconds(3600));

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
            var cfg = newSchedule("Skew", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            String id = store.createSchedule(cfg);

            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(10)).isPresent());

            Instant fastClock = Instant.now().plusSeconds(660);
            assertFalse(store.tryClaim(id, "node-2", fastClock, Duration.ofMinutes(10)).isPresent(),
                    "a claim one second old must not be stealable because another node's clock is fast");
            assertEquals("node-1", store.readSchedule(id).getClaimedBy());
        }

        @Test
        @DisplayName("markCompleted — resets to PENDING with nextFire")
        void markCompleted() throws Exception {
            var cfg = newSchedule("Complete", "a");
            cfg.setEnabled(true);
            cfg.setFireStatus(FireStatus.CLAIMED);
            String id = store.createSchedule(cfg);

            Instant next = Instant.now().plusSeconds(3600);
            store.markCompleted(id, next);

            var read = store.readSchedule(id);
            assertEquals(FireStatus.PENDING, read.getFireStatus());
        }

        @Test
        @DisplayName("markCompleted null nextFire — disables schedule")
        void markCompletedOneShot() throws Exception {
            var cfg = newSchedule("OneShot", "a");
            cfg.setEnabled(true);
            cfg.setFireStatus(FireStatus.CLAIMED);
            String id = store.createSchedule(cfg);

            store.markCompleted(id, null);
            assertFalse(store.readSchedule(id).isEnabled());
        }

        @Test
        @DisplayName("releaseClaim frees only the held claim, counts no failure and leaves the run due again")
        void releaseClaim() throws Exception {
            var cfg = newSchedule("Release", "agent-1");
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

        @Test
        @DisplayName("markFailed — increments failCount")
        void markFailed() throws Exception {
            var cfg = newSchedule("Fail", "a");
            cfg.setFireStatus(FireStatus.CLAIMED);
            String id = store.createSchedule(cfg);

            store.markFailed(id, Instant.now().plusSeconds(300));
            var read = store.readSchedule(id);
            assertEquals(FireStatus.FAILED, read.getFireStatus());
            assertEquals(1, read.getFailCount());
        }

        @Test
        @DisplayName("markDeadLettered — sets DEAD_LETTERED")
        void markDeadLettered() throws Exception {
            var cfg = newSchedule("DL", "a");
            cfg.setFireStatus(FireStatus.FAILED);
            String id = store.createSchedule(cfg);

            store.markDeadLettered(id);
            assertEquals(FireStatus.DEAD_LETTERED, store.readSchedule(id).getFireStatus());
        }

        @Test
        @DisplayName("requeueDeadLetter — resets to PENDING")
        void requeueDeadLetter() throws Exception {
            var cfg = newSchedule("Requeue", "a");
            cfg.setFireStatus(FireStatus.DEAD_LETTERED);
            String id = store.createSchedule(cfg);
            // Need to set status via markDeadLettered since createSchedule may not persist
            // fireStatus directly
            store.markDeadLettered(id);

            store.requeueDeadLetter(id);
            var read = store.readSchedule(id);
            assertEquals(FireStatus.PENDING, read.getFireStatus());
            assertEquals(0, read.getFailCount());
        }

        @Test
        @DisplayName("requeueDeadLetter non-DL — throws ResourceNotFoundException")
        void requeueNonDl() throws Exception {
            var cfg = newSchedule("NotDL", "a");
            cfg.setFireStatus(FireStatus.PENDING);
            String id = store.createSchedule(cfg);

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> store.requeueDeadLetter(id));
        }
    }

    // ─── Enable/Disable ─────────────────────────────────────────

    @Nested
    @DisplayName("Enable/Disable")
    class EnableDisable {

        @Test
        @DisplayName("setScheduleEnabled true — sets nextFire and resets to PENDING")
        void enable() throws Exception {
            var cfg = newSchedule("Disabled", "a");
            cfg.setEnabled(false);
            String id = store.createSchedule(cfg);

            Instant nextFire = Instant.now().plusSeconds(3600);
            store.setScheduleEnabled(id, true, nextFire);

            var read = store.readSchedule(id);
            assertTrue(read.isEnabled());
            assertEquals(FireStatus.PENDING, read.getFireStatus());
        }

        @Test
        @DisplayName("setScheduleEnabled non-existent — throws ResourceNotFoundException")
        void enableNotFound() {
            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> store.setScheduleEnabled("ghost", true, Instant.now()));
        }

        @Test
        @DisplayName("setScheduleEnabled true (the deploy hook) — a row a fire holds keeps its claim, so that fire can still complete it")
        void enableKeepsRunningFiresClaim() throws Exception {
            var cfg = newSchedule("Running", "a");
            cfg.setEnabled(true);
            Instant due = Instant.now().minusSeconds(60);
            cfg.setNextFire(due);
            String id = store.createSchedule(cfg);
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
        @DisplayName("setScheduleEnabled true — a failed row is still reset to PENDING")
        void enableResetsFailedRow() throws Exception {
            var cfg = newSchedule("Failed", "a");
            cfg.setEnabled(true);
            cfg.setNextFire(Instant.now().minusSeconds(60));
            String id = store.createSchedule(cfg);
            assertTrue(store.tryClaim(id, "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
            store.markFailed(id, Instant.now().plusSeconds(600));
            store.setScheduleEnabled(id, false, null);

            store.setScheduleEnabled(id, true, null);

            var read = store.readSchedule(id);
            assertEquals(FireStatus.PENDING, read.getFireStatus());
            assertEquals(0, read.getFailCount());
            assertNull(read.getNextRetryAt());
        }

        @Test
        @DisplayName("readSchedulesByAgentId(agentId) — returns every row of the agent, also beyond 500")
        void readsEveryScheduleOfAnAgent() throws Exception {
            for (int i = 0; i < 510; i++) {
                store.createSchedule(newSchedule("bulk-" + i, "busy-agent"));
            }
            store.createSchedule(newSchedule("other", "other-agent"));

            assertEquals(510, store.readSchedulesByAgentId("busy-agent").size());
        }
    }

    // ─── Fire Logs ──────────────────────────────────────────────

    @Nested
    @DisplayName("Fire Logs")
    class FireLogs {

        @Test
        @DisplayName("logFire + readFireLogs")
        void logAndRead() throws Exception {
            // The log is written only while its schedule exists — see
            // IScheduleStore#logFire — so the schedule has to be created first.
            String scheduleId = store.createSchedule(newSchedule("Logged", "agent-1"));
            var log = new ScheduleFireLog("fire-1", scheduleId, "fire-key-1",
                    Instant.now(), Instant.now(), Instant.now(),
                    "COMPLETED", "node-1", "conv-1", null, 1, 0.0);
            store.logFire(log);

            List<ScheduleFireLog> logs = store.readFireLogs(scheduleId, 10);
            assertEquals(1, logs.size());
            assertEquals("fire-1", logs.getFirst().id());
        }

        /**
         * The other half of the same guard: a fire that commits its log after its
         * schedule has been erased must leave nothing behind — the log carries a
         * conversationId and is findable only by its scheduleId, so an orphan is
         * personal data no erasure path can reach again.
         */
        @Test
        @DisplayName("logFire — writes nothing once the schedule is gone")
        void logFireAfterScheduleDeleted() throws Exception {
            String scheduleId = store.createSchedule(newSchedule("Erased", "agent-1"));
            store.deleteSchedule(scheduleId);

            store.logFire(new ScheduleFireLog("fire-late", scheduleId, "fire-key-late",
                    Instant.now(), Instant.now(), Instant.now(),
                    "COMPLETED", "node-1", "conv-erased", null, 1, 0.0));

            assertTrue(store.readFireLogs(scheduleId, 10).isEmpty(),
                    "a fire log must not outlive the schedule it belongs to");
        }

        @Test
        @DisplayName("readFailedFireLogs — filters FAILED + DEAD_LETTERED")
        void readFailed() throws Exception {
            String scheduleId = store.createSchedule(newSchedule("Failing", "agent-1"));
            store.logFire(new ScheduleFireLog("f1", scheduleId, "fk1",
                    Instant.now(), Instant.now(), Instant.now(),
                    "COMPLETED", "n1", "c1", null, 1, 0.0));
            store.logFire(new ScheduleFireLog("f2", scheduleId, "fk2",
                    Instant.now(), Instant.now(), Instant.now(),
                    "FAILED", "n1", "c2", "error msg", 1, 0.0));
            store.logFire(new ScheduleFireLog("f3", scheduleId, "fk3",
                    Instant.now(), Instant.now(), Instant.now(),
                    "DEAD_LETTERED", "n1", "c3", "max retries", 3, 0.0));

            List<ScheduleFireLog> failed = store.readFailedFireLogs(10);
            assertEquals(2, failed.size());
        }
    }

    // ─── findDueSchedules ───────────────────────────────────────

    @Nested
    @DisplayName("Due Schedules")
    class DueSchedules {

        @Test
        @DisplayName("findDueSchedules — returns enabled PENDING past nextFire")
        void findDue() throws Exception {
            // This schedule IS due: enabled, PENDING, nextFire in the past
            var due = newSchedule("Due", "a");
            due.setEnabled(true);
            due.setNextFire(Instant.now().minusSeconds(60));
            due.setFireStatus(FireStatus.PENDING);
            store.createSchedule(due);

            // Re-query with a short bounded poll: the query is deterministic (the
            // schedule is enabled, PENDING, nextFire 60s in the past), but under the
            // full suite this container-backed read has intermittently observed an
            // empty result before the just-inserted document is visible. A genuine
            // failure stays empty for the whole window and still fails the assert.
            List<ScheduleConfiguration> dueList = List.of();
            for (int attempt = 0; attempt < 25 && dueList.isEmpty(); attempt++) {
                if (attempt > 0) {
                    Thread.sleep(100);
                }
                dueList = store.findDueSchedules(Instant.now(), Duration.ofMinutes(5), 3);
            }

            assertFalse(dueList.isEmpty(), "Expected at least one due schedule");
            assertTrue(dueList.stream().anyMatch(s -> "Due".equals(s.getName())),
                    "Expected 'Due' schedule in results");
        }
    }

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
            cfg.setTriggerType(ScheduleConfiguration.TriggerType.CRON);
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

    // ─── Helpers ────────────────────────────────────────────────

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
            var cfg = newSchedule(name, "a");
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
            var cfg = newSchedule("literal", "a");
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

    private static ScheduleConfiguration newSchedule(String name, String agentId) {
        var cfg = new ScheduleConfiguration();
        cfg.setName(name);
        cfg.setAgentId(agentId);
        cfg.setEnabled(false);
        cfg.setFireStatus(FireStatus.PENDING);
        cfg.setTriggerType(ScheduleConfiguration.TriggerType.CRON);
        cfg.setCronExpression("0 0 * * * ?");
        return cfg;
    }
}
