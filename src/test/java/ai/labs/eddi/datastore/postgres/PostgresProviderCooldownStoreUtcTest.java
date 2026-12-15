/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Calendar;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Cooldown times are bound and read as UTC wall clocks, so replicas in
 * different JVM zones agree on the instant.
 */
@DisplayName("PostgresProviderCooldownStore time zone handling")
class PostgresProviderCooldownStoreUtcTest {

    @Test
    @DisplayName("extend binds until and observed_at with a UTC calendar")
    void extendBindsUtc() throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);
        PostgresProviderCooldownStore store = storeOver(statement);

        Instant until = Instant.parse("2026-11-23T10:05:00Z");
        store.extend("gemini:key", until, false);

        verify(statement).setTimestamp(eq(2), eq(Timestamp.from(until)), utcCalendar());
        verify(statement).setTimestamp(eq(4), any(Timestamp.class), utcCalendar());
        verify(statement).setTimestamp(eq(1), any(Timestamp.class), utcCalendar());
    }

    @Test
    @DisplayName("read takes until as a UTC wall clock")
    void readUsesUtc() throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        Instant until = Instant.parse("2026-11-23T10:05:00Z");
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getTimestamp(eq("until"), any(Calendar.class))).thenReturn(Timestamp.from(until));
        PostgresProviderCooldownStore store = storeOver(statement);

        assertEquals(until, store.read("gemini:key").orElseThrow().until());
    }

    private static Calendar utcCalendar() {
        return argThat(calendar -> calendar != null
                && TimeZone.getTimeZone("UTC").equals(calendar.getTimeZone()));
    }

    private static PostgresProviderCooldownStore storeOver(PreparedStatement statement) throws Exception {
        Connection connection = mock(Connection.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(connection.createStatement()).thenReturn(mock(Statement.class));
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        @SuppressWarnings("unchecked")
        Instance<DataSource> instance = mock(Instance.class);
        when(instance.get()).thenReturn(dataSource);
        return new PostgresProviderCooldownStore(instance);
    }
}
