/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.postgres;

import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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

        var order = inOrder(connection, hold, held, upsert, delete);
        order.verify(connection).setAutoCommit(false);
        // verify(...) returns null here; the try-with-resources only keeps a
        // resource-leak analyzer from flagging the call
        try (ResultSet verified = order.verify(hold).executeQuery()) {
            assertNull(verified);
        }
        order.verify(held).close();
        order.verify(upsert).executeBatch();
        order.verify(delete).executeUpdate();
        order.verify(connection).commit();
    }

    @Test
    @DisplayName("a day without a claim starts at a random generation, so a claim made after retention cannot reuse an old one")
    void claimSeedsRandomGeneration() throws Exception {
        PreparedStatement claim = mock(PreparedStatement.class);
        ResultSet claimed = mock(ResultSet.class);
        when(connection.prepareStatement(PostgresHealthDailyStore.CLAIM)).thenReturn(claim);
        when(claim.executeQuery()).thenReturn(claimed);
        when(claimed.next()).thenReturn(true);
        when(claimed.getLong(1)).thenReturn(7L);

        assertEquals(7L, store.claimDay("agent", DAY));
        assertEquals(7L, store.claimDay("agent", DAY));

        ArgumentCaptor<Long> seeds = ArgumentCaptor.forClass(Long.class);
        verify(claim, times(2)).setLong(eq(3), seeds.capture());
        for (long seed : seeds.getAllValues()) {
            assertTrue(seed >= 1 && seed < (1L << 62), "seed " + seed);
        }
        assertNotEquals(seeds.getAllValues().get(0), seeds.getAllValues().get(1), "a fresh random seed per claim");
        assertTrue(PostgresHealthDailyStore.CLAIM.contains("VALUES (?, ?, ?)"));
        // the store closes what it opens, on every call
        verify(claimed, times(2)).close();
        verify(claim, times(2)).close();
    }

    @Test
    @DisplayName("retention deletes the claims before the rows, in one transaction, so a replace in flight cannot outlive it")
    void retentionDeletesClaimsFirstInOneTransaction() throws Exception {
        PreparedStatement fences = mock(PreparedStatement.class);
        PreparedStatement rows = mock(PreparedStatement.class);
        when(connection.prepareStatement(PostgresHealthDailyStore.DELETE_FENCES)).thenReturn(fences);
        when(connection.prepareStatement(PostgresHealthDailyStore.DELETE_ROWS)).thenReturn(rows);
        when(rows.executeUpdate()).thenReturn(5);

        assertEquals(5, store.deleteOlderThan(DAY));

        var order = inOrder(connection, fences, rows);
        order.verify(connection).setAutoCommit(false);
        order.verify(fences).executeUpdate();
        order.verify(rows).executeUpdate();
        order.verify(connection).commit();
        order.verify(connection).setAutoCommit(true);
        verify(fences).close();
        verify(rows).close();
    }

    @Test
    @DisplayName("a failed retention rolls back: no claim is gone while its rows stay")
    void retentionRollsBack() throws Exception {
        PreparedStatement fences = mock(PreparedStatement.class);
        PreparedStatement rows = mock(PreparedStatement.class);
        when(connection.prepareStatement(PostgresHealthDailyStore.DELETE_FENCES)).thenReturn(fences);
        when(connection.prepareStatement(PostgresHealthDailyStore.DELETE_ROWS)).thenReturn(rows);
        when(rows.executeUpdate()).thenThrow(new SQLException("boom"));

        assertThrows(HealthStoreException.class, () -> store.deleteOlderThan(DAY));

        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(fences).close();
        verify(rows).close();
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
