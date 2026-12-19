/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.rest.RestScheduleStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuditCheckpointScheduleTest {

    private static ScheduleConfiguration schedule(String name, String agentId, Map<String, Object> metadata) {
        ScheduleConfiguration s = new ScheduleConfiguration();
        s.setId("id-" + name);
        s.setName(name);
        s.setAgentId(agentId);
        s.setTriggerType(ScheduleConfiguration.TriggerType.HEARTBEAT);
        s.setMetadata(metadata);
        return s;
    }

    private static AuditCheckpointSettings settings(boolean enabled, Duration interval) {
        return new AuditCheckpointSettings(enabled, interval, Duration.ofMinutes(5), Duration.ofHours(6), 10_000, 1);
    }

    @Nested
    class Markers {

        @Test
        void theCheckpointMetadataIsRecognised_andNothingElseIs() {
            assertTrue(AuditCheckpointSchedules.isCheckpoint(AuditCheckpointSchedules.checkpointMetadata()));
            assertFalse(AuditCheckpointSchedules.isCheckpoint(null));
            assertFalse(AuditCheckpointSchedules.isCheckpoint(Map.of()));
            assertFalse(AuditCheckpointSchedules.isCheckpoint(Map.of(AuditCheckpointSchedules.METADATA_TYPE_KEY, "other")));
        }

        @Test
        void aClientBodyClaimingTheNameOrTheMarker_isAClaim() {
            assertTrue(AuditCheckpointSchedules.claims(schedule(" Audit-Checkpoints ", "agent-1", null)));
            assertTrue(AuditCheckpointSchedules.claims(schedule("mine", "agent-1", Map.of(AuditCheckpointSchedules.METADATA_TYPE_KEY, "anything"))));
            assertFalse(AuditCheckpointSchedules.claims(schedule("mine", "agent-1", Map.of("other", "x"))));
            assertFalse(AuditCheckpointSchedules.claims(schedule(null, null, null)));
            assertFalse(AuditCheckpointSchedules.claims(null));
        }

        @Test
        void theStoredSystemScheduleIsTheServers_aUsersSameNamedOneIsNot() {
            assertTrue(AuditCheckpointSchedules.isSystem(schedule("audit-checkpoints", null, null)));
            assertTrue(AuditCheckpointSchedules.isSystem(schedule("renamed", "agent-1", AuditCheckpointSchedules.checkpointMetadata())));
            assertFalse(AuditCheckpointSchedules.isSystem(schedule("audit-checkpoints", "agent-1", null)));
            assertFalse(AuditCheckpointSchedules.isSystem(null));
        }

        @Test
        void theRefusalToChangeItSaysWhatItIsFor_notWhatTheAlertScheduleIsFor() throws Exception {
            Method purpose = RestScheduleStore.class.getDeclaredMethod("systemSchedulePurpose", ScheduleConfiguration.class);
            purpose.setAccessible(true);

            String ours = (String) purpose.invoke(null, schedule("audit-checkpoints", null, AuditCheckpointSchedules.checkpointMetadata()));
            String alerts = (String) purpose.invoke(null, schedule("alerts-maintenance", null, Map.of("alertType", "alert_maintenance")));

            assertEquals("it writes the audit ledger's checkpoints; to stop them, set eddi.audit.checkpoints.enabled=false", ours);
            assertEquals("it runs alert retries, digests and retention", alerts);
        }

        @Test
        void theRestApiTreatsItAsASystemSchedule() {
            assertTrue(RestScheduleStore.isSystemSchedule(schedule("audit-checkpoints", null, AuditCheckpointSchedules.checkpointMetadata())));
            assertFalse(RestScheduleStore.isSystemSchedule(schedule("some-user-schedule", "agent-1", null)));
        }
    }

    @Nested
    class Ensuring {

        private IScheduleStore store;

        @BeforeEach
        void setUp() {
            store = mock(IScheduleStore.class);
        }

        @Test
        void switchedOff_nothingIsReadOrCreated() {
            new AuditCheckpointSchedule(store, settings(false, Duration.ofHours(1))).ensure();

            verifyNoInteractions(store);
        }

        @Test
        void switchedOn_theScheduleIsCreatedAsAHeartbeatWithTheMarker() throws Exception {
            when(store.readScheduleByName("audit-checkpoints")).thenReturn(Optional.empty());
            when(store.readAllSchedules(anyInt(), anyInt(), anyBoolean())).thenReturn(List.of());
            Instant before = Instant.now();

            new AuditCheckpointSchedule(store, settings(true, Duration.ofHours(2))).ensure();

            ArgumentCaptor<ScheduleConfiguration> created = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(store).createSchedule(created.capture());
            ScheduleConfiguration s = created.getValue();
            assertEquals("audit-checkpoints", s.getName());
            assertEquals(ScheduleConfiguration.TriggerType.HEARTBEAT, s.getTriggerType());
            assertEquals(7200L, s.getHeartbeatIntervalSeconds());
            assertTrue(s.isEnabled());
            assertTrue(AuditCheckpointSchedules.isCheckpoint(s.getMetadata()));
            assertNull(s.getAgentId());
            // The first run does not wait a whole interval: five minutes at most.
            assertFalse(s.getNextFire().isBefore(before.plusSeconds(299)));
            assertFalse(s.getNextFire().isAfter(Instant.now().plusSeconds(300)));
        }

        @Test
        void anExistingSchedule_isLeftAlone() throws Exception {
            ScheduleConfiguration existing = schedule("audit-checkpoints", null, AuditCheckpointSchedules.checkpointMetadata());
            existing.setHeartbeatIntervalSeconds(3600L);
            when(store.readScheduleByName("audit-checkpoints")).thenReturn(Optional.of(existing));

            new AuditCheckpointSchedule(store, settings(true, Duration.ofHours(1))).ensure();

            verify(store, never()).createSchedule(any());
            verify(store, never()).updateSchedule(any(), any());
        }

        @Test
        void aChangedInterval_isWrittenToTheExistingSchedule() throws Exception {
            ScheduleConfiguration existing = schedule("audit-checkpoints", null, AuditCheckpointSchedules.checkpointMetadata());
            existing.setHeartbeatIntervalSeconds(3600L);
            when(store.readScheduleByName("audit-checkpoints")).thenReturn(Optional.of(existing));

            new AuditCheckpointSchedule(store, settings(true, Duration.ofMinutes(10))).ensure();

            ArgumentCaptor<ScheduleConfiguration> updated = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(store).updateSchedule(eq("id-audit-checkpoints"), updated.capture());
            assertEquals(600L, updated.getValue().getHeartbeatIntervalSeconds());
            verify(store, never()).createSchedule(any());
        }

        /**
         * A user's schedule that merely carries the name is not the system one.
         */
        @Test
        void aSameNamedScheduleWithoutTheMarker_doesNotCount_noScheduleIsCreatedOverIt() throws Exception {
            when(store.readScheduleByName("audit-checkpoints")).thenReturn(Optional.of(schedule("audit-checkpoints", "agent-1", null)));
            when(store.readAllSchedules(anyInt(), eq(0), anyBoolean())).thenReturn(List.of());

            new AuditCheckpointSchedule(store, settings(true, Duration.ofHours(1))).ensure();

            verify(store, never()).createSchedule(any());
            verify(store, never()).updateSchedule(any(), any());
        }

        /**
         * A stored row that only carries the marker (an editor could save any metadata
         * before the marker meant something) is not adopted; the server creates its
         * own.
         */
        @Test
        void aRowThatOnlyCarriesTheMarker_isNotAdopted_theServerCreatesItsOwn() throws Exception {
            when(store.readScheduleByName("audit-checkpoints")).thenReturn(Optional.empty());
            ScheduleConfiguration legacy = schedule("renamed", "agent-1", AuditCheckpointSchedules.checkpointMetadata());
            when(store.readAllSchedules(anyInt(), eq(0), anyBoolean())).thenReturn(List.of(legacy));

            new AuditCheckpointSchedule(store, settings(true, Duration.ofHours(1))).ensure();

            ArgumentCaptor<ScheduleConfiguration> created = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(store).createSchedule(created.capture());
            assertEquals("audit-checkpoints", created.getValue().getName());
            assertNull(created.getValue().getAgentId());
            verify(store, never()).updateSchedule(any(), any());
        }

        /**
         * An older node sharing the store can claim the agentless heartbeat and
         * dead-letter it down the conversation path; the server owns the row and
         * requeues it at startup.
         */
        @Test
        void aDeadLetteredHeartbeat_isRequeuedAtStartup() throws Exception {
            ScheduleConfiguration dead = schedule("audit-checkpoints", null, AuditCheckpointSchedules.checkpointMetadata());
            dead.setHeartbeatIntervalSeconds(3600L);
            dead.setFireStatus(ScheduleConfiguration.FireStatus.DEAD_LETTERED);
            when(store.readScheduleByName("audit-checkpoints")).thenReturn(Optional.of(dead));
            when(store.readSchedule("id-audit-checkpoints")).thenReturn(dead);

            new AuditCheckpointSchedule(store, settings(true, Duration.ofHours(1))).ensure();

            verify(store).requeueDeadLetter("id-audit-checkpoints");
            verify(store, never()).createSchedule(any());
        }

        @Test
        void aStoreFailure_isSwallowed_startupGoesOn() throws Exception {
            when(store.readScheduleByName(any())).thenThrow(new IResourceStore.ResourceStoreException("db down"));

            new AuditCheckpointSchedule(store, settings(true, Duration.ofHours(1))).ensure();

            verify(store, never()).createSchedule(any());
        }
    }

    @Nested
    class Settings {

        @Test
        void outOfRangeValuesArePulledBack() {
            AuditCheckpointSettings s = new AuditCheckpointSettings(true, Duration.ofSeconds(5), Duration.ofSeconds(-1), Duration.ofSeconds(-1), 0,
                    0);

            assertEquals(Duration.ofMinutes(1), s.interval());
            assertEquals(Duration.ZERO, s.settleDelay());
            assertEquals(Duration.ZERO, s.lookback());
            assertEquals(1, s.maxEntries());
            assertEquals(1, s.keyVersion());
            assertEquals(100_000, new AuditCheckpointSettings(true, null, null, null, 5_000_000, 3).maxEntries());
            assertEquals(Duration.ofMinutes(1), new AuditCheckpointSettings(true, null, null, null, 10, 3).interval());
        }

        @Test
        void sensibleValuesAreKept() {
            AuditCheckpointSettings s = new AuditCheckpointSettings(true, Duration.ofHours(1), Duration.ofMinutes(5), Duration.ofHours(6), 10_000, 4);

            assertTrue(s.enabled());
            assertEquals(Duration.ofHours(1), s.interval());
            assertEquals(Duration.ofMinutes(5), s.settleDelay());
            assertEquals(Duration.ofHours(6), s.lookback());
            assertEquals(10_000, s.maxEntries());
            assertEquals(4, s.keyVersion());
        }
    }
}
