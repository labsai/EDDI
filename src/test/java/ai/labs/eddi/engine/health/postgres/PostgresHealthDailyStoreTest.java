/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.postgres;

import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("PostgresHealthDailyStore — the day's claim fences replaceDay")
class PostgresHealthDailyStoreTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 10);

    private Connection connection;
    private PreparedStatement hold;
    private ResultSet held;
    private PreparedStatement upsert;
    private PreparedStatement delete;
    private PostgresHealthDailyStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Instance<DataSource> instance = mock(Instance.class);
        when(instance.get()).thenReturn(dataSource);
        connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(mock(Statement.class));
        when(connection.getAutoCommit()).thenReturn(true);
        hold = mock(PreparedStatement.class);
        held = mock(ResultSet.class);
        when(hold.executeQuery()).thenReturn(held);
        upsert = mock(PreparedStatement.class);
        delete = mock(PreparedStatement.class);
        when(connection.prepareStatement(PostgresHealthDailyStore.HOLD_CLAIM)).thenReturn(hold);
        when(connection.prepareStatement(PostgresHealthDailyStore.UPSERT)).thenReturn(upsert);
        when(connection.prepareStatement(startsWith("DELETE FROM health_daily WHERE"))).thenReturn(delete);
        store = new PostgresHealthDailyStore(instance);
    }

    private static HealthTurnAggregate row() {
        return new HealthTurnAggregate("agent", 1, "api", DAY, 3, 1, 1, 0, Map.of(), 0, 0, Map.of(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                List.of(), 4000, 0, 0);
    }

    @Test
    @DisplayName("a claim superseded by a newer one writes nothing and rolls back")
    void superseded() throws Exception {
        when(held.next()).thenReturn(false);

        assertFalse(store.replaceDay("agent", DAY, 4, List.of(row())));

        verify(hold).setLong(3, 4L);
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(connection, never()).prepareStatement(PostgresHealthDailyStore.UPSERT);
        verify(connection, never()).prepareStatement(startsWith("DELETE FROM health_daily WHERE"));
    }

    @Test
    @DisplayName("the latest claim is locked first, then the rows are replaced in the same transaction")
    void latestClaimWrites() throws Exception {
        when(held.next()).thenReturn(true);

        assertTrue(store.replaceDay("agent", DAY, 4, List.of(row())));

        var order = inOrder(connection, hold, upsert, delete);
        order.verify(connection).setAutoCommit(false);
        order.verify(hold).executeQuery();
        order.verify(upsert).executeBatch();
        order.verify(delete).executeUpdate();
        order.verify(connection).commit();
    }

    @Test
    @DisplayName("the claim advances the day's generation atomically and locks the row it checks")
    void sqlShape() {
        assertTrue(
                PostgresHealthDailyStore.CLAIM.contains("ON CONFLICT (agent_id, day) DO UPDATE SET generation = health_daily_fence.generation + 1"));
        assertTrue(PostgresHealthDailyStore.CLAIM.endsWith("RETURNING generation"));
        assertTrue(PostgresHealthDailyStore.HOLD_CLAIM.contains("generation = ?"));
        assertTrue(PostgresHealthDailyStore.HOLD_CLAIM.endsWith("FOR UPDATE"));
        assertEquals(3, PostgresHealthDailyStore.HOLD_CLAIM.chars().filter(c -> c == '?').count());
        assertTrue(PostgresHealthDailyStore.CREATE_FENCE_TABLE.contains("PRIMARY KEY (agent_id, day)"));
    }
}
