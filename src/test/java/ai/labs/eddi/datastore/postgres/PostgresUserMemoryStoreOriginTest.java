/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The origin taint of a memory entry on PostgreSQL: the column is added on
 * upgrade, every value write binds its writer's taint, and an untainted
 * reader's recall leaves tainted rows out before the LIMIT.
 */
@DisplayName("PostgresUserMemoryStore — entry origin")
class PostgresUserMemoryStoreOriginTest {

    private Connection connection;
    private Statement statement;
    private PreparedStatement ps;
    private ResultSet rs;
    private PostgresUserMemoryStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        statement = mock(Statement.class);
        ps = mock(PreparedStatement.class);
        rs = mock(ResultSet.class);
        Instance<DataSource> instance = mock(Instance.class);
        when(instance.get()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        store = new PostgresUserMemoryStore(instance);
    }

    private List<String> preparedSql() throws Exception {
        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        return sql.getAllValues().stream().map(q -> q.replaceAll("\\s+", " ")).toList();
    }

    private static UserMemoryEntry entry(Visibility visibility, String origin) {
        return new UserMemoryEntry(null, "user-1", "lang", "de", "fact", visibility, "agent-1", List.of(), "conv-1", false, 0, null, null)
                .withOrigin(origin);
    }

    @Test
    @DisplayName("an existing table gets the origin column on upgrade")
    void upgradeAddsTheColumn() throws Exception {
        store.getVisibleEntries("user-1", "agent-1", List.of(), "most_recent", 5);

        var executed = ArgumentCaptor.forClass(String.class);
        verify(statement, atLeastOnce()).execute(executed.capture());
        assertTrue(executed.getAllValues().stream().anyMatch(s -> s.contains("ADD COLUMN IF NOT EXISTS origin")), executed.getAllValues().toString());
    }

    @Test
    @DisplayName("upsert binds the writer's origin and overwrites the stored one (a document card with none keeps it), for global and per-agent rows")
    void upsertBindsTheOrigin() throws Exception {
        when(rs.next()).thenReturn(true);
        when(rs.getString("id")).thenReturn("row-1");

        store.upsert(entry(Visibility.self, "email"));
        verify(ps).setString(14, "email");

        store.upsert(entry(Visibility.global, null));
        verify(ps).setString(14, null);

        List<String> upserts = preparedSql().stream().filter(q -> q.contains("ON CONFLICT")).toList();
        assertTrue(upserts.size() >= 2, upserts.toString());
        upserts.forEach(q -> assertTrue(q.contains("last_writer_agent_id, origin)") && q.contains("ELSE EXCLUDED.origin END")
                && q.contains("WHEN EXCLUDED.category = 'document'") && q.contains("COALESCE(EXCLUDED.origin, usermemories.origin)"), q));
    }

    @Test
    @DisplayName("insertIfAbsent, the owned upsert and the conditional replace all write the origin")
    void otherValueWritesBindTheOrigin() throws Exception {
        when(rs.next()).thenReturn(true);
        when(rs.getString("id")).thenReturn("row-1");
        when(ps.executeUpdate()).thenReturn(1);

        store.insertIfAbsent(entry(Visibility.self, "email"));
        verify(ps).setString(14, "email");

        store.upsertIfOwnedBy(entry(Visibility.global, "email"), "agent-1");
        verify(ps).setString(13, "email");

        store.replaceIfUnchanged("row-1", entry(Visibility.self, "email"), Instant.EPOCH);
        verify(ps).setString(11, "email");
        assertTrue(preparedSql().stream().anyMatch(q -> q.startsWith("UPDATE usermemories SET") && q.contains("origin = ?")));
    }

    @Test
    @DisplayName("the flat property merge binds the writer's origin")
    void mergePropertiesBindsTheOrigin() throws Exception {
        var properties = new Properties();
        properties.put("lang", "de");

        store.mergeProperties("user-1", properties, "email");

        verify(ps).setString(4, "email");
        assertTrue(preparedSql().stream().anyMatch(q -> q.contains("origin = EXCLUDED.origin")));
    }

    @Test
    @DisplayName("an untainted recall leaves tainted rows out in the query, before the LIMIT; a tainted reader's does not")
    void recallFiltersByOriginInTheQuery() throws Exception {
        store.getVisibleEntries("user-1", "agent-1", List.of("g1"), "most_recent", 5);
        String untainted = preparedSql().stream().filter(q -> q.startsWith("SELECT * FROM usermemories WHERE ((")).findFirst().orElseThrow();
        assertTrue(untainted.contains("AND origin IS NULL ORDER BY"), untainted);

        assertFalse(PostgresUserMemoryStore.withOriginClause("SELECT 1", true).contains("origin"));
        assertTrue(PostgresUserMemoryStore.withOriginClause("SELECT 1", false).endsWith(" AND origin IS NULL"));
    }

    @Test
    @DisplayName("a verifying reader's recall leaves tainted rows out too")
    void verifyingReaderFiltersByOrigin() throws Exception {
        store.getVisibleEntriesForVerifyingReader("user-1", "agent-1", List.of(), "most_recent", 5);
        assertTrue(preparedSql().stream().anyMatch(q -> q.contains("AND origin IS NULL ORDER BY")));
    }

    @Test
    @DisplayName("the stored origin reads back")
    void originReadsBack() throws Exception {
        when(rs.next()).thenReturn(true);
        when(rs.getString("id")).thenReturn("row-1");
        when(rs.getString("visibility")).thenReturn("self");
        when(rs.getString("origin")).thenReturn("email");

        assertTrue(store.findEntryById("row-1").orElseThrow().isTainted());

        when(rs.getString("origin")).thenReturn(null);
        assertNull(store.findEntryById("row-1").orElseThrow().origin());
    }
}
