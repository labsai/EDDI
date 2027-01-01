/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.schedule.ScheduleOwnerScope;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.schedule.model.ScheduleTiming;
import ai.labs.eddi.utils.LogCaptureSupport;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import javax.sql.DataSource;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static ai.labs.eddi.utils.LogCaptureSupport.assertNoForgedRecordBoundary;
import static ai.labs.eddi.utils.LogCaptureSupport.captureLogsOf;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link PostgresScheduleStore} with mocked JDBC connections.
 * <p>
 * Targets error paths, edge cases in fromResultSet, and branches not covered by
 * the integration test.
 */
class PostgresScheduleStoreUnitTest {

    private DataSource dataSource;
    private Connection connection;
    private Statement statement;
    private PreparedStatement preparedStatement;
    private ResultSet resultSet;
    @SuppressWarnings("unchecked")
    private Instance<DataSource> dataSourceInstance;
    private IJsonSerialization jsonSerialization;
    private PostgresScheduleStore sut;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        statement = mock(Statement.class);
        preparedStatement = mock(PreparedStatement.class);
        resultSet = mock(ResultSet.class);
        dataSourceInstance = mock(Instance.class);
        jsonSerialization = mock(IJsonSerialization.class);

        when(dataSourceInstance.get()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeQuery()).thenReturn(resultSet);

        sut = new PostgresScheduleStore(dataSourceInstance, jsonSerialization, 100);
    }

    // ─── createSchedule ─────────────────────────────────────────

    @Test
    void createSchedule_success_returnsId() throws Exception {
        // given
        var config = newScheduleConfig();

        // when
        String id = sut.createSchedule(config);

        // then
        assertNotNull(id);
        assertNotNull(config.getId());
        assertNotNull(config.getCreatedAt());
        assertNotNull(config.getUpdatedAt());
        verify(preparedStatement).executeUpdate();
    }

    @Test
    void createSchedule_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("Duplicate"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.createSchedule(newScheduleConfig()));
    }

    @Test
    void createSchedule_nullTriggerType_setsNull() throws Exception {
        // given
        var config = newScheduleConfig();
        config.setTriggerType(null);

        // when
        sut.createSchedule(config);

        // then
        verify(preparedStatement).setString(6, null); // trigger_type (param 5 is user_id)
    }

    /**
     * GDPR erasure regression. PostgresScheduleStore did not persist userId at all
     * — the column did not exist and nothing referenced it — so a schedule read
     * back always had a null userId, the erasure scan matched nothing, and the
     * sweep reported success while the user's schedules kept firing. Mongo was
     * unaffected because it stores the whole document, which is why the Mongo-side
     * fix looked complete. These pin the column on both write paths.
     */
    @Test
    void createSchedule_persistsUserIdSoErasureCanFindIt() throws Exception {
        var config = newScheduleConfig();
        config.setUserId("user-42");

        sut.createSchedule(config);

        verify(preparedStatement).setString(5, "user-42");
    }

    @Test
    void createSchedule_keepsNoSnapshotApartFromNoTeams() throws Exception {
        var legacy = newScheduleConfig();
        legacy.setCreatorTeams(null);
        sut.createSchedule(legacy);
        verify(preparedStatement).setString(25, null);

        var noTeams = newScheduleConfig();
        noTeams.setCreatorTeams(List.of());
        sut.createSchedule(noTeams);
        verify(preparedStatement).setString(25, "[]");
    }

    @Test
    void updateSchedule_persistsUserId() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        var config = newScheduleConfig();
        config.setUserId("user-42");

        sut.updateSchedule("sched-1", config);

        verify(preparedStatement).setString(4, "user-42");
    }

    // ─── readSchedule ───────────────────────────────────────────

    @Test
    void readSchedule_found_returnsConfig() throws Exception {
        // given
        setupResultSetForSchedule();
        when(resultSet.next()).thenReturn(true);

        // when
        ScheduleConfiguration result = sut.readSchedule("sched-1");

        // then
        assertNotNull(result);
        assertEquals("sched-1", result.getId());
        assertEquals("Test Schedule", result.getName());
        assertEquals("agent1", result.getAgentId());
        assertEquals(TriggerType.CRON, result.getTriggerType());
        assertEquals(FireStatus.PENDING, result.getFireStatus());
    }

    @Test
    void readSchedule_notFound_throwsResourceNotFoundException() throws Exception {
        // given
        when(resultSet.next()).thenReturn(false);

        // when/then
        assertThrows(IResourceStore.ResourceNotFoundException.class,
                () -> sut.readSchedule("missing"));
    }

    @Test
    void readSchedule_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.readSchedule("sched-1"));
    }

    // ─── updateSchedule ─────────────────────────────────────────

    @Test
    void updateSchedule_notFound_throwsResourceNotFoundException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenReturn(0);

        // when/then
        assertThrows(IResourceStore.ResourceNotFoundException.class,
                () -> sut.updateSchedule("missing", newScheduleConfig()));
    }

    @Test
    void updateSchedule_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.updateSchedule("sched-1", newScheduleConfig()));
    }

    @Test
    void updateSchedule_success_updatesTimestamp() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenReturn(1);
        var config = newScheduleConfig();

        // when
        sut.updateSchedule("sched-1", config);

        // then
        assertNotNull(config.getUpdatedAt());
        verify(preparedStatement).executeUpdate();
    }

    /**
     * A configuration update must not touch the fire lifecycle at all.
     * <p>
     * {@code fire_status} and {@code fail_count} used to be written from the
     * caller's object (defaulting to PENDING when absent), which made every PUT a
     * read-modify-write over live state: the REST layer read PENDING, the poller
     * claimed the row, and this UPDATE then wrote PENDING back over the fresh
     * CLAIMED — un-claiming a fire that was still running, so the next poll fired
     * it a second time into the same persistent conversation. Carrying the values
     * over in the REST layer only narrowed the window to milliseconds and did
     * nothing at all for a non-REST caller. The two columns belong to
     * tryClaim/markCompleted/markFailed/setScheduleEnabled/requeueDeadLetter.
     */
    @Test
    void updateSchedule_doesNotWriteTheFireLifecycleColumns() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        var config = newScheduleConfig();
        config.setFireStatus(FireStatus.PENDING);
        config.setFailCount(0);

        sut.updateSchedule("sched-1", config);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertFalse(sql.getValue().contains("fire_status="),
                "fire_status must not be in the UPDATE SET list — a PUT would un-claim a running fire: " + sql.getValue());
        assertFalse(sql.getValue().contains("fail_count="),
                "fail_count is owned by markFailed/markCompleted, not by an edit: " + sql.getValue());
        assertTrue(sql.getValue().contains("next_fire="),
                "next_fire stays: an edited cron or interval legitimately re-arms the schedule");
        // ...but not a row on an unresolved run, whose due time names that run: decided
        // in the same UPDATE, against the status the row has when it is written.
        assertTrue(sql.getValue().contains("next_fire=CASE WHEN fire_status IN ('CLAIMED', 'FAILED', 'DEAD_LETTERED') THEN next_fire ELSE ? END"),
                "a CLAIMED, FAILED or DEAD_LETTERED row must keep its next_fire: " + sql.getValue());
    }

    // ─── schedule payload columns ───────────────────────────────
    //
    // eddi_schedules had no column at all for message, timeZone, environment,
    // agentVersion, oneTimeAt, persistentConversationId, createdBy or
    // allowSelfScheduling. Every one of them was dropped on write and read back
    // null on PostgreSQL, while MongoDB (which serializes the whole document) kept
    // them — so the same schedule behaved differently on the two backends: a CRON
    // fire ran with a null message, a Europe/Vienna cron was recomputed in UTC, a
    // test-environment schedule fired against production, and
    // conversationStrategy=persistent started a fresh conversation on every fire.

    @Test
    void createSchedule_persistsMessageTimeZoneEnvironmentAndTheRestOfThePayload() throws Exception {
        var config = newScheduleConfig();
        config.setMessage("generate the daily report");
        config.setTimeZone("Europe/Vienna");
        config.setEnvironment("test");
        config.setAgentVersion(7);
        config.setOneTimeAt("2026-09-03T10:00:00Z");
        config.setPersistentConversationId("conv-1");
        config.setCreatedBy("alice");
        config.setAllowSelfScheduling(true);

        sut.createSchedule(config);

        verify(preparedStatement).setString(17, "generate the daily report");
        verify(preparedStatement).setString(18, "2026-09-03T10:00:00Z");
        verify(preparedStatement).setString(19, "Europe/Vienna");
        verify(preparedStatement).setString(20, "test");
        verify(preparedStatement).setInt(21, 7);
        verify(preparedStatement).setString(22, "conv-1");
        verify(preparedStatement).setString(23, "alice");
        verify(preparedStatement).setBoolean(24, true);
    }

    @Test
    void updateSchedule_persistsTheEditablePayloadFields() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        var config = newScheduleConfig();
        config.setMessage("changed");
        config.setTimeZone("Europe/Vienna");
        config.setEnvironment("test");
        config.setAgentVersion(3);
        config.setAllowSelfScheduling(true);

        sut.updateSchedule("sched-1", config);

        // fire_status, fail_count and then enabled left the SET list, so every
        // parameter from next_fire on shifted down; metadata is then bound four times
        // (the CASEs that keep a stored taint and a stored gate), which shifts
        // everything after it up three.
        verify(preparedStatement).setString(16, "changed");
        verify(preparedStatement).setString(18, "Europe/Vienna");
        verify(preparedStatement).setString(19, "test");
        verify(preparedStatement).setInt(20, 3);
        verify(preparedStatement).setBoolean(21, true);
        verify(preparedStatement).setString(22, "sched-1");
    }

    @Test
    void updateSchedule_keepsAStoredEmailApprovalGateInTheSameUpdate() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        sut.updateSchedule("sched-1", newScheduleConfig());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("jsonb_build_object('emailApprovalGate', metadata->'emailApprovalGate')"),
                "a PUT whose copy predates the gate must not write it away: " + sql.getValue());
    }

    /**
     * enabled is a runtime switch owned by setScheduleEnabled. Writing it from the
     * caller's object let an editor whose copy predated another operator's /disable
     * re-enable the schedule by saving; with the column out of the SET list the
     * stored value survives inside the same UPDATE.
     */
    @Test
    void updateSchedule_doesNotWriteEnabled() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        var config = newScheduleConfig();
        config.setEnabled(true);

        sut.updateSchedule("sched-1", config);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertFalse(sql.getValue().contains("enabled"),
                "enabled must not be in the UPDATE — only /enable and /disable change it: " + sql.getValue());
    }

    /**
     * The claim/provenance columns are owned by createSchedule and by the
     * claim/completion methods — an ordinary PUT must not be able to write them.
     * Writing persistent_conversation_id from here in particular un-claimed a fire
     * that was still running.
     */
    @Test
    void updateSchedule_doesNotWriteProvenanceOrClaimColumns() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        sut.updateSchedule("sched-1", newScheduleConfig());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertFalse(sql.getValue().contains("created_at="), "created_at must not be in the UPDATE SET list");
        assertFalse(sql.getValue().contains("created_by="), "created_by must not be in the UPDATE SET list");
        assertFalse(sql.getValue().contains("last_fired="), "last_fired must not be in the UPDATE SET list");
        assertFalse(sql.getValue().contains("claimed_by="), "claimed_by must not be in the UPDATE SET list");
        assertFalse(sql.getValue().contains("persistent_conversation_id="),
                "persistent_conversation_id is owned by setPersistentConversationId");
    }

    @Test
    void setPersistentConversationId_writesThatOneFieldOnly() throws Exception {
        sut.setPersistentConversationId("sched-1", "conv-42");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().startsWith("UPDATE eddi_schedules SET persistent_conversation_id=?"));
        assertFalse(sql.getValue().contains("fire_status"), "must not touch the claim state mid-fire");
        assertFalse(sql.getValue().contains("next_fire"), "must not touch the arming mid-fire");
        verify(preparedStatement).setString(1, "conv-42");
        verify(preparedStatement).setString(3, "sched-1");
    }

    @Test
    void readSchedule_readsBackTheFullPayload() throws Exception {
        setupResultSetForSchedule();
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("message")).thenReturn("generate the daily report");
        when(resultSet.getString("time_zone")).thenReturn("Europe/Vienna");
        when(resultSet.getString("environment")).thenReturn("test");
        when(resultSet.getString("one_time_at")).thenReturn("2026-09-03T10:00:00Z");
        when(resultSet.getInt("agent_version")).thenReturn(7);
        when(resultSet.getString("persistent_conversation_id")).thenReturn("conv-1");
        when(resultSet.getString("created_by")).thenReturn("alice");
        when(resultSet.getBoolean("allow_self_scheduling")).thenReturn(true);

        ScheduleConfiguration result = sut.readSchedule("sched-1");

        assertEquals("generate the daily report", result.getMessage());
        assertEquals("Europe/Vienna", result.getTimeZone());
        assertEquals("test", result.getEnvironment());
        assertEquals("2026-09-03T10:00:00Z", result.getOneTimeAt());
        assertEquals(7, result.getAgentVersion());
        assertEquals("conv-1", result.getPersistentConversationId());
        assertEquals("alice", result.getCreatedBy());
        assertTrue(result.isAllowSelfScheduling());
    }

    @Test
    void readSchedule_jsonNullCreatorTeams_failsClosedAsNoTeams_notAsNoSnapshot() throws Exception {
        // The JSON literal null is valid JSON and parses to a Java null, which the
        // fire path reads as "no snapshot" and skips the USE re-check.
        setupResultSetForSchedule();
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("created_by")).thenReturn("alice");
        when(resultSet.getString("creator_teams")).thenReturn("null");

        ScheduleConfiguration result = sut.readSchedule("sched-1");

        assertNotNull(result.getCreatorTeams());
        assertTrue(result.getCreatorTeams().isEmpty());
    }

    @Test
    void readSchedule_sqlNullCreatorTeams_staysNoSnapshot() throws Exception {
        // Rows written before the snapshot existed: SQL NULL means "no snapshot".
        setupResultSetForSchedule();
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("creator_teams")).thenReturn(null);

        assertNull(sut.readSchedule("sched-1").getCreatorTeams());
    }

    @Test
    void readSchedule_unreadableCreatorTeams_failsClosedAsNoTeams_notAsNoSnapshot() throws Exception {
        // null would mean "no snapshot" and skip the fire-time USE re-check (fail
        // open). A corrupt value must keep the check, judged without team shares.
        setupResultSetForSchedule();
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("created_by")).thenReturn("alice");
        when(resultSet.getString("creator_teams")).thenReturn("{not json");

        ScheduleConfiguration result = sut.readSchedule("sched-1");

        assertNotNull(result.getCreatorTeams());
        assertTrue(result.getCreatorTeams().isEmpty());
    }

    /**
     * Enabling clears the failure state whether or not a nextFire could be
     * computed. Gating that reset on a non-null nextFire left a re-enabled schedule
     * stuck in FAILED/DEAD_LETTERED with a non-zero failCount, so it could never be
     * claimed again.
     */
    @Test
    void setScheduleEnabled_withoutNextFire_stillClearsTheFailureState() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        sut.setScheduleEnabled("sched-1", true, null);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        // Reset for every row but one a fire holds; the container test shows both.
        assertTrue(sql.getValue().contains("fire_status=CASE WHEN fire_status='CLAIMED' THEN fire_status ELSE ? END"));
        assertTrue(sql.getValue().contains("fail_count=CASE WHEN fire_status='CLAIMED' THEN fail_count ELSE 0 END"));
        assertTrue(sql.getValue().contains("next_retry_at=CASE WHEN fire_status='CLAIMED' THEN next_retry_at ELSE NULL END"));
        verify(preparedStatement).setString(2, FireStatus.PENDING.name());
    }

    @Test
    void deleteSchedule_cascadesTheFireLogs() throws Exception {
        sut.deleteSchedule("sched-1");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("DELETE FROM eddi_schedule_fire_logs")),
                "fire logs must be deleted with their schedule — nothing can find them afterwards");
    }

    /**
     * The cascade and the schedule delete were two autocommit statements on two
     * connections. The cascade prevents the orphan that matters (a fire log
     * carrying a conversationId whose schedule is gone), but unbunched it created
     * the opposite one: if the second statement failed the fire history was already
     * gone while the schedule survived and kept firing. One transaction makes the
     * pair all-or-nothing.
     */
    @Test
    void deleteSchedule_runsTheCascadeAndTheDeleteInOneTransaction() throws Exception {
        sut.deleteSchedule("sched-1");

        var inOrder = inOrder(connection);
        inOrder.verify(connection).setAutoCommit(false);
        inOrder.verify(connection).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void deleteSchedule_rollsBackWhenTheScheduleDeleteFails() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("lock timeout"));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> sut.deleteSchedule("sched-1"));

        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    /**
     * The three bulk delete paths cascade too, and GDPR erasure is the reason the
     * cascade exists: every fire log carries a conversationId of the user being
     * erased, and once the schedule row is gone nothing can find those logs again.
     * An erasure that reports success while leaving them behind is a compliance
     * failure. Only the single-schedule path was pinned; these cover the rest.
     */
    @Test
    void deleteSchedulesByUserId_cascadesTheFireLogsBeforeTheSchedules() throws Exception {
        sut.deleteSchedulesByUserId("user-1");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("DELETE FROM eddi_schedule_fire_logs")
                && s.contains("SELECT id FROM eddi_schedules WHERE user_id = ?")),
                "an erased user's fire logs must go with their schedules: " + sql.getAllValues());
        // Ordering matters: resolving the ids after the schedules are gone finds none.
        int cascade = indexOfSqlContaining(sql.getAllValues(), "eddi_schedule_fire_logs");
        int scheduleDelete = indexOfSqlContaining(sql.getAllValues(), "DELETE FROM eddi_schedules");
        assertTrue(cascade < scheduleDelete,
                "the cascade must run BEFORE the schedules are deleted: " + sql.getAllValues());
    }

    @Test
    void deleteSchedulesByAgentId_cascadesTheFireLogs() throws Exception {
        sut.deleteSchedulesByAgentId("agent-1");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("DELETE FROM eddi_schedule_fire_logs")
                && s.contains("SELECT id FROM eddi_schedules WHERE agent_id = ?")),
                "a deleted agent must not leave orphaned fire logs: " + sql.getAllValues());
    }

    @Test
    void deleteSchedulesByName_cascadesTheFireLogs() throws Exception {
        sut.deleteSchedulesByName("hitl-timeout-conv-1");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("DELETE FROM eddi_schedule_fire_logs")
                && s.contains("SELECT id FROM eddi_schedules WHERE name = ?")),
                "a resolved HITL pause must not leave its fire log behind: " + sql.getAllValues());
    }

    /**
     * The count these two report is the number of SCHEDULE rows removed, not the
     * fire logs the cascade deleted first. The cascade runs on the same connection
     * immediately before, so returning its row count instead would tell the GDPR
     * sweep — which logs the number as evidence of the erasure — a number that has
     * nothing to do with how many schedules were erased.
     */
    @Test
    void deleteSchedulesByUserId_returnsTheScheduleRowCountNotTheCascadeCount() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(7, 3);

        assertEquals(3, sut.deleteSchedulesByUserId("user-1"),
                "7 fire logs and 3 schedules were removed; the erasure count is 3");
    }

    /**
     * A fired one-shot stays behind disabled under its name; only enabled rows and
     * rows switched off by an undeploy are still pending.
     */
    @Test
    void countPendingSchedulesByName_countsEnabledAndUndeployDisabledRowsOnly() throws Exception {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getInt(1)).thenReturn(1);

        assertEquals(1, sut.countPendingSchedulesByName("continuation-conv-1"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("COUNT(*) FROM eddi_schedules WHERE name = ?")
                && s.contains("enabled = true OR disabled_reason = ?")), sql.getAllValues().toString());
        verify(preparedStatement).setString(1, "continuation-conv-1");
        verify(preparedStatement).setString(2, ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
    }

    @Test
    void readSchedulesByName_selectsEveryRowOfTheNameBounded() throws Exception {
        when(resultSet.next()).thenReturn(false);

        assertTrue(sut.readSchedulesByName("hitl-timeout-conv-1", 100).isEmpty());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("SELECT * FROM eddi_schedules WHERE name = ? LIMIT ?")),
                sql.getAllValues().toString());
        verify(preparedStatement).setString(1, "hitl-timeout-conv-1");
        // the limit plus the allowance for undecodable rows the read may skip
        verify(preparedStatement).setInt(2, 200);
    }

    /**
     * A result set of {@code ids} where the rows named in {@code broken} carry
     * metadata that is not JSON.
     */
    private void stubRows(List<String> ids, Set<String> broken) throws Exception {
        AtomicInteger row = new AtomicInteger(-1);
        when(resultSet.next()).thenAnswer(invocation -> row.incrementAndGet() < ids.size());
        when(resultSet.getString("id")).thenAnswer(invocation -> ids.get(row.get()));
        when(resultSet.getString("metadata")).thenAnswer(invocation -> broken.contains(ids.get(row.get())) ? "{not json" : null);
        when(jsonSerialization.deserialize(eq("{not json"), eq(Map.class))).thenThrow(new RuntimeException("bad json"));
    }

    @Test
    void readSchedulesByName_readsPastSkippedRowsToTheLimit() throws Exception {
        // One undecodable row in the first page of 100, then 99 stale rows, then the
        // row
        // that matters (a hand-disabled timeout of the current pause) at raw #101.
        List<String> ids = new ArrayList<>();
        ids.add("broken-row");
        for (int i = 0; i < 99; i++) {
            ids.add("stale-" + i);
        }
        ids.add("protected-row");
        stubRows(ids, Set.of("broken-row"));

        List<ScheduleConfiguration> rows = sut.readSchedulesByName("hitl-timeout-conv-1", 100);

        assertEquals(100, rows.size(), "100 decodable rows: the result is capped, and the caller sees it is");
        assertEquals("protected-row", rows.get(99).getId());
    }

    @Test
    void readSchedulesByName_failsWhenTheSkipAllowanceIsUsedUp() throws Exception {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            ids.add("broken-" + i);
        }
        stubRows(ids, Set.copyOf(ids));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> sut.readSchedulesByName("hitl-timeout-conv-1", 1));
    }

    @Test
    void readSchedulesByName_zeroLimitReadsNothing() throws Exception {
        assertTrue(sut.readSchedulesByName("hitl-timeout-conv-1", 0).isEmpty());

        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void readSchedulesByName_skipsAnUndecodableRowAndKeepsItsSiblings() throws Exception {
        // Two rows under the name; the first one's metadata is not JSON. One broken row
        // must not fail the read (the HITL sweep could then never repair the pause).
        when(resultSet.next()).thenReturn(true, true, false);
        when(resultSet.getString("id")).thenReturn("broken-row", "readable-row");
        when(resultSet.getString("metadata")).thenReturn("{not json", "{\"hitlType\":\"hitl_timeout\"}");
        when(jsonSerialization.deserialize(eq("{not json"), eq(Map.class))).thenThrow(new RuntimeException("bad json"));
        when(jsonSerialization.deserialize(eq("{\"hitlType\":\"hitl_timeout\"}"), eq(Map.class)))
                .thenReturn(new HashMap<>(Map.of("hitlType", "hitl_timeout")));

        List<ScheduleConfiguration> rows = sut.readSchedulesByName("hitl-timeout-conv-1", 100);

        assertEquals(1, rows.size());
        assertEquals("readable-row", rows.get(0).getId());
    }

    @Test
    void readSchedulesByName_wrapsADatabaseFailure() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> sut.readSchedulesByName("hitl-timeout-conv-1", 100));
    }

    @Test
    void countPendingSchedulesByName_wrapsADatabaseFailure() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> sut.countPendingSchedulesByName("continuation-conv-1"));
    }

    @Test
    void deleteSchedulesByName_returnsTheScheduleRowCount() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(4, 2);

        assertEquals(2, sut.deleteSchedulesByName("hitl-timeout-conv-1"));
    }

    /**
     * The cascade and the schedule delete are one transaction, so a failure in
     * either must roll BOTH back — otherwise a failed erasure has already destroyed
     * the fire history of schedules that survive and keep firing.
     */
    @Test
    void deleteWithCascade_rollsBackWhenTheScheduleDeleteFails() throws Exception {
        when(connection.getAutoCommit()).thenReturn(true); // a pooled connection's usual state
        when(preparedStatement.executeUpdate()).thenReturn(5).thenThrow(new SQLException("lock timeout"));

        var thrown = assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.deleteSchedulesByUserId("user-1"));

        assertInstanceOf(SQLException.class, thrown.getCause());
        assertEquals("lock timeout", thrown.getCause().getMessage());
        InOrder ordered = inOrder(connection);
        ordered.verify(connection).setAutoCommit(false);
        ordered.verify(connection).rollback();
        ordered.verify(connection).setAutoCommit(true); // the caller's autocommit is restored
        verify(connection, never()).commit();
    }

    /**
     * A rollback that fails too must not replace the real cause. Rethrowing the
     * rollback failure would report "connection closed" where the actual reason the
     * erasure did not happen was the lock timeout below it.
     */
    @Test
    void deleteWithCascade_rollbackFailureIsSuppressedNotSubstituted() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("lock timeout"));
        doThrow(new SQLException("connection closed")).when(connection).rollback();

        var thrown = assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.deleteSchedulesByUserId("user-1"));

        Throwable cause = thrown.getCause();
        assertEquals("lock timeout", cause.getMessage(), "the original failure must stay the cause");
        assertEquals(1, cause.getSuppressed().length);
        assertEquals("connection closed", cause.getSuppressed()[0].getMessage());
    }

    /**
     * A connection handed over with autocommit already off must be given back the
     * same way. Restoring it to {@code true} unconditionally would silently change
     * the transaction semantics of whatever the caller does with it next.
     */
    @Test
    void deleteWithCascade_restoresAutoCommitEvenWhenItWasAlreadyFalse() throws Exception {
        when(connection.getAutoCommit()).thenReturn(false);
        when(preparedStatement.executeUpdate()).thenReturn(1, 1);

        sut.deleteSchedulesByAgentId("agent-1");

        verify(connection).commit();
        verify(connection, never()).setAutoCommit(true);
    }

    // ─── fire-log deletion ──────────────────────────────────────

    @Test
    void deleteFireLogsByScheduleId_deletesByScheduleIdAndReturnsTheCount() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(12);

        assertEquals(12, sut.deleteFireLogsByScheduleId("sched-1"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertEquals("DELETE FROM eddi_schedule_fire_logs WHERE schedule_id = ?", sql.getValue());
        verify(preparedStatement).setString(1, "sched-1");
    }

    @Test
    void deleteFireLogsByScheduleId_sqlException_throwsResourceStoreException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("boom"));

        var thrown = assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.deleteFireLogsByScheduleId("sched-1"));
        assertTrue(thrown.getMessage().contains("sched-1"), thrown.getMessage());
    }

    @Test
    void deleteFireLogsOlderThan_sqlException_throwsResourceStoreException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("boom"));

        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.deleteFireLogsOlderThan(Instant.parse("2020-01-01T00:00:00Z")));
    }

    /**
     * A schedule whose triggerType is somehow absent must write SQL NULL, not the
     * string "null" and not an NPE. The column is nullable and
     * {@code fromResultSet} already tolerates a null trigger_type.
     */
    @Test
    void updateSchedule_nullTriggerType_bindsSqlNull() throws Exception {
        var config = newScheduleConfig();
        config.setTriggerType(null);
        when(preparedStatement.executeUpdate()).thenReturn(1);

        sut.updateSchedule("sched-1", config);

        verify(preparedStatement).setString(5, null);
    }

    @Test
    void setPersistentConversationId_sqlException_throwsResourceStoreException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("boom"));

        var thrown = assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.setPersistentConversationId("sched-1", "conv-1"));
        assertTrue(thrown.getMessage().contains("sched-1"), thrown.getMessage());
    }

    /**
     * The single-field write the fire path uses. It must touch
     * persistent_conversation_id (and updated_at) and NOTHING else — writing the
     * whole schedule back from the fire path un-claimed a row that was still
     * firing.
     */
    @Test
    void setPersistentConversationId_writesOnlyThatColumn() throws Exception {
        sut.setPersistentConversationId("sched-1", "conv-9");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertEquals("UPDATE eddi_schedules SET persistent_conversation_id=?, updated_at=? WHERE id=?", sql.getValue());
        verify(preparedStatement).setString(1, "conv-9");
        verify(preparedStatement).setString(3, "sched-1");
    }

    /**
     * The eight payload columns never existed on this table, so a deployment
     * upgrading into this build has to gain them — the same idempotent
     * {@code ADD COLUMN IF NOT EXISTS} pattern the metadata and user_id upgrades
     * already use. Without them a schedule reads back with a null message, a null
     * timeZone and a null environment, and {@code conversationStrategy=persistent}
     * can never work. A fresh CREATE TABLE declaring the columns is not enough:
     * every existing install already has the table.
     */
    @Test
    void ensureSchema_addsEveryMissingPayloadColumnToAPreExistingTable() throws Exception {
        // Any store call triggers the one-time ensureSchema.
        when(resultSet.next()).thenReturn(false);
        sut.readAllSchedules(10);

        ArgumentCaptor<String> ddl = ArgumentCaptor.forClass(String.class);
        verify(statement, atLeastOnce()).execute(ddl.capture());
        for (String column : List.of("agent_version", "environment", "one_time_at", "time_zone", "message",
                "persistent_conversation_id", "allow_self_scheduling", "created_by")) {
            assertTrue(ddl.getAllValues().stream().anyMatch(s -> s.contains("ADD COLUMN IF NOT EXISTS " + column)),
                    column + " has no idempotent upgrade — an existing install would never gain it");
        }
        // A NOT NULL column added to a populated table needs a DEFAULT, or the ALTER
        // fails on every row already there.
        assertTrue(ddl.getAllValues().stream()
                .anyMatch(s -> s.contains("allow_self_scheduling BOOLEAN NOT NULL DEFAULT false")),
                "a NOT NULL upgrade column must carry a DEFAULT: " + ddl.getAllValues());
    }

    private static int indexOfSqlContaining(List<String> statements, String needle) {
        for (int i = 0; i < statements.size(); i++) {
            if (statements.get(i).contains(needle)) {
                return i;
            }
        }
        return Integer.MAX_VALUE;
    }

    @Test
    void deleteFireLogsOlderThan_deletesByStartedAt() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(3);
        Instant cutoff = Instant.now().minus(90, ChronoUnit.DAYS);

        assertEquals(3, sut.deleteFireLogsOlderThan(cutoff));

        verify(preparedStatement).setLong(1, cutoff.toEpochMilli());
    }

    /**
     * The retention sweep filters on {@code started_at} alone, and PostgreSQL
     * cannot use a compound index without its leading column — so neither
     * {@code (schedule_id, started_at)} nor {@code (status, started_at)} can serve
     * it. Without a standalone index the hourly prune is a full scan of exactly the
     * table it exists to keep bounded.
     */
    @Test
    void ensureSchema_createsAStandaloneStartedAtIndexForTheRetentionSweep() throws Exception {
        when(resultSet.next()).thenReturn(false);
        sut.readAllSchedules(10);

        ArgumentCaptor<String> ddl = ArgumentCaptor.forClass(String.class);
        verify(statement, atLeastOnce()).execute(ddl.capture());
        assertTrue(ddl.getAllValues().stream()
                .anyMatch(s -> s.contains("idx_fire_logs_started_at") && s.contains("eddi_schedule_fire_logs (started_at)")),
                "the prune has no index it can use: " + ddl.getAllValues());
    }

    /**
     * The HITL redaction has to be part of the QUERY. Filtering the returned page
     * counted limit/offset over rows a non-admin cannot see, so their first page
     * could come back short or empty while later pages held their own schedules.
     * <p>
     * {@code IS DISTINCT FROM} rather than {@code <>}: a schedule with no metadata
     * yields SQL NULL there, and {@code <>} would drop every one of those rows —
     * which is every ordinary schedule.
     */
    @Test
    void readAllSchedules_excludingHitlTimeouts_filtersInTheQuery() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.readAllSchedules(50, 0, true);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("metadata->>'hitlType' IS DISTINCT FROM 'hitl_timeout'"),
                "the redaction must be in the WHERE clause: " + sql.getValue());
        assertTrue(sql.getValue().indexOf("WHERE") < sql.getValue().indexOf("LIMIT"),
                "the filter must precede LIMIT, or paging still counts hidden rows: " + sql.getValue());
    }

    @Test
    void readSchedulesByAgentId_excludingHitlTimeouts_addsTheFilterToTheAgentClause() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.readSchedulesByAgentId("agent-1", 50, 0, true);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("agent_id = ? AND metadata->>'hitlType' IS DISTINCT FROM 'hitl_timeout'"),
                "the redaction must AND onto the agent filter: " + sql.getValue());
    }

    @Test
    void readAllSchedules_asAdmin_addsNoRedactionClause() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.readAllSchedules(50, 0, false);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertFalse(sql.getValue().contains("hitlType"), "an admin listing must not be filtered: " + sql.getValue());
    }

    @Test
    void readAllSchedules_paged_ordersDeterministicallyAndBindsOffset() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.readAllSchedules(50, 100, false);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("ORDER BY created_at DESC NULLS LAST, id DESC"),
                "paging without a deterministic order skips and repeats rows");
        verify(preparedStatement).setInt(1, 50);
        verify(preparedStatement).setInt(2, 100);
    }

    /**
     * The owner scope, like the HITL redaction, belongs in the WHERE clause: a
     * post-filter counted limit/offset over other users' rows and handed a
     * non-admin a short page the paging contract reads as the end.
     */
    @Test
    void readAllSchedules_ownerScoped_filtersInTheQueryAndBindsInOrder() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.readAllSchedules(50, 100, true, ScheduleOwnerScope.visibleTo("editor-1"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        String q = sql.getValue();
        assertTrue(q.contains(" AND (user_id IS NULL OR user_id ~ '^\\s*$' OR user_id = ? OR user_id = ?)"),
                "owner scope must AND onto the HITL redaction: " + q);
        assertTrue(q.indexOf("user_id IS NULL") < q.indexOf("LIMIT"), "the owner filter must precede LIMIT: " + q);
        var order = inOrder(preparedStatement);
        order.verify(preparedStatement).setString(1, ScheduleOwnerScope.SHARED_OWNER);
        order.verify(preparedStatement).setString(2, "editor-1");
        order.verify(preparedStatement).setInt(3, 50);
        order.verify(preparedStatement).setInt(4, 100);
    }

    @Test
    void readAllSchedules_ownerScopedWithoutHitlRedaction_introducesTheWhere() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.readAllSchedules(50, 0, false, ScheduleOwnerScope.visibleTo(null));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("FROM eddi_schedules WHERE (user_id IS NULL OR user_id ~ '^\\s*$' OR user_id = ?)"),
                "a caller with no id gets only the shared-owner clause: " + sql.getValue());
        verify(preparedStatement).setString(1, ScheduleOwnerScope.SHARED_OWNER);
        verify(preparedStatement).setInt(2, 50);
        verify(preparedStatement).setInt(3, 0);
    }

    @Test
    void readSchedulesByAgentId_ownerScoped_bindsAfterTheAgent() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.readSchedulesByAgentId("agent-1", 50, 0, false, ScheduleOwnerScope.visibleTo("editor-1"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("agent_id = ? AND (user_id IS NULL"), sql.getValue());
        var order = inOrder(preparedStatement);
        order.verify(preparedStatement).setString(1, "agent-1");
        order.verify(preparedStatement).setString(2, ScheduleOwnerScope.SHARED_OWNER);
        order.verify(preparedStatement).setString(3, "editor-1");
        order.verify(preparedStatement).setInt(4, 50);
        order.verify(preparedStatement).setInt(5, 0);
    }

    @Test
    void readAllSchedules_sharedOnlyIfCreatedByCaller_bindsTheCallerForBothClauses() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.readAllSchedules(50, 10, true, ScheduleOwnerScope.visibleTo("alice").sharedOnlyIfCreatedByCaller());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        String q = sql.getValue();
        assertTrue(q.contains(" AND (((user_id IS NULL OR user_id ~ '^\\s*$' OR user_id = ?) AND created_by = ?) OR user_id = ?)"), q);
        assertFalse(q.contains("alice"), "the principal must be bound, not spliced: " + q);
        var order = inOrder(preparedStatement);
        order.verify(preparedStatement).setString(1, ScheduleOwnerScope.SHARED_OWNER);
        order.verify(preparedStatement).setString(2, "alice");
        order.verify(preparedStatement).setString(3, "alice");
        order.verify(preparedStatement).setInt(4, 50);
        order.verify(preparedStatement).setInt(5, 10);
    }

    @Test
    void readSchedulesByAgentId_withTeamCadences_matchesTheCadenceMarker() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.readSchedulesByAgentId("agent-1", 50, 0, false, ScheduleOwnerScope.visibleTo("alice").withTeamCadences());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        String q = sql.getValue();
        assertTrue(q.contains("OR user_id = ? OR metadata->>'teamCadenceType' = 'team_cadence')"), q);
        assertFalse(q.contains("created_by"), q);
        var order = inOrder(preparedStatement);
        order.verify(preparedStatement).setString(1, "agent-1");
        order.verify(preparedStatement).setString(2, ScheduleOwnerScope.SHARED_OWNER);
        order.verify(preparedStatement).setString(3, "alice");
        order.verify(preparedStatement).setInt(4, 50);
    }

    @Test
    void readAllSchedules_scopeAdmittingNothing_isFalseNotAnEmptyClause() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.readAllSchedules(50, 0, false, ScheduleOwnerScope.visibleTo(null).sharedOnlyIfCreatedByCaller());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("FROM eddi_schedules WHERE FALSE ORDER BY"), sql.getValue());
        verify(preparedStatement).setInt(1, 50);
    }

    @Test
    void readAllSchedules_unrestrictedScope_addsNoOwnerClause() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.readAllSchedules(50, 0, false, ScheduleOwnerScope.ALL);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertFalse(sql.getValue().contains("user_id"), "an unrestricted listing must not be owner-filtered: " + sql.getValue());
    }

    // ─── deleteSchedule ─────────────────────────────────────────

    @Test
    void deleteSchedule_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.deleteSchedule("sched-1"));
    }

    // ─── deleteSchedulesByAgentId ───────────────────────────────

    @Test
    void deleteSchedulesByAgentId_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.deleteSchedulesByAgentId("agent1"));
    }

    @Test
    void deleteSchedulesByAgentId_noneDeleted_returnsZero() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenReturn(0);

        // when
        int count = sut.deleteSchedulesByAgentId("non-existent-agent");

        // then
        assertEquals(0, count);
    }

    // ─── setScheduleEnabled ─────────────────────────────────────

    @Test
    void setScheduleEnabled_enableWithNextFire_setsParams() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenReturn(1);

        // when
        sut.setScheduleEnabled("sched-1", true, Instant.now().plus(1, ChronoUnit.HOURS));

        // then — should use the longer SQL with nextFire
        verify(preparedStatement).setBoolean(1, true);
        verify(preparedStatement).setString(3, FireStatus.PENDING.name());
        verify(preparedStatement).setString(5, "sched-1");
    }

    @Test
    void setScheduleEnabled_disableWithoutNextFire_setsParams() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenReturn(1);

        // when
        sut.setScheduleEnabled("sched-1", false, null);

        // then — should use the shorter SQL, recording no system reason
        verify(preparedStatement).setBoolean(1, false);
        verify(preparedStatement).setString(2, null);
        verify(preparedStatement).setString(4, "sched-1");
    }

    @Test
    void setScheduleEnabled_disableWithReason_recordsIt() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        sut.setScheduleEnabled("sched-1", false, null, ScheduleConfiguration.DISABLED_BY_UNDEPLOY);

        verify(preparedStatement).setString(2, ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
        verify(preparedStatement).setString(4, "sched-1");
    }

    @Test
    void setScheduleEnabled_notFound_throwsResourceNotFoundException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenReturn(0);

        // when/then
        assertThrows(IResourceStore.ResourceNotFoundException.class,
                () -> sut.setScheduleEnabled("missing", true, Instant.now()));
    }

    @Test
    void setScheduleEnabled_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.setScheduleEnabled("sched-1", true, Instant.now()));
    }

    // ─── tryClaim ───────────────────────────────────────────────

    @Test
    void tryClaim_success_returnsTrue() throws Exception {
        // given
        when(resultSet.next()).thenReturn(true);

        // when
        boolean claimed = sut.tryClaim("sched-1", "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent();

        // then
        assertTrue(claimed);
    }

    /**
     * A schedule disabled between the poll's read and the claim must not be
     * claimable — the claim itself re-checks {@code enabled}.
     */
    @Test
    void tryClaim_requiresTheScheduleToStillBeEnabled() throws Exception {
        when(resultSet.next()).thenReturn(true);

        sut.tryClaim("sched-1", "node-1", Instant.now(), Duration.ofMinutes(5));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("fire_status = 'CLAIMED'") && s.contains("enabled = TRUE")),
                "the claim UPDATE must re-check enabled: " + sql.getAllValues());
    }

    /**
     * A poll batch is read once and claimed row by row; a row another instance
     * claimed, fired and re-armed in between is PENDING again with a future
     * next_fire, and a claim on state alone fired it a second time.
     */
    @Test
    void tryClaim_requiresTheScheduleToStillBeDue() throws Exception {
        when(resultSet.next()).thenReturn(true);
        Instant now = Instant.parse("2030-01-01T00:00:00Z");

        sut.tryClaim("sched-1", "node-1", now, Duration.ofMinutes(5));

        String claim = claimSql();
        assertTrue(claim.contains("next_fire <= ?"), "the poller's claim must re-check next_fire: " + claim);
        verify(preparedStatement).setLong(7, now.toEpochMilli());
    }

    @Test
    void tryClaimAnyTime_hasNoDueCheck() throws Exception {
        when(resultSet.next()).thenReturn(true);

        assertTrue(sut.tryClaimAnyTime("sched-1", "node-1", Instant.now(), Duration.ofMinutes(5)).isPresent());

        String claim = claimSql();
        assertFalse(claim.contains("next_fire"), "a manual fire's claim must not depend on next_fire: " + claim);
        assertTrue(claim.contains("enabled = TRUE"), "every other claim condition still applies: " + claim);
    }

    /**
     * claimed_at is written by one instance and compared by another; on the
     * claimers' own clocks, an instance running fast stole a live claim. Both the
     * write and the expiry test use the database's clock, and the lease is bound as
     * a length, not as an instant computed here.
     */
    @Test
    void tryClaim_judgesTheLeaseOnTheDatabaseClock() throws Exception {
        when(resultSet.next()).thenReturn(true);

        sut.tryClaim("sched-1", "node-1", Instant.now(), Duration.ofMinutes(10));

        String claim = claimSql();
        assertTrue(claim.contains("claimed_at = (EXTRACT(EPOCH FROM CURRENT_TIMESTAMP) * 1000)::bigint"),
                "claimed_at must come from the database's clock: " + claim);
        assertTrue(claim.contains("claimed_at <= (EXTRACT(EPOCH FROM CURRENT_TIMESTAMP) * 1000)::bigint - ?"),
                "the lease must be measured against the database's clock: " + claim);
        verify(preparedStatement).setLong(6, Duration.ofMinutes(10).toMillis());
    }

    @Test
    void findDueSchedules_judgesTheLeaseOnTheDatabaseClock() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        sut.findDueSchedules(Instant.now(), Duration.ofMinutes(10), 3);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        String normalized = sql.getValue().replaceAll("\\s+", " ");
        assertTrue(normalized.contains("claimed_at <= (EXTRACT(EPOCH FROM CURRENT_TIMESTAMP) * 1000)::bigint - ?"),
                "the lease must be measured against the database's clock: " + normalized);
        verify(preparedStatement).setLong(2, Duration.ofMinutes(10).toMillis());
    }

    /** The claim UPDATE, whitespace-normalized. */
    private String claimSql() throws Exception {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        return sql.getAllValues().stream().filter(q -> q.contains("SET fire_status = 'CLAIMED'")).findFirst()
                .orElseThrow(() -> new AssertionError("no claim UPDATE: " + sql.getAllValues())).replaceAll("\\s+", " ");
    }

    @Test
    void tryClaim_alreadyClaimed_returnsFalse() throws Exception {
        // given
        when(resultSet.next()).thenReturn(false);

        // when
        boolean claimed = sut.tryClaim("sched-1", "node-2", Instant.now(), Duration.ofMinutes(5)).isPresent();

        // then
        assertFalse(claimed);
    }

    @Test
    void tryClaim_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.tryClaim("sched-1", "node-1", Instant.now(), Duration.ofMinutes(5)));
    }

    // ─── markCompleted ──────────────────────────────────────────

    @Test
    void markCompleted_withNextFire_reschedules() throws Exception {
        // given
        Instant next = Instant.now().plus(1, ChronoUnit.DAYS);

        // when
        sut.markCompleted("sched-1", next);

        // then — with nextFire: params are lastFired(1), nextFire(2), updatedAt(3),
        // id(4)
        verify(preparedStatement).setString(4, "sched-1");
    }

    @Test
    void markCompleted_withoutNextFire_disables() throws Exception {
        // when
        sut.markCompleted("sched-1", null);

        // then — without nextFire: params are lastFired(1), updatedAt(2), id(3)
        verify(preparedStatement).setString(3, "sched-1");
    }

    @Test
    void markCompleted_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.markCompleted("sched-1", Instant.now()));
    }

    // ─── markSkipped ────────────────────────────────────────────

    /**
     * A skipped fire releases the claim and re-arms the cadence — and the statement
     * must touch nothing else. Incrementing {@code fail_count} here dead-letters a
     * healthy heartbeat during a human pause; clearing it lets a schedule that
     * alternates failing and skipping dodge {@code max-retries} forever. Neither
     * belongs in a skip, and nor does {@code last_fired}: nothing fired.
     */
    @Test
    void markSkipped_reArmsWithoutTouchingTheRetryState() throws Exception {
        // when
        sut.markSkipped("sched-1", Instant.parse("2099-01-01T00:00:00Z"));

        // then
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        String sqlText = sql.getValue();
        assertTrue(sqlText.contains("next_fire=?"), "the cadence must be re-armed: " + sqlText);
        assertTrue(sqlText.contains("fire_status='PENDING'"), "the claim must be released: " + sqlText);
        assertTrue(sqlText.contains("claimed_by=NULL"), "the claim owner must be cleared: " + sqlText);
        assertFalse(sqlText.contains("fail_count"), "a skip is neither a failure nor a success: " + sqlText);
        assertFalse(sqlText.contains("last_fired"), "nothing fired, so last_fired must not move: " + sqlText);
        assertFalse(sqlText.contains("next_retry_at"), "a skip does not put the schedule into (or out of) retry: " + sqlText);
        verify(preparedStatement).setLong(1, Instant.parse("2099-01-01T00:00:00Z").toEpochMilli());
        verify(preparedStatement).setString(3, "sched-1");
    }

    @Test
    void markSkipped_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.markSkipped("sched-1", Instant.now()));
    }

    // ─── markFailed ─────────────────────────────────────────────

    @Test
    void markFailed_setsRetryAt() throws Exception {
        // given
        Instant retry = Instant.now().plus(5, ChronoUnit.MINUTES);

        // when
        sut.markFailed("sched-1", retry);

        // then
        verify(preparedStatement).setLong(1, retry.toEpochMilli());
        verify(preparedStatement).setString(3, "sched-1");
    }

    @Test
    void markFailed_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.markFailed("sched-1", Instant.now()));
    }

    // ─── markDeadLettered ───────────────────────────────────────

    @Test
    void markDeadLettered_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.markDeadLettered("sched-1"));
    }

    // ─── requeueDeadLetter ──────────────────────────────────────

    @Test
    void requeueDeadLetter_notDeadLettered_throwsResourceNotFoundException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenReturn(0);

        // when/then
        assertThrows(IResourceStore.ResourceNotFoundException.class,
                () -> sut.requeueDeadLetter("sched-1"));
    }

    @Test
    void requeueDeadLetter_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.requeueDeadLetter("sched-1"));
    }

    @Test
    void requeueDeadLetter_success_resets() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenReturn(1);

        // when
        sut.requeueDeadLetter("sched-1");

        // then
        verify(preparedStatement).setString(3, "sched-1");
    }

    // ─── findDueSchedules ───────────────────────────────────────

    @Test
    void findDueSchedules_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.findDueSchedules(Instant.now(), Duration.ofMinutes(30), 3));
    }

    @Test
    void findDueSchedules_skipsAnUndecodableRowAndReturnsItsReadableSiblings() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        stubRows(List.of("broken-row", "readable-row"), Set.of("broken-row"));

        List<ScheduleConfiguration> rows = sut.findDueSchedules(Instant.now(), Duration.ofMinutes(30), 3);

        assertEquals(1, rows.size(), "the poll is not failed by one undecodable row");
        assertEquals("readable-row", rows.get(0).getId());
    }

    @Test
    void findDueSchedules_readsPastUndecodableRowsToAFullBatch() throws Exception {
        var batchOfOne = new PostgresScheduleStore(dataSourceInstance, jsonSerialization, 1);
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        stubRows(List.of("broken-row", "readable-row", "next-row"), Set.of("broken-row"));

        List<ScheduleConfiguration> rows = batchOfOne.findDueSchedules(Instant.now(), Duration.ofMinutes(30), 3);

        assertEquals(1, rows.size(), "a full batch of decodable rows, no more");
        assertEquals("readable-row", rows.get(0).getId(), "the undecodable head row does not take the batch's only slot");
        verify(preparedStatement).setInt(5, 101); // the batch plus the allowance for skipped rows
    }

    @Test
    void findDueSchedules_ordersMostOverdueFirst() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        sut.findDueSchedules(Instant.now(), Duration.ofMinutes(30), 3);

        // An unordered LIMIT returns an arbitrary subset once more rows are due than
        // one poll batch holds; the oldest due fire must be served first.
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        String normalized = sql.getValue().replaceAll("\\s+", " ");
        assertTrue(normalized.contains("ORDER BY next_fire ASC, id ASC LIMIT ?"), normalized);
    }

    /**
     * Dead-lettered rows keep {@code enabled=true} and their old {@code next_fire},
     * so they sorted first in the due scan. The query names the exclusion that the
     * partial index {@code idx_schedules_due_live} is built on, which is what lets
     * the planner use it.
     */
    @Test
    void findDueSchedules_neverLooksAtDeadLetteredRows() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        sut.findDueSchedules(Instant.now(), Duration.ofMinutes(30), 3);
        verify(resultSet).close();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        String normalized = sql.getValue().replaceAll("\\s+", " ");
        assertTrue(normalized.contains("enabled = true AND fire_status <> 'DEAD_LETTERED' AND next_fire <= ?"), normalized);
    }

    // ─── readAllSchedules ───────────────────────────────────────

    @Test
    void readAllSchedules_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.readAllSchedules(10));
    }

    // ─── readSchedulesByAgentId ─────────────────────────────────

    @Test
    void readSchedulesByAgentId_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.readSchedulesByAgentId("agent1"));
    }

    // ─── logFire ────────────────────────────────────────────────

    @Test
    void logFire_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));
        var log = new ScheduleFireLog("log-1", "sched-1", "fire-1",
                Instant.now(), Instant.now(), Instant.now(),
                "COMPLETED", "n1", "conv-1", null, 1, 0.05);

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.logFire(log));
    }

    @Test
    void logFire_withNullInstants_setsNulls() throws Exception {
        // given — null fireTime, startedAt, completedAt
        var log = new ScheduleFireLog("log-1", "sched-1", "fire-1",
                null, null, null,
                "PENDING", "n1", null, "error msg", 1, 0.0);

        // when
        sut.logFire(log);

        // then — nullableEpoch should set SQL NULL for nulls
        verify(preparedStatement).setNull(4, Types.BIGINT); // fireTime
        verify(preparedStatement).setNull(5, Types.BIGINT); // startedAt
        verify(preparedStatement).setNull(6, Types.BIGINT); // completedAt
        // cost=0.0 should also set NULL (via setNullableDouble)
        verify(preparedStatement).setNull(12, Types.DOUBLE);
    }

    /**
     * The write-side half of the erasure guarantee, and the half that actually
     * closes the window.
     * <p>
     * The cascade transaction and the post-commit sweep remove the fire logs that
     * exist when they run, but neither can stop a fire that is mid-flight at that
     * moment from inserting its log afterwards — and an erasure is exactly when a
     * schedule is most likely to be mid-fire. That late row carries the erased
     * user's conversationId and is findable only by a scheduleId that no longer
     * resolves, so no erasure path can ever reach it: a GDPR erasure would report
     * success over personal data it left behind.
     * <p>
     * {@code INSERT ... SELECT ... WHERE EXISTS} makes the row conditional on the
     * schedule being visible to the statement that writes it, so the log is either
     * written while the schedule is still there or not written at all. Without the
     * guard this is an unconditional {@code VALUES} insert that always lands.
     */
    @Test
    void logFire_guardsTheInsertOnTheScheduleStillExisting() throws Exception {
        var log = new ScheduleFireLog("log-1", "sched-erased", "fire-1",
                Instant.now(), Instant.now(), Instant.now(),
                "COMPLETED", "n1", "conv-erased", null, 1, 0.05);

        sut.logFire(log);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("WHERE EXISTS (SELECT 1 FROM eddi_schedules WHERE id = ?)"),
                "the fire-log insert must be conditional on the schedule still existing: " + sql.getValue());
        assertFalse(sql.getValue().contains("VALUES"),
                "an unconditional VALUES insert cannot be guarded: " + sql.getValue());
        // The guard's own parameter, bound last so the twelve column parameters keep
        // the indices logFire_withNullInstants_setsNulls pins.
        verify(preparedStatement).setString(13, "sched-erased");
    }

    /**
     * The guard must not cost the normal path its row: a fire of a schedule that
     * still exists writes exactly as before, with the twelve column parameters at
     * their original indices.
     */
    @Test
    void logFire_normalPathStillWritesTheRow() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        var log = new ScheduleFireLog("log-1", "sched-1", "fire-1",
                Instant.now(), Instant.now(), Instant.now(),
                "COMPLETED", "n1", "conv-1", null, 1, 0.05);

        sut.logFire(log);

        verify(preparedStatement).setString(1, "log-1");
        verify(preparedStatement).setString(2, "sched-1");
        verify(preparedStatement).setString(9, "conv-1");
        verify(preparedStatement).executeUpdate();
    }

    /**
     * Zero rows written is the guard doing its job, not a failure. Throwing here
     * would turn a benign race — the schedule was erased while this fire ran — into
     * an error on the fire path, and {@code ScheduleFireExecutor} would log it as
     * though the store were broken.
     */
    @Test
    void logFire_zeroRowsFromTheGuardIsNotAnError() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);
        var log = new ScheduleFireLog("log-1", "sched-erased", "fire-1",
                Instant.now(), Instant.now(), Instant.now(),
                "COMPLETED", "n1", "conv-erased", null, 1, 0.05);

        assertDoesNotThrow(() -> sut.logFire(log));
    }

    // ─── readFireLogs ───────────────────────────────────────────

    @Test
    void readFireLogs_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.readFireLogs("sched-1", 10));
    }

    // ─── readFailedFireLogs ─────────────────────────────────────

    @Test
    void readFailedFireLogs_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.readFailedFireLogs(10));
    }

    // ─── fromResultSet edge cases ───────────────────────────────

    @Test
    void fromResultSet_nullTriggerType_doesNotSetTriggerType() throws Exception {
        // given
        setupResultSetForSchedule();
        doReturn(null).when(resultSet).getString("trigger_type");
        when(resultSet.next()).thenReturn(true);

        // when
        ScheduleConfiguration result = sut.readSchedule("sched-1");

        // then
        assertEquals(TriggerType.CRON, result.getTriggerType());
    }

    @Test
    void fromResultSet_invalidTriggerType_ignoredGracefully() throws Exception {
        // given
        setupResultSetForSchedule();
        doReturn("INVALID_TYPE").when(resultSet).getString("trigger_type");
        when(resultSet.next()).thenReturn(true);

        // when
        ScheduleConfiguration result = sut.readSchedule("sched-1");

        // then — invalid trigger type is silently ignored, keeping default
        assertEquals(TriggerType.CRON, result.getTriggerType());
    }

    @Test
    void fromResultSet_invalidFireStatus_ignoredGracefully() throws Exception {
        // given
        setupResultSetForSchedule();
        doReturn("UNKNOWN_STATUS").when(resultSet).getString("fire_status");
        when(resultSet.next()).thenReturn(true);

        // when
        ScheduleConfiguration result = sut.readSchedule("sched-1");

        // then — invalid fire status silently ignored, keeping default
        assertEquals(FireStatus.PENDING, result.getFireStatus());
    }

    @Test
    void fromResultSet_nullFireStatus_keepsDefault() throws Exception {
        // given
        setupResultSetForSchedule();
        doReturn(null).when(resultSet).getString("fire_status");
        when(resultSet.next()).thenReturn(true);

        // when
        ScheduleConfiguration result = sut.readSchedule("sched-1");

        // then — null fire status keeps default PENDING
        assertEquals(FireStatus.PENDING, result.getFireStatus());
    }

    @Test
    void fromResultSet_nullHeartbeatInterval_keepsNull() throws Exception {
        // given
        setupResultSetForSchedule();
        when(resultSet.getLong("heartbeat_interval_seconds")).thenReturn(0L);
        when(resultSet.wasNull()).thenReturn(true, false, false, false, false, false, false, false, false, false);
        when(resultSet.next()).thenReturn(true);

        // when
        ScheduleConfiguration result = sut.readSchedule("sched-1");

        // then
        assertNull(result.getHeartbeatIntervalSeconds());
    }

    // ─── ensureSchema failure ───────────────────────────────────

    @Test
    void ensureSchema_sqlException_surfacesToTheCaller() throws Exception {
        // given
        DataSource failDs = mock(DataSource.class);
        when(failDs.getConnection()).thenThrow(new SQLException("Schema error"));

        @SuppressWarnings("unchecked")
        Instance<DataSource> failInstance = mock(Instance.class);
        when(failInstance.get()).thenReturn(failDs);

        var freshStore = new PostgresScheduleStore(failInstance, jsonSerialization, 100);

        // when/then — a failed schema creation is no longer swallowed: the caller sees
        // it
        // (and the next call retries it)
        assertThrows(IllegalStateException.class,
                () -> freshStore.readAllSchedules(10));
    }

    // ─── Helpers ────────────────────────────────────────────────

    private ScheduleConfiguration newScheduleConfig() {
        var config = new ScheduleConfiguration();
        config.setName("Test Schedule");
        config.setAgentId("agent1");
        config.setTenantId("tenant1");
        config.setTriggerType(TriggerType.CRON);
        config.setCronExpression("0 9 * * MON-FRI");
        config.setConversationStrategy("new");
        config.setEnabled(true);
        config.setNextFire(Instant.now().plus(1, ChronoUnit.DAYS));
        config.setFireStatus(FireStatus.PENDING);
        return config;
    }

    /**
     * The transaction removes the logs of the schedules that existed when it
     * started. It cannot stop the fire that is running RIGHT NOW on one of those
     * schedules from committing its log a moment later — and an erasure is exactly
     * when a schedule is most likely to be mid-fire. That log then carries the
     * erased user's conversationId with no schedule left to find it by, which is
     * the orphan the whole cascade exists to prevent.
     * <p>
     * Hence the second pass over the ids resolved inside the transaction, after the
     * commit. MongoScheduleStore reaches the same guarantee the same way.
     */
    @Test
    void deleteSchedulesByUserId_sweepsTheFireLogsAgainAfterTheSchedulesAreGone() throws Exception {
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString(1)).thenReturn("sched-erased");

        sut.deleteSchedulesByUserId("user-1");

        InOrder ordered = inOrder(connection, preparedStatement);
        ordered.verify(connection).commit();
        ordered.verify(connection).prepareStatement("DELETE FROM eddi_schedule_fire_logs WHERE schedule_id = ?");
        ordered.verify(preparedStatement).setString(1, "sched-erased");
        ordered.verify(preparedStatement).executeBatch();
        // The sweep runs on its own connection outside the transaction, so it owns
        // both handles and must close them. Asserted rather than assumed: a static
        // analyser reading this file sees prepareStatement() and cannot tell that
        // `connection` is a mock, and the honest answer to that is a test that fails
        // if the try-with-resources in sweepFireLogsOf were ever unwrapped.
        verify(preparedStatement, atLeastOnce()).close();
        verify(connection, atLeastOnce()).close();
    }

    /**
     * The single-schedule path needs the second pass MORE than the bulk ones — it
     * is the one an operator uses to remove a schedule that is firing right now —
     * and it knows its id without resolving anything.
     */
    @Test
    void deleteSchedule_sweepsTheFireLogsAgainAfterTheScheduleIsGone() throws Exception {
        sut.deleteSchedule("sched-1");

        InOrder ordered = inOrder(connection, preparedStatement);
        ordered.verify(connection).commit();
        ordered.verify(connection).prepareStatement("DELETE FROM eddi_schedule_fire_logs WHERE schedule_id = ?");
        ordered.verify(preparedStatement).setString(1, "sched-1");
        ordered.verify(preparedStatement).executeBatch();
        verify(preparedStatement, atLeastOnce()).close();
        verify(connection, atLeastOnce()).close();
    }

    /**
     * A failing sweep must be reported, not swallowed: the schedules are already
     * gone at that point, so the caller (a GDPR erasure above all) has to be able
     * to tell "the erasure did not happen" from "the schedules went but their fire
     * logs may not have".
     */
    @Test
    void deleteSchedule_aFailingPostDeleteSweepIsReportedNotSwallowed() throws Exception {
        when(preparedStatement.executeBatch()).thenThrow(new SQLException("connection reset"));

        var thrown = assertThrows(IResourceStore.ResourceStoreException.class, () -> sut.deleteSchedule("sched-1"));

        assertTrue(thrown.getMessage().contains("sweep"),
                "the second pass must be distinguishable from the first in the error: " + thrown.getMessage());
        verify(connection).commit();
    }

    // ─── outcome writes are fenced by the claim's fireId ────────

    /**
     * Lease stealing is deliberate, so a fire that overran its lease and a
     * replacement fire can be in flight at once. An outcome write keyed on
     * {@code id} alone lets the loser release or fail the WINNER's claim on its way
     * out — the row goes back to PENDING with a fire still running, and the next
     * poll starts a third copy. The extra {@code fire_id} predicate makes the stale
     * UPDATE match zero rows instead.
     */
    @Test
    void markCompleted_fencesTheUpdateOnTheClaimsFireId() throws Exception {
        sut.markCompleted("sched-1", "sched-1_fire-a", Instant.now().plusSeconds(60));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("AND fire_id=?"), "the outcome write must be fenced: " + sql.getValue());
        // A claim /enable or /retry released keeps its fire_id; only a held claim may
        // be written, and the literal leaves the bind indexes as they were.
        assertTrue(sql.getValue().contains("AND fire_id=? AND fire_status='CLAIMED'"), "only a held claim: " + sql.getValue());
        verify(preparedStatement).setString(5, "sched-1_fire-a");
    }

    @Test
    void markCompleted_oneShot_fencesTheUpdateOnTheClaimsFireId() throws Exception {
        sut.markCompleted("sched-1", "sched-1_fire-a", null);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("AND fire_id=?"), "the outcome write must be fenced: " + sql.getValue());
        verify(preparedStatement).setString(4, "sched-1_fire-a");
    }

    /**
     * The no-next-fire reason is written by the fenced completion itself, never by
     * a second UPDATE by id that could overwrite an operator's enable.
     */
    @Test
    void markCompleted_withADisableReason_writesItInTheSameFencedStatement() throws Exception {
        sut.markCompleted("sched-1", "sched-1_fire-a", null, ScheduleConfiguration.DISABLED_NO_NEXT_FIRE);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("enabled=false") && sql.getValue().contains("disabled_reason=?"), sql.getValue());
        assertTrue(sql.getValue().contains("AND fire_id=?"), "the disable must be fenced with the completion: " + sql.getValue());
        verify(preparedStatement).setString(2, ScheduleConfiguration.DISABLED_NO_NEXT_FIRE);
        verify(preparedStatement).setString(4, "sched-1");
        verify(preparedStatement).setString(5, "sched-1_fire-a");
        verify(preparedStatement, times(1)).executeUpdate();
    }

    @Test
    void markCompleted_oneShotWithoutAReason_leavesTheReasonColumnAlone() throws Exception {
        sut.markCompleted("sched-1", "sched-1_fire-a", null);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertFalse(sql.getValue().contains("disabled_reason"), sql.getValue());
    }

    /**
     * A completion that re-arms from the stored timing is conditional on it, in the
     * same fenced statement: an edit that changed the timing since the read makes
     * it match nothing, and the caller reads the row again.
     */
    @Test
    void completeIfTimingUnchanged_addsTheTimingConditionAfterTheFence_andReportsWhetherItWrote() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1, 0);
        ScheduleTiming timing = new ScheduleTiming(TriggerType.HEARTBEAT, null, 120L, "UTC", null);
        Instant next = Instant.ofEpochMilli(9_000);

        assertTrue(sut.completeIfTimingUnchanged("sched-1", "sched-1_fire-a", next, null, timing));
        assertFalse(sut.completeIfTimingUnchanged("sched-1", "sched-1_fire-a", next, null, timing));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, times(2)).prepareStatement(sql.capture());
        String statement = sql.getAllValues().get(0);
        assertTrue(statement
                .contains("AND fire_id=? AND fire_status='CLAIMED' AND (trigger_type IS NOT DISTINCT FROM ? OR (? = 'CRON' AND trigger_type IS NULL))"
                        + " AND cron_expression IS NOT DISTINCT FROM ? AND heartbeat_interval_seconds IS NOT DISTINCT FROM ?"
                        + " AND time_zone IS NOT DISTINCT FROM ? AND one_time_at IS NOT DISTINCT FROM ?"),
                statement);
        verify(preparedStatement, times(2)).setString(5, "sched-1_fire-a");
        verify(preparedStatement, times(2)).setString(6, "HEARTBEAT");
        verify(preparedStatement, times(2)).setString(7, "HEARTBEAT");
        verify(preparedStatement, times(2)).setString(8, null);
        verify(preparedStatement, times(2)).setLong(9, 120L);
        verify(preparedStatement, times(2)).setString(10, "UTC");
        verify(preparedStatement, times(2)).setString(11, null);
    }

    @Test
    void dismissDeadLetterIfTimingUnchanged_isConditionalOnDeadLetteredAndOnTheTiming() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);
        ScheduleTiming timing = new ScheduleTiming(TriggerType.CRON, "0 9 * * *", null, "UTC", null);

        assertFalse(sut.dismissDeadLetterIfTimingUnchanged("sched-1", Instant.ofEpochMilli(9_000), timing),
                "a miss is reported, not thrown: the caller reads the row again");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("fire_status='DEAD_LETTERED' AND (trigger_type IS NOT DISTINCT FROM ?"), sql.getValue());
        verify(preparedStatement).setString(3, "sched-1");
        verify(preparedStatement).setString(4, "CRON");
        verify(preparedStatement).setString(6, "0 9 * * *");
        verify(preparedStatement).setNull(7, Types.BIGINT);
    }

    @Test
    void enableIfTimingUnchanged_isConditionalOnTheTiming() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        ScheduleTiming timing = new ScheduleTiming(TriggerType.CRON, null, null, "UTC", "2099-01-01T00:00:00Z");

        assertTrue(sut.enableIfTimingUnchanged("sched-1", Instant.ofEpochMilli(9_000), timing));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        // The operator's /enable releases a claim: no CLAIMED guard (that is the deploy
        // hook's setScheduleEnabled).
        assertTrue(sql.getValue().startsWith("UPDATE eddi_schedules SET enabled=?, next_fire=?, fire_status=?, fail_count=0"),
                sql.getValue());
        assertFalse(sql.getValue().contains("CASE WHEN fire_status='CLAIMED'"), sql.getValue());
        assertTrue(sql.getValue().contains("WHERE id=? AND (trigger_type IS NOT DISTINCT FROM ?"), sql.getValue());
        verify(preparedStatement).setString(5, "sched-1");
        verify(preparedStatement).setString(11, "2099-01-01T00:00:00Z");
    }

    @Test
    void enableIfTimingUnchanged_withATurnOrigin_taintsInTheSameUpdate() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        ScheduleTiming timing = new ScheduleTiming(TriggerType.CRON, null, null, "UTC", "2099-01-01T00:00:00Z");

        assertTrue(sut.enableIfTimingUnchanged("sched-1", Instant.ofEpochMilli(9_000), timing, "email"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("jsonb_build_object('turnOrigin', ?::text) WHERE id=? AND (trigger_type IS NOT DISTINCT FROM ?"),
                sql.getValue());
        // enabled, next_fire, fire_status, updated_at, then the origin, then the id.
        verify(preparedStatement).setString(5, "email");
        verify(preparedStatement).setString(6, "sched-1");
    }

    @Test
    void dismissDeadLetterIfTimingUnchanged_withATurnOrigin_taintsInTheSameUpdate() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        ScheduleTiming timing = new ScheduleTiming(TriggerType.CRON, null, null, "UTC", "2099-01-01T00:00:00Z");

        assertTrue(sut.dismissDeadLetterIfTimingUnchanged("sched-1", Instant.ofEpochMilli(9_000), timing, "email"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("jsonb_build_object('turnOrigin', ?::text) WHERE id=? AND fire_status='DEAD_LETTERED'"),
                sql.getValue());
        // next_fire, updated_at, then the origin, then the id.
        verify(preparedStatement).setString(3, "email");
        verify(preparedStatement).setString(4, "sched-1");
    }

    @Test
    void recordOccurrenceConversation_isConditionalOnTheRun_andReportsWhetherItWrote() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1, 0);

        assertTrue(sut.recordOccurrenceConversation("sched-1", "sched-1@5000", "conv-a", null, null));
        assertFalse(sut.recordOccurrenceConversation("sched-1", "sched-1@5000", "conv-b", "conv-old", "sched-1_fire-a"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, times(2)).prepareStatement(sql.capture());
        String unfenced = sql.getAllValues().get(0);
        assertFalse(unfenced.contains("fire_id"), "no claim, no fence: " + unfenced);
        String q = sql.getValue();
        assertTrue(q.startsWith("UPDATE eddi_schedules SET occurrence_run_id=?, occurrence_conversation_id=?, updated_at=?"), q);
        assertTrue(q.contains("occurrence_run_id IS DISTINCT FROM ?") && q.contains("occurrence_conversation_id IS NOT DISTINCT FROM ?"), q);
        assertTrue(q.endsWith(" AND fire_id=? AND fire_status='CLAIMED'"), "fenced to the attempt's held claim: " + q);
        String set = q.substring(0, q.indexOf("WHERE"));
        assertFalse(set.contains("fire_status") || set.contains("enabled"), "nothing but the record: " + set);
        verify(preparedStatement).setString(6, "conv-old");
        verify(preparedStatement).setString(7, "sched-1_fire-a");
    }

    @Test
    void readSchedule_readsTheOccurrenceRecord_andAnOldRowHasNone() throws Exception {
        setupResultSetForSchedule();
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("occurrence_run_id")).thenReturn("sched-1@5000");
        when(resultSet.getString("occurrence_conversation_id")).thenReturn("conv-7");

        ScheduleConfiguration result = sut.readSchedule("sched-1");
        assertEquals("sched-1@5000", result.getOccurrenceRunId());
        assertEquals("conv-7", result.getOccurrenceConversationId());

        when(resultSet.getString("occurrence_run_id")).thenReturn(null);
        when(resultSet.getString("occurrence_conversation_id")).thenReturn(null);
        assertNull(sut.readSchedule("sched-1").getOccurrenceConversationId());

        ArgumentCaptor<String> ddl = ArgumentCaptor.forClass(String.class);
        verify(statement, atLeastOnce()).execute(ddl.capture());
        for (String column : List.of("occurrence_run_id", "occurrence_conversation_id")) {
            assertTrue(ddl.getAllValues().stream().anyMatch(s -> s.contains("ADD COLUMN IF NOT EXISTS " + column)), column);
        }
    }

    @Test
    void markFailed_fencesTheUpdateOnTheClaimsFireId() throws Exception {
        sut.markFailed("sched-1", "sched-1_fire-a", Instant.now().plusSeconds(60));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("AND fire_id=?"), "the outcome write must be fenced: " + sql.getValue());
        verify(preparedStatement).setString(4, "sched-1_fire-a");
    }

    @Test
    void releaseClaim_isFencedAndCountsNoFailure() throws Exception {
        Instant retryAt = Instant.now().plusSeconds(15);

        sut.releaseClaim("sched-1", "sched-1_fire-a", retryAt);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("AND fire_id=?"), "the release must be fenced: " + sql.getValue());
        assertFalse(sql.getValue().contains("fail_count"), "a release uses up no retry: " + sql.getValue());
        assertTrue(sql.getValue().contains("fire_status='FAILED'"), sql.getValue());
        assertTrue(sql.getValue().contains("claimed_by=NULL") && sql.getValue().contains("claimed_at=NULL"), sql.getValue());
        verify(preparedStatement).setLong(1, retryAt.toEpochMilli());
        verify(preparedStatement).setString(3, "sched-1");
        verify(preparedStatement).setString(4, "sched-1_fire-a");
        verify(preparedStatement).executeUpdate();
    }

    @Test
    void markSkipped_fencesTheUpdateOnTheClaimsFireId() throws Exception {
        sut.markSkipped("sched-1", "sched-1_fire-a", Instant.parse("2099-01-01T00:00:00Z"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("AND fire_id=?"), "the outcome write must be fenced: " + sql.getValue());
        verify(preparedStatement).setString(4, "sched-1_fire-a");
    }

    @Test
    void markDeadLettered_fencesTheUpdateOnTheClaimsFireId() throws Exception {
        sut.markDeadLettered("sched-1", "sched-1_fire-a");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("AND fire_id=?"), "the last attempt must be fenced too: " + sql.getValue());
        verify(preparedStatement).setString(3, "sched-1_fire-a");
        // dismissDeadLetter leaves enabled untouched on the premise that running out
        // of retries never disables a schedule; this pins that premise.
        assertFalse(sql.getValue().contains("enabled"), "dead-lettering must not disable the schedule: " + sql.getValue());
    }

    /**
     * The unfenced overload is for the one caller that holds no claim —
     * {@code dismissDeadLetter}, where no fire is running by definition. It must
     * still match by id alone, or dismissing a dead letter would silently do
     * nothing.
     */
    @Test
    void markCompleted_withoutAFireId_matchesByScheduleIdAlone() throws Exception {
        sut.markCompleted("sched-1", Instant.now().plusSeconds(60));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertFalse(sql.getValue().contains("fire_id=?"), "an unfenced write must not add a predicate it cannot bind: " + sql.getValue());
    }

    @Test
    void dismissDeadLetter_isConditionalOnDeadLetteredState() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        sut.dismissDeadLetter("sched-1", Instant.now().plusSeconds(60));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("fire_status='DEAD_LETTERED'"),
                "an unconditional reset would clear a live claim and double-fire the schedule: " + sql.getValue());
        assertFalse(sql.getValue().contains("last_fired"), "nothing fired: " + sql.getValue());
        verify(preparedStatement).setString(3, "sched-1");
    }

    /**
     * Dead-lettering never clears {@code enabled}, so a row that is disabled was
     * disabled on purpose (operator or undeploy). Dismissing the failure must leave
     * that alone rather than silently re-enabling the schedule.
     */
    @Test
    void dismissDeadLetter_withNextFire_leavesEnabledUntouched() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        sut.dismissDeadLetter("sched-1", Instant.now().plusSeconds(60));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertFalse(sql.getValue().contains("enabled"), "dismissal must not override an operator's enable/disable: " + sql.getValue());
    }

    @Test
    void dismissDeadLetter_withoutNextFire_disables() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        sut.dismissDeadLetter("sched-1", null);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("enabled=false"), sql.getValue());
        verify(preparedStatement).setString(2, "sched-1");
    }

    /**
     * CWE-117 (code scanning alert 556): the schedule id is a path parameter on the
     * dismiss endpoint and reaches the "Dismissed" line, so a CRLF in it must not
     * forge a second log record.
     */
    @Test
    void dismissDeadLetter_forgedScheduleId_cannotForgeALogRecord() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        String forgedId = "sched-1" + LogCaptureSupport.FORGED_RECORD;

        List<String> logged = captureLogsOf(PostgresScheduleStore.class, () -> {
            try {
                sut.dismissDeadLetter(forgedId, null);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });

        assertNoForgedRecordBoundary(logged, "PostgresScheduleStore's dismissed-dead-letter line");
        assertTrue(logged.stream().anyMatch(value -> value.contains("sched-1")), "the id is sanitized, not dropped: " + logged);
    }

    @Test
    void dismissDeadLetter_notDeadLettered_throwsNotFound() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> sut.dismissDeadLetter("sched-1", Instant.now()));
    }

    private void setupResultSetForSchedule() throws Exception {
        when(resultSet.getString("id")).thenReturn("sched-1");
        when(resultSet.getString("name")).thenReturn("Test Schedule");
        when(resultSet.getString("agent_id")).thenReturn("agent1");
        when(resultSet.getString("tenant_id")).thenReturn("tenant1");
        when(resultSet.getString("trigger_type")).thenReturn("CRON");
        when(resultSet.getString("cron_expression")).thenReturn("0 9 * * MON-FRI");
        when(resultSet.getLong("heartbeat_interval_seconds")).thenReturn(0L);
        when(resultSet.wasNull()).thenReturn(true);
        when(resultSet.getString("conversation_strategy")).thenReturn("new");
        when(resultSet.getDouble("max_cost_per_fire")).thenReturn(0.0);
        when(resultSet.getBoolean("enabled")).thenReturn(true);
        when(resultSet.getString("fire_status")).thenReturn("PENDING");
        when(resultSet.getString("claimed_by")).thenReturn(null);
        when(resultSet.getString("fire_id")).thenReturn(null);
        when(resultSet.getInt("fail_count")).thenReturn(0);

        long nowMs = Instant.now().toEpochMilli();
        // For instantFromEpoch: getLong then wasNull
        when(resultSet.getLong("next_fire")).thenReturn(nowMs);
        when(resultSet.getLong("last_fired")).thenReturn(0L);
        when(resultSet.getLong("claimed_at")).thenReturn(0L);
        when(resultSet.getLong("next_retry_at")).thenReturn(0L);
        when(resultSet.getLong("created_at")).thenReturn(nowMs);
        when(resultSet.getLong("updated_at")).thenReturn(nowMs);
    }

    // ─── a role without DDL rights (schema step refused) ────────

    /**
     * Probes of {@code PostgresSchema.tableHasColumns} answer {@code present};
     * every other statement keeps the shared mocks.
     */
    private PreparedStatement catalogueAnswers(boolean present) throws SQLException {
        ResultSet found = mock(ResultSet.class);
        when(found.next()).thenReturn(present);
        PreparedStatement probe = mock(PreparedStatement.class,
                invocation -> "executeQuery".equals(invocation.getMethod().getName()) ? found : RETURNS_DEFAULTS.answer(invocation));
        when(connection.prepareStatement(argThat(sql -> sql != null && sql.contains("to_regclass")))).thenReturn(probe);
        return probe;
    }

    @Test
    void ensureSchema_ddlRefusedWithTheProvisionedTablesPresent_usesThem() throws Exception {
        when(statement.execute(anyString())).thenThrow(new SQLException("permission denied for schema public"));
        PreparedStatement probe = catalogueAnswers(true);
        when(resultSet.next()).thenReturn(false);

        // the schema step is not fatal: the read runs and finds nothing
        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> sut.readSchedule("missing"));

        // both tables, and the columns added after the first release, were checked
        verify(probe, atLeastOnce()).setString(1, "eddi_schedules");
        verify(probe, atLeastOnce()).setString(1, "eddi_schedule_fire_logs");
        verify(probe, atLeastOnce()).setString(2, "creator_admin");
        verify(probe, atLeastOnce()).setString(2, "user_id");
    }

    @Test
    void ensureSchema_ddlRefusedWithATableMissing_stillFails() throws Exception {
        when(statement.execute(anyString())).thenThrow(new SQLException("permission denied for schema public"));
        catalogueAnswers(false);

        assertThrows(IllegalStateException.class, () -> sut.readSchedule("missing"));
    }
}
