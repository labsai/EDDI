/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime;

import ai.labs.eddi.engine.model.LogEntry;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The last log flush can meet a client the container has already closed. That
 * is the instance stopping, not a fault; any other failed insert is.
 */
class DatabaseLogsClosedClientTest {

    @SuppressWarnings("unchecked")
    private List<LogRecord> logsOfAFailedInsert(RuntimeException failure) {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoDatabase database = mock(MongoDatabase.class);
        when(database.getCollection("logs")).thenReturn(collection);
        doThrow(failure).when(collection).insertMany(anyList());
        var databaseLogs = new DatabaseLogs(database);

        List<LogRecord> records = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        // logging.properties turns ai.labs.eddi OFF for plain unit tests: open it.
        Logger julLogger = Logger.getLogger(DatabaseLogs.class.getName());
        Level previous = julLogger.getLevel();
        julLogger.setLevel(Level.ALL);
        julLogger.addHandler(handler);
        try {
            databaseLogs.addLogsBatch(List.of(new LogEntry(0L, "WARN", "logger", "message", null, null, null, null, null, null, null)));
        } finally {
            julLogger.removeHandler(handler);
            julLogger.setLevel(previous);
        }
        assertFalse(records.isEmpty(), "nothing was captured — the logger was not open");
        return records;
    }

    @Test
    @DisplayName("a closed client is not reported above INFO")
    void closedClientIsNotAnError() {
        var records = logsOfAFailedInsert(new IllegalStateException("state should be: open"));

        assertTrue(records.stream().allMatch(r -> r.getLevel().intValue() < Level.WARNING.intValue()));
    }

    @Test
    @DisplayName("any other failed insert stays an ERROR")
    void otherFailuresStayErrors() {
        var records = logsOfAFailedInsert(new RuntimeException("write concern failed"));

        assertTrue(records.stream().anyMatch(r -> r.getLevel().intValue() >= Level.SEVERE.intValue()));
    }
}
