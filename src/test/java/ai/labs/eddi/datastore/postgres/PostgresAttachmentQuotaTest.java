/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.attachments.AttachmentLockOrder.Lock;
import ai.labs.eddi.engine.attachments.AttachmentLockOrder.Scope;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import javax.sql.DataSource;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Postgres store's quotas: lock, count and insert in one transaction, so
 * concurrent uploads cannot both pass the check.
 */
class PostgresAttachmentQuotaTest {

    private Connection connection;
    private PreparedStatement preparedStatement;
    private ResultSet resultSet;
    private final List<String> sql = new ArrayList<>();
    private PostgresAttachmentStore sut;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        preparedStatement = mock(PreparedStatement.class);
        resultSet = mock(ResultSet.class);
        Instance<DataSource> instance = mock(Instance.class);
        when(instance.get()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(mock(Statement.class));
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            sql.add(invocation.getArgument(0));
            return preparedStatement;
        });
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        sut = new PostgresAttachmentStore(instance);
        set("maxSizeBytes", 1_000_000L);
    }

    private void set(String field, long value) throws Exception {
        Field f = PostgresAttachmentStore.class.getDeclaredField(field);
        f.setAccessible(true);
        f.setLong(sut, value);
    }

    /** Every usage query answers {count, bytes}. */
    private void givenUsage(long count, long bytes) throws Exception {
        when(resultSet.getLong(1)).thenReturn(count);
        when(resultSet.getLong(2)).thenReturn(bytes);
    }

    @Test
    void withinQuota_locksCountsAndInsertsInOneTransaction() throws Exception {
        set("maxPerConversation", 5L);
        givenUsage(1, 10);

        sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, "u1");

        assertTrue(sql.get(0).contains("pg_advisory_xact_lock"), sql.toString());
        assertTrue(sql.get(1).contains("WHERE conversation_id = ?"), sql.toString());
        assertTrue(sql.get(2).startsWith("INSERT INTO attachments"), sql.toString());
        InOrder order = inOrder(connection);
        order.verify(connection).setAutoCommit(false);
        order.verify(connection).commit();
        order.verify(connection).setAutoCommit(true);
    }

    @Test
    void overQuota_rollsBack_andInsertsNothing() throws Exception {
        set("maxPerConversation", 1L);
        givenUsage(1, 10);

        var refused = assertThrows(AttachmentQuotaExceededException.class,
                () -> sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, null));

        assertEquals(AttachmentQuotaExceededException.SCOPE_CONVERSATION, refused.getScope());
        verify(connection).rollback();
        verify(connection, never()).commit();
        assertTrue(sql.stream().noneMatch(statement -> statement.startsWith("INSERT")), sql.toString());
    }

    @Test
    void userQuota_locksTheUserAfterTheConversation() throws Exception {
        set("maxPerConversation", 50L);
        set("maxTotalBytesPerUser", 100L);
        givenUsage(2, 99);

        var refused = assertThrows(AttachmentQuotaExceededException.class,
                () -> sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, "u1"));

        assertEquals(AttachmentQuotaExceededException.SCOPE_USER, refused.getScope());
        assertTrue(sql.get(0).contains("pg_advisory_xact_lock") && sql.get(1).contains("pg_advisory_xact_lock"), sql.toString());
        InOrder order = inOrder(preparedStatement);
        order.verify(preparedStatement).setString(1, "eddi-attachments-quota:conversation:conv-1");
        order.verify(preparedStatement).setString(1, "eddi-attachments-quota:user:u1");
        assertTrue(sql.stream().anyMatch(statement -> statement.contains("WHERE user_id = ?")), sql.toString());
    }

    @Test
    void noQuota_insertsWithoutATransactionOrLock() throws Exception {
        sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, "u1");

        assertTrue(sql.stream().noneMatch(statement -> statement.contains("pg_advisory")), sql.toString());
        verify(connection, never()).setAutoCommit(false);
        verify(preparedStatement).setString(4, "u1");
    }

    // ------------------------------------------------------------ reservations

    private static final OwnerRef OWNER = new OwnerRef(OwnerScope.CONVERSATION, "conv-1", "u1");

    /** The reservation INSERT returns its expiry. */
    private void givenReservationStamp() throws Exception {
        when(resultSet.getTimestamp(1)).thenReturn(new Timestamp(System.currentTimeMillis() + 60_000));
    }

    private int indexOf(String fragment) {
        for (int i = 0; i < sql.size(); i++) {
            if (sql.get(i).contains(fragment)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    @DisplayName("a refused reservation keeps its expiry sweep: the sweep commits on its own, before the locked transaction")
    void reserve_refused_theSweepIsNotRolledBack() throws Exception {
        set("maxPerConversation", 1L);
        givenUsage(1, 10);

        assertThrows(AttachmentQuotaExceededException.class, () -> sut.reserve(OWNER, "conv-1", "u1", 10, 1, Duration.ofMinutes(5)));

        int sweep = indexOf("expires_at <= statement_timestamp()");
        assertTrue(sweep >= 0 && sweep < indexOf("pg_advisory_xact_lock"), sql.toString());
        InOrder order = inOrder(connection, preparedStatement);
        order.verify(preparedStatement).executeUpdate();
        order.verify(connection).setAutoCommit(false);
        order.verify(connection).rollback();
    }

    @Test
    @DisplayName("the usage counts the reservations live when its statement starts, not when its transaction began")
    void reserve_usageComparesExpiryWithTheStatementsClock() throws Exception {
        set("maxPerConversation", 5L);
        givenUsage(1, 10);
        givenReservationStamp();

        sut.reserve(OWNER, "conv-1", "u1", 10, 1, Duration.ofMinutes(5));

        String usage = sql.get(indexOf("FROM attachment_reservations WHERE conversation_id = ?"));
        assertTrue(usage.contains("expires_at > statement_timestamp()") && !usage.contains("NOW()"), usage);
    }

    @Test
    @DisplayName("a reservation takes the conversation lock even with the quotas off: it orders the reservation against an erasure")
    void reserve_takesTheConversationLockWithTheQuotasOff() throws Exception {
        givenReservationStamp();

        sut.reserve(OWNER, "conv-1", "u1", 10, 1, Duration.ofMinutes(5));

        verify(preparedStatement).setString(1, "eddi-attachments-quota:conversation:conv-1");
    }

    @Test
    @DisplayName("a reservation of no file cannot become a root: no file was admitted against the file limit")
    void convert_aReservationOfNoFileIsRefused() throws Exception {
        when(resultSet.getInt(2)).thenReturn(0);
        when(resultSet.getLong(1)).thenReturn(10L);

        var refused = assertThrows(AttachmentQuotaExceededException.class, () -> sut.convert("r1", "ref-1"));

        assertEquals(AttachmentQuotaExceededException.SCOPE_RESERVATION, refused.getScope());
        assertTrue(sql.stream().noneMatch(statement -> statement.startsWith("DELETE FROM attachment_reservations WHERE id = ?")), sql.toString());
        verify(connection).rollback();
    }

    @Test
    void convert_aReservationOfOneFileConverts() throws Exception {
        when(resultSet.getInt(2)).thenReturn(1);
        when(resultSet.getLong(1)).thenReturn(10L);

        sut.convert("r1", "ref-1");

        assertTrue(indexOf("SELECT bytes, count FROM attachment_reservations") >= 0, sql.toString());
        assertTrue(sql.stream().anyMatch(statement -> statement.startsWith("DELETE FROM attachment_reservations WHERE id = ?")), sql.toString());
        verify(connection).commit();
    }

    @Test
    @DisplayName("an erasure takes the conversation lock before it deletes the reservations: a reserve cannot fall between that and the file delete")
    void deleteByConversation_takesTheConversationLockFirst() throws Exception {
        // the lock's own row, then an empty RETURNING
        when(resultSet.next()).thenReturn(true, false);

        assertEquals(0, sut.deleteByConversation("conv-1"));

        assertTrue(sql.get(0).contains("pg_advisory_xact_lock"), sql.toString());
        assertTrue(sql.get(1).startsWith("DELETE FROM attachment_reservations WHERE conversation_id = ?"), sql.toString());
        assertTrue(indexOf("DELETE FROM attachments WHERE conversation_id = ?") > 1, sql.toString());
        verify(preparedStatement).setString(1, "eddi-attachments-quota:conversation:conv-1");
    }

    @Test
    void theLockKeysAreTheOnesEveryReleaseUses() {
        // An older node serializes on these exact keys; a changed spelling would let
        // it and this one admit the same quota twice.
        assertEquals("eddi-attachments-quota:conversation:c1", PostgresAttachmentStore.lockKey(new Lock(Scope.CONVERSATION, "c1")));
        assertEquals("eddi-attachments-quota:user:u1", PostgresAttachmentStore.lockKey(new Lock(Scope.USER, "u1")));
        assertEquals("eddi-attachments-source:r1", PostgresAttachmentStore.lockKey(new Lock(Scope.SOURCE, "r1")));
    }
}
