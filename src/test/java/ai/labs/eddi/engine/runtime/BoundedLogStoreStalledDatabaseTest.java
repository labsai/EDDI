/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime;

import ai.labs.eddi.datastore.postgres.PostgresDatabaseLogs;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.model.LogEntry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An erasure while a flush of the log buffer is stuck in PostgreSQL (#1574).
 */
@DisplayName("Log buffer erasure behind a stalled PostgreSQL write")
class BoundedLogStoreStalledDatabaseTest {

    private static final String PSEUDONYM = "gdpr-erased:k1:abc";

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theErasureStepFailsInsteadOfHangingAndARetryIsClean() throws Exception {
        var dataSource = PostgresTestBase.createDataSourceInstance();
        var databaseLogs = new PostgresDatabaseLogs(dataSource);
        InstanceIdProducer instanceId = mock(InstanceIdProducer.class);
        when(instanceId.getInstanceId()).thenReturn("stalled-node");
        BoundedLogStore store = BoundedLogStore.createForTesting(instanceId, databaseLogs, 10, true, 3600, "WARN");
        GdprPseudonymizer pseudonymizer = mock(GdprPseudonymizer.class);
        when(pseudonymizer.pseudonymFor(anyString())).thenReturn(PSEUDONYM);
        var participant = new LogBufferErasureParticipant(store, pseudonymizer);
        databaseLogs.addLogsBatch(List.of(entry("nobody"))); // creates the table

        FutureTask<Void> flush = new FutureTask<>(store::flushToDb, null);
        FutureTask<Integer> erasure = new FutureTask<>(() -> participant.stopInFlightWork("alice"));
        try (Connection blocker = dataSource.get().getConnection()) {
            blocker.setAutoCommit(false);
            try (var statement = blocker.createStatement()) {
                statement.execute("LOCK TABLE database_logs IN ACCESS EXCLUSIVE MODE");
                store.publish(entry("alice"));
                new Thread(flush).start();
                awaitBlockedInsert(blocker);
                store.publish(entry("alice"));

                new Thread(erasure).start();
                var failure = assertThrows(ExecutionException.class, () -> erasure.get(30, TimeUnit.SECONDS));
                assertTrue(failure.getCause() instanceof IllegalStateException, String.valueOf(failure.getCause()));

                // What this node holds is rewritten although the step failed.
                assertEquals(List.of(PSEUDONYM, PSEUDONYM), store.getEntries(null, null, null, 10).stream().map(LogEntry::userId).toList());
            }
            blocker.rollback();
        }
        flush.get(30, TimeUnit.SECONDS);
        store.flushToDb();
        assertEquals(List.of("alice", PSEUDONYM), persistedUsers(dataSource.get().getConnection()),
                "only the batch that was already on its way carries the id, which is why the step failed");

        // The run the failed step asks for.
        assertDoesNotThrow(() -> participant.stopInFlightWork("alice"));
        databaseLogs.pseudonymizeByUserId("alice", PSEUDONYM);
        assertEquals(List.of(PSEUDONYM, PSEUDONYM), persistedUsers(dataSource.get().getConnection()));
    }

    private static void awaitBlockedInsert(Connection connection) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            try (var statement = connection.createStatement();
                    ResultSet waiting = statement.executeQuery("SELECT count(*) FROM pg_locks WHERE NOT granted")) {
                waiting.next();
                if (waiting.getInt(1) > 0) {
                    return;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the flush never reached the locked table");
    }

    private static List<String> persistedUsers(Connection connection) throws Exception {
        List<String> users = new ArrayList<>();
        try (connection;
                var statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT user_id FROM database_logs WHERE instance_id = 'stalled-node' AND user_id <> 'nobody' ORDER BY user_id")) {
            while (rows.next()) {
                users.add(rows.getString(1));
            }
        }
        return users;
    }

    private static LogEntry entry(String user) {
        return new LogEntry(System.currentTimeMillis(), "WARN", "ai.labs.Test", "message", "production", "agent1", 1, "conv1", user,
                "stalled-node");
    }
}
