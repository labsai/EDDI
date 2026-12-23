/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.postgresql.PGStatement;
import org.postgresql.core.NativeQuery;
import org.postgresql.core.Parser;

import javax.sql.DataSource;
import java.sql.*;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link PostgresResourceStorage} with mocked JDBC connections.
 */
class PostgresResourceStorageTest {

    private static final String ID1 = "00000000-0000-4000-8000-000000000001";
    private static final String UNKNOWN_ID = "00000000-0000-4000-8000-0000000000ff";
    private static final String ID_A = "00000000-0000-4000-8000-00000000000a";
    private static final String ID_B = "00000000-0000-4000-8000-00000000000b";
    private static final String ID_GONE = "00000000-0000-4000-8000-00000000000c";

    private DataSource dataSource;
    private Connection connection;
    private Statement statement;
    private PreparedStatement preparedStatement;
    private ResultSet resultSet;
    private IJsonSerialization jsonSerialization;
    private PostgresResourceStorage<TestConfig> storage;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        statement = mock(Statement.class);
        preparedStatement = mock(PreparedStatement.class);
        resultSet = mock(ResultSet.class);
        jsonSerialization = mock(IJsonSerialization.class);

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        answerOrgColumnPresent(connection);

        storage = new PostgresResourceStorage<>(dataSource, "test_collection", jsonSerialization, TestConfig.class);
        // The schema checks at construction are not what the tests below count.
        clearInvocations(connection);
    }

    /**
     * Answers the org-column probe of {@code OrgSql.ensureOrgColumn} with
     * "present", as on every database this release has started on once.
     */
    static void answerOrgColumnPresent(Connection conn) throws SQLException {
        PreparedStatement probe = mock(PreparedStatement.class);
        ResultSet present = mock(ResultSet.class);
        when(present.next()).thenReturn(true);
        when(probe.executeQuery()).thenReturn(present);
        when(conn.prepareStatement(contains("pg_attribute"))).thenReturn(probe);
    }

    @Test
    void shouldInitSchemaOnConstruction() throws Exception {
        // The constructor calls initSchema which creates the two tables plus the
        // shared indexes.
        var executed = ArgumentCaptor.forClass(String.class);
        verify(statement, atLeastOnce()).execute(executed.capture());

        List<String> statements = executed.getAllValues();
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE IF NOT EXISTS resources ")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE IF NOT EXISTS resources_history ")));
    }

    @Test
    void shouldPutCollectionNameFirstInThePrimaryKey() throws Exception {
        var executed = ArgumentCaptor.forClass(String.class);
        verify(statement, atLeastOnce()).execute(executed.capture());

        String createResources = executed.getAllValues().stream()
                .filter(s -> s.contains("CREATE TABLE IF NOT EXISTS resources "))
                .findFirst().orElseThrow();

        // Every query filters on collection_name; a btree is only usable from its
        // leading column, so (id, collection_name) meant none of them could use the
        // primary key.
        assertTrue(createResources.contains("PRIMARY KEY (collection_name, id)"), createResources);
    }

    @Test
    void shouldCreateTheIndexesEveryQueryNeeds() throws Exception {
        var executed = ArgumentCaptor.forClass(String.class);
        verify(statement, atLeastOnce()).execute(executed.capture());
        String all = String.join("\n", executed.getAllValues());

        // Migration path for tables created before the primary-key reorder — their
        // PK stays (id, collection_name), so collection_name needs its own index.
        assertTrue(all.contains("idx_resources_collection_name"), all);
        assertTrue(all.contains("idx_resources_history_collection_name"), all);
        // Backs the @? jsonpath lookups used for reverse "who references X" queries.
        assertTrue(all.contains("gin (data jsonb_path_ops)"), all);
        // Idempotent: existing deployments re-run this on every startup.
        assertTrue(all.contains("CREATE INDEX IF NOT EXISTS"), all);
    }

    @Test
    void shouldMaterialiseCallerSuppliedIndexHintsAsExpressionIndexes() throws Exception {
        Statement indexStatement = mock(Statement.class);
        Connection indexConnection = mock(Connection.class);
        DataSource indexDataSource = mock(DataSource.class);
        when(indexDataSource.getConnection()).thenReturn(indexConnection);
        when(indexConnection.createStatement()).thenReturn(indexStatement);
        answerNoSuchIndex(indexConnection);

        new PostgresResourceStorage<>(indexDataSource, "descriptors", jsonSerialization, TestConfig.class, "name", "workflowSteps.config.uri");

        var executed = ArgumentCaptor.forClass(String.class);
        verify(indexStatement, atLeastOnce()).execute(executed.capture());
        String all = String.join("\n", executed.getAllValues());

        // The factory used to accept the hints and drop them on the floor.
        assertTrue(all.contains("idx_resources_fdesc_name"), all);
        // In the order findResources sorts by, so a sorted page is read off the index.
        assertTrue(all.contains("(collection_name, (data ->> 'name') DESC NULLS LAST)"), all);
        // Dotted paths address values inside arrays — a btree expression index
        // cannot represent those, the GIN index serves them instead.
        assertFalse(all.contains("idx_resources_fdesc_workflowsteps"), all);
        assertFalse(all.contains("idx_resources_field_workflowsteps"), all);
    }

    /**
     * PostgreSQL truncates an identifier past 63 bytes SILENTLY. Two long hints
     * sharing a prefix would therefore collapse onto one index name and CREATE
     * INDEX IF NOT EXISTS would no-op for the second — the same silent miss the
     * case handling above prevents, reached by length instead. The digest is also
     * the part the server would cut, so it stops disambiguating exactly when it is
     * needed.
     */
    @Test
    void fieldIndexNamesStayDistinctAndWithinPostgresIdentifierLimit() throws Exception {
        Statement indexStatement = mock(Statement.class);
        Connection indexConnection = mock(Connection.class);
        DataSource indexDataSource = mock(DataSource.class);
        when(indexDataSource.getConnection()).thenReturn(indexConnection);
        when(indexConnection.createStatement()).thenReturn(indexStatement);
        answerNoSuchIndex(indexConnection);

        // identical for the first 50 characters, differing only at the end
        String a = "averyLongCustomerFacingConfigurationFieldNameForA_one";
        String b = "averyLongCustomerFacingConfigurationFieldNameForA_two";

        new PostgresResourceStorage<>(indexDataSource, "descriptors", jsonSerialization, TestConfig.class, a, b);

        var executed = ArgumentCaptor.forClass(String.class);
        verify(indexStatement, atLeastOnce()).execute(executed.capture());

        List<String> indexNames = executed.getAllValues().stream()
                .filter(s -> s.startsWith("CREATE INDEX") && s.contains("idx_resources_fdesc_"))
                .map(s -> s.substring(s.indexOf("idx_resources_fdesc_"), s.indexOf(" ON ")))
                .toList();

        assertEquals(2, indexNames.size(), indexNames.toString());
        assertEquals(2, Set.copyOf(indexNames).size(), "long hints collapsed onto one index name: " + indexNames);
        for (String name : indexNames) {
            assertTrue(name.length() <= 63, "PostgreSQL would truncate and re-collapse this: " + name + " (" + name.length() + ")");
        }
    }

    @Test
    void fieldIndexNamesDistinguishHintsThatDifferOnlyInCase() throws Exception {
        Statement indexStatement = mock(Statement.class);
        Connection indexConnection = mock(Connection.class);
        DataSource indexDataSource = mock(DataSource.class);
        when(indexDataSource.getConnection()).thenReturn(indexConnection);
        when(indexConnection.createStatement()).thenReturn(indexStatement);
        answerNoSuchIndex(indexConnection);

        new PostgresResourceStorage<>(indexDataSource, "descriptors", jsonSerialization, TestConfig.class, "userid", "userId");

        var executed = ArgumentCaptor.forClass(String.class);
        verify(indexStatement, atLeastOnce()).execute(executed.capture());

        // JSON keys are case-sensitive; PostgreSQL index names are not. Naming both
        // idx_resources_field_userid made CREATE INDEX IF NOT EXISTS skip the second
        // one with nothing but a NOTICE, so one of the two expressions was left
        // unindexed while this class believed it was indexed.
        List<String> indexNames = executed.getAllValues().stream()
                .filter(s -> s.startsWith("CREATE INDEX") && s.contains("idx_resources_fdesc_"))
                .map(s -> s.substring(s.indexOf("idx_resources_fdesc_"), s.indexOf(" ON ")))
                .toList();
        assertEquals(2, indexNames.size(), indexNames.toString());
        assertEquals(2, Set.copyOf(indexNames).size(), "both hints collapsed onto one index name: " + indexNames);
        // An all-lower-case hint keeps its historical name, so existing deployments
        // do not grow a duplicate index on upgrade.
        assertTrue(indexNames.contains("idx_resources_fdesc_userid"), indexNames.toString());
    }

    /** The catalogue lookup finds no index of any name. */
    private static void answerNoSuchIndex(Connection conn) throws SQLException {
        PreparedStatement lookup = mock(PreparedStatement.class);
        ResultSet none = mock(ResultSet.class);
        when(conn.prepareStatement(anyString())).thenReturn(lookup);
        when(lookup.executeQuery()).thenReturn(none);
    }

    /**
     * An upgraded database still has the ascending index of earlier releases.
     * Building its replacement with a plain CREATE INDEX at boot took a SHARE lock
     * on the shared resources table — one descriptor per conversation — and stopped
     * every write on every instance for the whole build. The replacement is left to
     * the background, concurrent swap; the legacy index is not touched here.
     */
    @Test
    void legacyFieldIndexIsReplacedInTheBackgroundNotAtBoot() throws Exception {
        Statement indexStatement = mock(Statement.class);
        Connection indexConnection = mock(Connection.class);
        DataSource indexDataSource = mock(DataSource.class);
        when(indexDataSource.getConnection()).thenReturn(indexConnection);
        when(indexConnection.createStatement()).thenReturn(indexStatement);
        PreparedStatement lookup = mock(PreparedStatement.class);
        ResultSet found = mock(ResultSet.class);
        when(indexConnection.prepareStatement(contains("indisvalid"))).thenReturn(lookup);
        answerOrgColumnPresent(indexConnection);
        when(lookup.executeQuery()).thenReturn(found);
        when(found.next()).thenReturn(true);
        when(found.getBoolean(1)).thenReturn(true);

        var built = new PostgresResourceStorage<>(indexDataSource, "descriptors", jsonSerialization, TestConfig.class, "lastModifiedOn");

        verify(indexStatement, never()).execute(contains("idx_resources_fdesc_lastmodifiedon_"));
        verify(indexStatement, never()).execute(contains("DROP INDEX"));
        var pending = built.fieldIndexSwaps().pending();
        assertEquals(1, pending.size(), pending.toString());
        assertTrue(pending.get(0).name().startsWith("idx_resources_fdesc_lastmodifiedon_"), pending.toString());
        assertTrue(pending.get(0).legacyName().startsWith("idx_resources_field_lastmodifiedon_"), pending.toString());
        assertTrue(pending.get(0).target().endsWith("DESC NULLS LAST)"), pending.toString());
    }

    @Test
    void freshDatabaseBuildsTheFieldIndexAtBootAndSchedulesNoSwap() throws Exception {
        Statement indexStatement = mock(Statement.class);
        Connection indexConnection = mock(Connection.class);
        DataSource indexDataSource = mock(DataSource.class);
        when(indexDataSource.getConnection()).thenReturn(indexConnection);
        when(indexConnection.createStatement()).thenReturn(indexStatement);
        answerNoSuchIndex(indexConnection);

        var built = new PostgresResourceStorage<>(indexDataSource, "descriptors", jsonSerialization, TestConfig.class, "name");

        verify(indexStatement).execute(contains("CREATE INDEX IF NOT EXISTS idx_resources_fdesc_name ON"));
        verify(indexStatement, never()).execute(contains("DROP INDEX"));
        assertNull(built.fieldIndexSwaps());
    }

    @Test
    void shouldNotFailStartupWhenIndexCreationIsRejected() throws Exception {
        Statement indexStatement = mock(Statement.class);
        Connection indexConnection = mock(Connection.class);
        DataSource indexDataSource = mock(DataSource.class);
        when(indexDataSource.getConnection()).thenReturn(indexConnection);
        when(indexConnection.createStatement()).thenReturn(indexStatement);
        answerNoSuchIndex(indexConnection);
        // Tables must still be created; only the index statements fail.
        doThrow(new SQLException("permission denied")).when(indexStatement).execute(contains("CREATE INDEX"));

        assertDoesNotThrow(() -> new PostgresResourceStorage<>(indexDataSource, "descriptors", jsonSerialization, TestConfig.class, "name"));
    }

    // ─── dotted JSON paths ─────────────────────────────────────

    @Test
    void containmentJsonPath_traversesDottedPathsIntoArrays() {
        // `data->'workflowSteps.config.uri'` looked up a LITERAL top-level key
        // spelled with dots, which never exists — the query returned nothing,
        // forever, while MongoDB traversed the same path correctly.
        assertEquals("$.\"workflowSteps\"[*].\"config\"[*].\"uri\"[*] ? (@ == \"eddi://x?version=1\")",
                PostgresResourceStorage.toContainmentJsonPath("workflowSteps.config.uri", "eddi://x?version=1"));
    }

    @Test
    void containmentJsonPath_handlesSingleSegmentArrayFields() {
        assertEquals("$.\"workflows\"[*] ? (@ == \"eddi://wf?version=2\")",
                PostgresResourceStorage.toContainmentJsonPath("workflows", "eddi://wf?version=2"));
    }

    @Test
    void containmentJsonPath_escapesTheValueSoItCannotBreakOutOfTheLiteral() {
        String path = PostgresResourceStorage.toContainmentJsonPath("field", "a\"b\\c\nd");

        assertEquals("$.\"field\"[*] ? (@ == \"a\\\"b\\\\c\\nd\")", path);
    }

    @Test
    void containmentJsonPathAny_orsEveryValueInOneEscapedFilter() {
        // One @? expression per query, so the same jsonb_path_ops GIN index serves it.
        assertEquals("$.\"workflows\"[*] ? (@ == \"eddi://wf?version=1\" || @ == \"a\\\"b\")",
                PostgresResourceStorage.toContainmentJsonPathAny("workflows", List.of("eddi://wf?version=1", "a\"b")));
    }

    @Test
    void findResourceIdsContaining_bindsTheJsonPathAsAParameter() throws Exception {
        when(resultSet.next()).thenReturn(false);

        storage.findResourceIdsContaining("workflowSteps.config.uri", "eddi://out?version=1");

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        // The path (and the value inside it) must never be concatenated into SQL.
        assertFalse(sql.getValue().contains("workflowSteps"), sql.getValue());
        verify(preparedStatement).setString(2, PostgresResourceStorage.toContainmentJsonPath("workflowSteps.config.uri", "eddi://out?version=1"));
    }

    /**
     * Hand the statement to pgjdbc's own parser — the code that actually decides
     * what a {@code ?} means — and report what the driver would send to the server.
     * <p>
     * Every JDBC object in this class is a Mockito mock, so
     * {@code ps.setString(2, ...)} on a mock can never notice that the statement
     * declares three placeholders. This is the only way to catch that without a
     * live server.
     */
    private static NativeQuery asDriverWouldSend(String sql) throws SQLException {
        try {
            return Parser.parseJdbcSql(sql, true, true, true, false, true).getFirst();
        } catch (LinkageError e) {
            // org.postgresql.core.Parser is driver-internal and can move between
            // versions. If it does, say so plainly rather than surfacing an opaque
            // NoClassDefFoundError: the SQL is probably still fine and this helper
            // needs updating. The literal-escape assertions below do not depend on
            // it and keep pinning the intent in the meantime.
            throw new AssertionError("pgjdbc internals moved (" + e + "); update asDriverWouldSend for the current driver", e);
        }
    }

    @Test
    void findResourceIdsContaining_jsonpathOperatorIsNotSwallowedAsABindPlaceholder() throws Exception {
        when(resultSet.next()).thenReturn(false);

        storage.findResourceIdsContaining("workflowSteps.config.uri", "eddi://out?version=1");

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());

        // `@` is not special to pgjdbc, so a literally spelled `data @? ?::jsonpath`
        // leaves a bare `?` that the driver turns into a THIRD placeholder while
        // only two values are ever bound — the query then fails at execution time
        // on a real server instead of merely returning nothing. `@??` is pgjdbc's
        // escape for a literal question mark.
        // Stable half: the escape must be present in the SQL we emit. This holds
        // regardless of driver version.
        assertTrue(sql.getValue().contains("data @?? ?::jsonpath"), sql.getValue());

        // Authoritative half: what pgjdbc ACTUALLY does with it. Asserting a
        // hand-rolled placeholder count here would only re-state our assumption about
        // the driver — and that assumption being wrong is what caused this defect.
        NativeQuery sent = asDriverWouldSend(sql.getValue());
        assertEquals(2, sent.bindPositions.length, "placeholders the driver found in: " + sent.nativeSql);
        assertTrue(sent.nativeSql.contains("data @? $2::jsonpath"), sent.nativeSql);
    }

    @Test
    void findHistoryResourceIdsContaining_jsonpathOperatorIsNotSwallowedAsABindPlaceholder() throws Exception {
        when(resultSet.next()).thenReturn(false);

        storage.findHistoryResourceIdsContaining("workflows", "eddi://wf?version=1");

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());

        assertTrue(sql.getValue().contains("data @?? ?::jsonpath"), sql.getValue());

        NativeQuery sent = asDriverWouldSend(sql.getValue());
        assertEquals(2, sent.bindPositions.length, "placeholders the driver found in: " + sent.nativeSql);
        assertTrue(sent.nativeSql.contains("resources_history"), sent.nativeSql);
        assertTrue(sent.nativeSql.contains("data @? $2::jsonpath"), sent.nativeSql);
    }

    @Test
    void findResourceIdsContaining_theBoundJsonPathIsNeverRescannedForPlaceholders() throws Exception {
        when(resultSet.next()).thenReturn(false);

        // The generated jsonpath itself contains `?` (the filter operator) and the
        // value may too (`?version=1`). Those live in a bind VALUE, never in SQL,
        // so they must not shift the placeholder count.
        storage.findResourceIdsContaining("workflows", "eddi://wf?version=1");

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertEquals(2, asDriverWouldSend(sql.getValue()).bindPositions.length);
        verify(preparedStatement).setString(2, PostgresResourceStorage.toContainmentJsonPath("workflows", "eddi://wf?version=1"));
    }

    @Test
    void findResources_exactFilterIsAnEqualityNotARegex() throws Exception {
        when(resultSet.next()).thenReturn(false);

        storage.findResources(new IResourceFilter.QueryFilters[]{
                new IResourceFilter.QueryFilters(List.of(IResourceFilter.QueryFilter.exact("originId", "name")))}, null, 0, 10);

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("data ->> 'originId' = ?"), sql.getValue());
        assertFalse(sql.getValue().contains(" ~ "), sql.getValue());
        verify(preparedStatement).setString(2, "name");
    }

    @Test
    void findResources_traversesDottedFilterAndSortPaths() throws Exception {
        when(resultSet.next()).thenReturn(false);

        var filter = new IResourceFilter.QueryFilter("meta.owner", "someone");
        var queryFilters = new IResourceFilter.QueryFilters(List.of(filter));

        storage.findResources(new IResourceFilter.QueryFilters[]{queryFilters}, "meta.updatedAt", 0, 10);

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("data -> 'meta' ->> 'owner'"), sql.getValue());
        assertTrue(sql.getValue().contains("ORDER BY data -> 'meta' ->> 'updatedAt' DESC NULLS LAST"), sql.getValue());
        // a unique tiebreaker, so OFFSET paging over equal sort values is stable
        assertTrue(sql.getValue().contains("DESC NULLS LAST, id DESC"), sql.getValue());
    }

    // ─── batch read ────────────────────────────────────────────

    @Test
    void readMany_readsThePageInOneStatementAndKeepsRequestOrder() throws Exception {
        when(resultSet.next()).thenReturn(true, true, false);
        // Deliberately returned in the opposite order to the request.
        when(resultSet.getString("id")).thenReturn(ID_A, ID_B);
        when(resultSet.getInt("version")).thenReturn(1, 1);
        when(resultSet.getString("data")).thenReturn("{}", "{}");

        var results = storage.readMany(List.of(resourceId(ID_B, 1), resourceId(ID_A, 1)));

        assertEquals(List.of(ID_B, ID_A), results.stream().map(IResourceStorage.IResource::getId).toList());
        verify(connection, times(1)).prepareStatement(anyString());
    }

    @Test
    void readMany_emptyInputIssuesNoQuery() throws Exception {
        assertTrue(storage.readMany(List.of()).isEmpty());
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void readMany_skipsIdsThatNoLongerExist() throws Exception {
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("id")).thenReturn(ID_A);
        when(resultSet.getInt("version")).thenReturn(1);
        when(resultSet.getString("data")).thenReturn("{}");

        var results = storage.readMany(List.of(resourceId(ID_A, 1), resourceId(ID_GONE, 1)));

        assertEquals(1, results.size());
        assertEquals(ID_A, results.getFirst().getId());
    }

    // ─── id contract: an id that cannot be a UUID names nothing ──────────

    /**
     * Ids reach the store from URL path segments and archives. One that is not a
     * UUID used to be bound into {@code ?::uuid}, PostgreSQL raised 22P02, and the
     * REST layer answered 500 where MongoDB answers 404. Each case here must answer
     * "not found" without ever reaching the database.
     */
    @ParameterizedTest
    @ValueSource(strings = {"000000000000000000000000", "------------------", "xyz", "",
            "00000000000040008000000000000001", "{00000000-0000-4000-8000-000000000001}"})
    void malformedIdIsNotFoundWithoutTouchingTheDatabase(String id) throws Exception {
        clearInvocations(dataSource, connection);

        assertNull(storage.read(id, 1));
        assertNull(storage.readHistory(id, 1));
        assertNull(storage.readHistoryLatest(id));
        assertEquals(-1, storage.getCurrentVersion(id));
        assertTrue(storage.readMany(List.of(resourceId(id, 1))).isEmpty());
        storage.remove(id);
        storage.removeAllPermanently(id);

        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void nullIdIsNotFound() throws Exception {
        clearInvocations(dataSource, connection);

        assertNull(storage.read(null, 1));
        assertEquals(-1, storage.getCurrentVersion(null));

        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void readMany_malformedIdDoesNotCostTheOthersTheirAnswer() throws Exception {
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("id")).thenReturn(ID_A);
        when(resultSet.getInt("version")).thenReturn(1);
        when(resultSet.getString("data")).thenReturn("{}");

        var results = storage.readMany(List.of(resourceId("xyz", 1), resourceId(ID_A, 1)));

        assertEquals(List.of(ID_A), results.stream().map(IResourceStorage.IResource::getId).toList());
        verify(preparedStatement).setString(2, ID_A);
        verify(preparedStatement, never()).setString(anyInt(), eq("xyz"));
    }

    @Test
    void canonicalUuidInUpperCaseIsStillLookedUp() throws Exception {
        when(resultSet.next()).thenReturn(false);

        assertNull(storage.read(ID1.toUpperCase(Locale.ROOT), 1));

        verify(connection).prepareStatement(contains("WHERE id = ?::uuid"));
    }

    private static IResourceStore.IResourceId resourceId(String id, int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    // ─── atomic history + current writes ───────────────────────

    @Test
    void storeHistoryAndUpdate_commitsBothWritesInOneTransaction() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");
        var resource = storage.newResource("11111111-1111-1111-1111-111111111111", 2, config);
        var history = storage.newHistoryResourceFor(resource, false);
        when(preparedStatement.executeUpdate()).thenReturn(1);

        storage.storeHistoryAndUpdate(history, resource, 1);

        InOrder inOrder = inOrder(connection);
        inOrder.verify(connection).setAutoCommit(false);
        inOrder.verify(connection).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void storeHistoryAndUpdate_rollsBackAndReportsAConcurrentEdit() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");
        var resource = storage.newResource("11111111-1111-1111-1111-111111111111", 2, config);
        var history = storage.newHistoryResourceFor(resource, false);
        // history insert succeeds, the version-checked update matches nothing
        when(preparedStatement.executeUpdate()).thenReturn(1, 0);

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> storage.storeHistoryAndUpdate(history, resource, 1));

        // The archived row must not survive an update that never happened.
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void storeHistoryAndRemove_commitsBothWritesInOneTransaction() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");
        var resource = storage.newResource("11111111-1111-1111-1111-111111111111", 1, config);
        var history = storage.newHistoryResourceFor(resource, true);
        PreparedStatement deleteStatement = mock(PreparedStatement.class);
        PreparedStatement tombstoneStatement = mock(PreparedStatement.class);
        when(deleteStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString(1)).thenReturn("{\"name\":\"rewritten since it was read\"}");
        when(tombstoneStatement.executeUpdate()).thenReturn(1);
        // the delete is version-checked; the tombstone is the upsert that sets deleted
        when(connection.prepareStatement(
                argThat((String sql) -> sql != null && sql.startsWith("DELETE FROM resources ") && sql.contains("AND version = ?"))))
                .thenReturn(deleteStatement);
        when(connection.prepareStatement(argThat((String sql) -> sql != null && sql.contains("deleted = TRUE"))))
                .thenReturn(tombstoneStatement);

        storage.storeHistoryAndRemove(history, "11111111-1111-1111-1111-111111111111", 1);

        InOrder inOrder = inOrder(connection);
        inOrder.verify(connection).setAutoCommit(false);
        inOrder.verify(connection).commit();
        verify(connection, never()).rollback();
        // The delete comes first: it takes the row lock and decides whether there is
        // anything to tombstone (see storeHistoryAndRemove_writesNoTombstone...).
        // Each statement is its own mock, so each one's close is verified.
        InOrder statements = inOrder(deleteStatement, tombstoneStatement);
        statements.verify(deleteStatement).executeQuery();
        // The tombstone must set the flag even over a row an update already archived,
        // and hold what the delete removed rather than what its caller had read.
        statements.verify(tombstoneStatement).setString(4, "{\"name\":\"rewritten since it was read\"}");
        statements.verify(tombstoneStatement).executeUpdate();
        verify(deleteStatement).close();
        verify(tombstoneStatement).close();
    }

    @Test
    void storeHistoryAndRemove_refusesAndRollsBackWhenAnUpdateMovedTheResourceOn() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");
        var resource = storage.newResource("11111111-1111-1111-1111-111111111111", 1, config);
        var history = storage.newHistoryResourceFor(resource, true);
        // the version-checked delete matches nothing and the live row is still there
        // (at v2)
        when(resultSet.next()).thenReturn(false, true);

        assertThrows(IResourceStore.ResourceModifiedException.class,
                () -> storage.storeHistoryAndRemove(history, "11111111-1111-1111-1111-111111111111", 1));

        // v1 stays ordinary history of a live resource: no tombstone is ever written.
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(connection, never()).prepareStatement(argThat((String sql) -> sql.contains("deleted = TRUE")));
    }

    @Test
    void storeHistoryAndRemove_ofAResourceAConcurrentDeleteAlreadyRemovedIsNotAnError() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");
        var resource = storage.newResource("11111111-1111-1111-1111-111111111111", 1, config);
        var history = storage.newHistoryResourceFor(resource, true);
        when(preparedStatement.executeUpdate()).thenReturn(0);
        when(resultSet.next()).thenReturn(false);

        storage.storeHistoryAndRemove(history, "11111111-1111-1111-1111-111111111111", 1);

        verify(connection).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void storeHistoryAndRemove_writesNoTombstoneWhenThereWasNothingLeftToRemove() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");
        var resource = storage.newResource("11111111-1111-1111-1111-111111111111", 1, config);
        var history = storage.newHistoryResourceFor(resource, true);
        // a permanent removal erased the resource between the caller's read and this
        // call: the delete matches nothing and no live row remains
        when(preparedStatement.executeUpdate()).thenReturn(0);
        when(resultSet.next()).thenReturn(false);

        storage.storeHistoryAndRemove(history, "11111111-1111-1111-1111-111111111111", 1);

        // A tombstone here would put the erased resource's data back into the history.
        verify(connection, never()).prepareStatement(argThat((String sql) -> sql.contains("deleted = TRUE")));
    }

    @Test
    void replaceHistory_rewritesTheRowAndReportsWhetherOneExisted() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");
        var history = storage.newHistoryResourceFor(storage.newResource("11111111-1111-1111-1111-111111111111", 1, config), false);
        when(preparedStatement.executeUpdate()).thenReturn(1, 0);

        assertTrue(storage.replaceHistory(history));
        assertFalse(storage.replaceHistory(history));
        verify(connection, times(2)).prepareStatement(argThat((String sql) -> sql.startsWith("UPDATE resources_history SET data")));
    }

    @Test
    void storeHistoryAndRemove_rollsBackWhenTheRemovalFails() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");
        var resource = storage.newResource("11111111-1111-1111-1111-111111111111", 1, config);
        var history = storage.newHistoryResourceFor(resource, true);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString(1)).thenReturn("{\"name\":\"value1\"}");
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("connection lost"));

        assertThrows(RuntimeException.class, () -> storage.storeHistoryAndRemove(history, "11111111-1111-1111-1111-111111111111", 1));

        // The delete went through but the tombstone failed: otherwise the resource is
        // gone without the archived copy that makes it a deletion.
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void shouldCreateNewResourceWithUUID() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");

        IResourceStorage.IResource<TestConfig> resource = storage.newResource(config);

        assertNotNull(resource);
        assertNotNull(resource.getId());
        assertEquals(1, resource.getVersion());
    }

    @Test
    void shouldCreateResourceWithSpecificIdAndVersion() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");

        IResourceStorage.IResource<TestConfig> resource = storage.newResource("custom-id", 3, config);

        assertEquals("custom-id", resource.getId());
        assertEquals(3, resource.getVersion());
    }

    @Test
    void shouldStoreResource() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");

        IResourceStorage.IResource<TestConfig> resource = storage.newResource(config);

        // Reset interaction count from constructor
        reset(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

        storage.store(resource);

        verify(preparedStatement).setString(1, resource.getId());
        verify(preparedStatement).setString(2, "test_collection");
        verify(preparedStatement).setInt(3, 1);
        verify(preparedStatement).setString(4, "{\"name\":\"value1\"}");
        verify(preparedStatement).executeUpdate();
    }

    @Test
    void shouldReadResource() throws Exception {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn(ID1);
        when(resultSet.getInt("version")).thenReturn(1);
        when(resultSet.getString("data")).thenReturn("{\"name\":\"val\"}");

        IResourceStorage.IResource<TestConfig> resource = storage.read(ID1, 1);

        assertNotNull(resource);
        assertEquals(ID1, resource.getId());
        assertEquals(1, resource.getVersion());

        verify(preparedStatement).setString(1, ID1);
        verify(preparedStatement).setString(2, "test_collection");
        verify(preparedStatement).setInt(3, 1);
    }

    @Test
    void shouldReturnNullWhenResourceNotFound() throws Exception {
        when(resultSet.next()).thenReturn(false);

        IResourceStorage.IResource<TestConfig> resource = storage.read(UNKNOWN_ID, 1);

        assertNull(resource);
    }

    @Test
    void shouldRemoveResource() throws Exception {
        reset(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

        storage.remove(ID1);

        verify(preparedStatement).setString(1, ID1);
        verify(preparedStatement).setString(2, "test_collection");
        verify(preparedStatement).executeUpdate();
    }

    @Test
    void shouldRemoveAllPermanently() throws Exception {
        reset(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

        storage.removeAllPermanently(ID1);

        // Two DELETE statements (current + history)
        verify(preparedStatement, times(2)).setString(1, ID1);
        verify(preparedStatement, times(2)).setString(2, "test_collection");
        verify(preparedStatement, times(2)).executeUpdate();
        verify(connection).commit();
    }

    @Test
    void shouldReadHistory() throws Exception {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn(ID1);
        when(resultSet.getInt("version")).thenReturn(1);
        when(resultSet.getString("data")).thenReturn("{\"name\":\"old\"}");
        when(resultSet.getBoolean("deleted")).thenReturn(false);

        IResourceStorage.IHistoryResource<TestConfig> history = storage.readHistory(ID1, 1);

        assertNotNull(history);
        assertEquals(ID1, history.getId());
        assertEquals(1, history.getVersion());
        assertFalse(history.isDeleted());
    }

    @Test
    void shouldReturnNullWhenHistoryNotFound() throws Exception {
        when(resultSet.next()).thenReturn(false);

        IResourceStorage.IHistoryResource<TestConfig> history = storage.readHistory(ID1, 99);

        assertNull(history);
    }

    @Test
    void shouldStoreHistoryWithDeletedFlag() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"value1\"}");

        IResourceStorage.IResource<TestConfig> resource = storage.newResource(ID1, 1, config);
        IResourceStorage.IHistoryResource<TestConfig> history = storage.newHistoryResourceFor(resource, true);

        assertTrue(history.isDeleted());
        assertEquals(ID1, history.getId());
        assertEquals(1, history.getVersion());
    }

    @Test
    void shouldGetCurrentVersion() throws Exception {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getInt("version")).thenReturn(5);

        Integer version = storage.getCurrentVersion(ID1);

        assertEquals(5, version);
    }

    @Test
    void shouldReturnMinusOneForNonExistentVersion() throws Exception {
        when(resultSet.next()).thenReturn(false);

        Integer version = storage.getCurrentVersion(UNKNOWN_ID);

        assertEquals(-1, version);
    }

    @Test
    void shouldDeserializeResourceData() throws Exception {
        TestConfig expected = new TestConfig("deserialized");
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn(ID1);
        when(resultSet.getInt("version")).thenReturn(1);
        when(resultSet.getString("data")).thenReturn("{\"name\":\"deserialized\"}");
        when(jsonSerialization.deserialize("{\"name\":\"deserialized\"}", TestConfig.class)).thenReturn(expected);

        IResourceStorage.IResource<TestConfig> resource = storage.read(ID1, 1);
        TestConfig data = resource.getData();

        assertEquals(expected, data);
    }

    // ─── createNew ────────────────────────────────────────────────

    @Test
    void shouldCreateNewResource() throws Exception {
        TestConfig config = new TestConfig("val");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"val\"}");

        IResourceStorage.IResource<TestConfig> resource = storage.newResource("new-id", 1, config);

        reset(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

        storage.createNew(resource);

        verify(preparedStatement).setString(1, "new-id");
        verify(preparedStatement).setString(2, "test_collection");
        verify(preparedStatement).setInt(3, 1);
        verify(preparedStatement).setString(4, "{\"name\":\"val\"}");
        verify(preparedStatement).executeUpdate();
    }

    @Test
    void createNew_sqlException_throwsRuntimeException() throws Exception {
        TestConfig config = new TestConfig("val");
        when(jsonSerialization.serialize(config)).thenReturn("{}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(ID1, 1, config);

        reset(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("Duplicate"));

        assertThrows(RuntimeException.class, () -> storage.createNew(resource));
    }

    // ─── storeHistory ──────────────────────────────────────────

    @Test
    void shouldStoreHistory() throws Exception {
        TestConfig config = new TestConfig("val");
        when(jsonSerialization.serialize(config)).thenReturn("{\"name\":\"val\"}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(ID1, 2, config);
        IResourceStorage.IHistoryResource<TestConfig> history = storage.newHistoryResourceFor(resource, false);

        reset(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

        storage.store(history);

        verify(preparedStatement).setString(1, ID1);
        verify(preparedStatement).setString(2, "test_collection");
        verify(preparedStatement).setInt(3, 2);
        verify(preparedStatement).setString(4, "{\"name\":\"val\"}");
        verify(preparedStatement).setBoolean(5, false);
        verify(preparedStatement).executeUpdate();
    }

    @Test
    void storeHistory_sqlException_throwsRuntimeException() throws Exception {
        TestConfig config = new TestConfig("v");
        when(jsonSerialization.serialize(config)).thenReturn("{}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(ID1, 1, config);
        IResourceStorage.IHistoryResource<TestConfig> history = storage.newHistoryResourceFor(resource, true);

        reset(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        assertThrows(RuntimeException.class, () -> storage.store(history));
    }

    // ─── readHistoryLatest ─────────────────────────────────────

    @Test
    void shouldReadHistoryLatest() throws Exception {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn(ID1);
        when(resultSet.getInt("version")).thenReturn(3);
        when(resultSet.getString("data")).thenReturn("{\"name\":\"latest\"}");
        when(resultSet.getBoolean("deleted")).thenReturn(true);

        IResourceStorage.IHistoryResource<TestConfig> latest = storage.readHistoryLatest(ID1);

        assertNotNull(latest);
        assertEquals(ID1, latest.getId());
        assertEquals(3, latest.getVersion());
        assertTrue(latest.isDeleted());
    }

    @Test
    void readHistoryLatest_notFound_returnsNull() throws Exception {
        when(resultSet.next()).thenReturn(false);

        IResourceStorage.IHistoryResource<TestConfig> latest = storage.readHistoryLatest(UNKNOWN_ID);

        assertNull(latest);
    }

    @Test
    void readHistoryLatest_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        assertThrows(RuntimeException.class, () -> storage.readHistoryLatest(ID1));
    }

    // ─── getCurrentVersion UUID error handling ─────────────────

    @Test
    void getCurrentVersion_serverRefusesTheIdsSyntax_returnsMinusOne() throws Exception {
        // Recognised by SQLSTATE 22P02 — the message is localised (lc_messages), so
        // it carries no English text here on purpose.
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("ungültige Eingabesyntax für Typ uuid", "22P02"));

        Integer version = storage.getCurrentVersion(ID1);

        assertEquals(-1, version);
    }

    @Test
    void getCurrentVersion_englishMessageWithOtherSqlState_isNotMistakenForABadId() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("invalid input syntax for type uuid", "08006"));

        assertThrows(RuntimeException.class, () -> storage.getCurrentVersion(ID1));
    }

    @Test
    void getCurrentVersion_otherSqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("Other error"));

        assertThrows(RuntimeException.class, () -> storage.getCurrentVersion(ID1));
    }

    @Test
    void getCurrentVersion_nullMessage_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException((String) null));

        assertThrows(RuntimeException.class, () -> storage.getCurrentVersion(ID1));
    }

    // ─── findResourceIdsContaining ─────────────────────────────

    @Test
    void findResourceIdsContaining_returnsResults() throws Exception {
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("id")).thenReturn(ID1);
        when(resultSet.getInt("version")).thenReturn(1);

        var results = storage.findResourceIdsContaining("actions", "my_action");

        assertEquals(1, results.size());
        assertEquals(ID1, results.getFirst().getId());
        assertEquals(1, results.getFirst().getVersion());
    }

    @Test
    void findResourceIdsContaining_emptyResult() throws Exception {
        when(resultSet.next()).thenReturn(false);

        var results = storage.findResourceIdsContaining("actions", "missing_action");

        assertTrue(results.isEmpty());
    }

    @Test
    void findResourceIdsContaining_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        assertThrows(RuntimeException.class,
                () -> storage.findResourceIdsContaining("actions", "val"));
    }

    // ─── findHistoryResourceIdsContaining ──────────────────────

    @Test
    void findHistoryResourceIdsContaining_returnsResults() throws Exception {
        when(resultSet.next()).thenReturn(true, true, false);
        when(resultSet.getString("id")).thenReturn("h1", "h2");
        when(resultSet.getInt("version")).thenReturn(1, 2);

        var results = storage.findHistoryResourceIdsContaining("field", "value");

        assertEquals(2, results.size());
    }

    @Test
    void findHistoryResourceIdsContaining_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        assertThrows(RuntimeException.class,
                () -> storage.findHistoryResourceIdsContaining("field", "val"));
    }

    // ─── findResources with filter types ───────────────────────

    @Test
    void findResources_withStringFilter() throws Exception {
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("id")).thenReturn(ID1);
        when(resultSet.getInt("version")).thenReturn(1);

        var filter = new IResourceFilter.QueryFilter("name", "test.*");
        var queryFilters = new IResourceFilter.QueryFilters(
                List.of(filter));

        var results = storage.findResources(
                new IResourceFilter.QueryFilters[]{queryFilters},
                "name", 0, 10);

        assertEquals(1, results.size());
    }

    @Test
    void findResources_zeroLimit_meansUnlimitedUpToCeiling() throws Exception {
        when(resultSet.next()).thenReturn(false);

        var filter = new IResourceFilter.QueryFilter("name", "test.*");
        var queryFilters = new IResourceFilter.QueryFilters(
                List.of(filter));

        storage.findResources(
                new IResourceFilter.QueryFilters[]{queryFilters},
                "name", 0, 0);

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        // limit 0 is the "no caller limit" sentinel — it must not become LIMIT 20
        assertTrue(sql.getValue().contains("LIMIT " + IResourceStorage.MAX_RESULT_LIMIT),
                "expected the safety ceiling in: " + sql.getValue());
    }

    @Test
    void findResources_oversizedLimit_clampedToCeiling() throws Exception {
        when(resultSet.next()).thenReturn(false);

        var filter = new IResourceFilter.QueryFilter("name", "test.*");
        var queryFilters = new IResourceFilter.QueryFilters(
                List.of(filter));

        storage.findResources(
                new IResourceFilter.QueryFilters[]{queryFilters},
                "name", 0, IResourceStorage.MAX_RESULT_LIMIT * 2);

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("LIMIT " + IResourceStorage.MAX_RESULT_LIMIT),
                "expected the safety ceiling in: " + sql.getValue());
    }

    @Test
    void findResources_withBooleanFilter() throws Exception {
        when(resultSet.next()).thenReturn(false);

        var filter = new IResourceFilter.QueryFilter("enabled", true);
        var queryFilters = new IResourceFilter.QueryFilters(
                List.of(filter));

        var results = storage.findResources(
                new IResourceFilter.QueryFilters[]{queryFilters},
                null, 0, 5);

        assertTrue(results.isEmpty());
    }

    @Test
    void findResources_withOtherFilter() throws Exception {
        when(resultSet.next()).thenReturn(false);

        // Integer filter — goes through the else branch (toString)
        var filter = new IResourceFilter.QueryFilter("count", 42);
        var queryFilters = new IResourceFilter.QueryFilters(
                List.of(filter));

        var results = storage.findResources(
                new IResourceFilter.QueryFilters[]{queryFilters},
                null, 0, 0); // limit < 1 should default to 20

        assertTrue(results.isEmpty());
    }

    @Test
    void findResources_withOrConnector() throws Exception {
        when(resultSet.next()).thenReturn(false);

        var filter1 = new IResourceFilter.QueryFilter("name", "a");
        var filter2 = new IResourceFilter.QueryFilter("name", "b");
        var queryFilters = new IResourceFilter.QueryFilters(
                IResourceFilter.QueryFilters.ConnectingType.OR,
                List.of(filter1, filter2));

        var results = storage.findResources(
                new IResourceFilter.QueryFilters[]{queryFilters},
                "name", 5, 10);

        assertTrue(results.isEmpty());
    }

    @Test
    void findResources_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        var queryFilters = new IResourceFilter.QueryFilters(List.of());

        assertThrows(RuntimeException.class,
                () -> storage.findResources(
                        new IResourceFilter.QueryFilters[]{queryFilters},
                        null, 0, 10));
    }

    // ─── removeAllPermanently — rollback on error ──────────────

    @Test
    void removeAllPermanently_rollbackOnError() throws Exception {
        reset(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        // First delete succeeds, second throws
        when(preparedStatement.executeUpdate())
                .thenReturn(1)
                .thenThrow(new SQLException("History delete failed"));

        assertThrows(RuntimeException.class, () -> storage.removeAllPermanently(ID1));
        verify(connection).rollback();
    }

    // ─── checkInternalResource — wrong type ────────────────────

    @Test
    void store_wrongResourceType_throwsIllegalArgumentException() {
        @SuppressWarnings("unchecked")
        IResourceStorage.IResource<TestConfig> fakeResource = mock(IResourceStorage.IResource.class);

        assertThrows(IllegalArgumentException.class, () -> storage.store(fakeResource));
    }

    @Test
    void storeHistory_wrongResourceType_throwsIllegalArgumentException() {
        @SuppressWarnings("unchecked")
        IResourceStorage.IHistoryResource<TestConfig> fakeHistory = mock(IResourceStorage.IHistoryResource.class);

        assertThrows(IllegalArgumentException.class, () -> storage.store(fakeHistory));
    }

    @Test
    void newHistoryResourceFor_wrongResourceType_throwsIllegalArgumentException() {
        @SuppressWarnings("unchecked")
        IResourceStorage.IResource<TestConfig> fakeResource = mock(IResourceStorage.IResource.class);

        assertThrows(IllegalArgumentException.class, () -> storage.newHistoryResourceFor(fakeResource, false));
    }

    // ─── read/remove SQL exceptions ────────────────────────────

    @Test
    void read_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("Read error"));

        assertThrows(RuntimeException.class, () -> storage.read(ID1, 1));
    }

    @Test
    void remove_sqlException_throwsRuntimeException() throws Exception {
        reset(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("Delete error"));

        assertThrows(RuntimeException.class, () -> storage.remove(ID1));
    }

    @Test
    void store_sqlException_throwsRuntimeException() throws Exception {
        TestConfig config = new TestConfig("v");
        when(jsonSerialization.serialize(config)).thenReturn("{}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(ID1, 1, config);

        reset(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("Store error"));

        assertThrows(RuntimeException.class, () -> storage.store(resource));
    }

    @Test
    void readHistory_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("History error"));

        assertThrows(RuntimeException.class, () -> storage.readHistory(ID1, 1));
    }

    // ─── Resource.getData deserializes correctly ───────────────

    @Test
    void historyResource_getData_deserializesJson() throws Exception {
        TestConfig expected = new TestConfig("historical");
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn(ID1);
        when(resultSet.getInt("version")).thenReturn(2);
        when(resultSet.getString("data")).thenReturn("{\"name\":\"historical\"}");
        when(resultSet.getBoolean("deleted")).thenReturn(false);
        when(jsonSerialization.deserialize("{\"name\":\"historical\"}", TestConfig.class)).thenReturn(expected);

        IResourceStorage.IHistoryResource<TestConfig> history = storage.readHistory(ID1, 2);
        TestConfig data = history.getData();

        assertEquals(expected, data);
    }

    // ─── storeIfFieldEquals (conditional CAS: deleted vs mismatch) ───

    private static final String VALID_UUID = "11111111-1111-1111-1111-111111111111";

    @Test
    void storeIfFieldEquals_success_whenUpdateAffectsARow() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"state\":\"AWAITING_APPROVAL\"}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(VALID_UUID, 2, config);

        // The conditional UPDATE matches (field equals the expected value).
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertDoesNotThrow(() -> storage.storeIfFieldEquals(resource, "state", "AWAITING_APPROVAL"));
        verify(preparedStatement).executeUpdate();
        // No existence probe when the UPDATE succeeded.
        verify(preparedStatement, never()).executeQuery();
    }

    @Test
    void storeIfFieldEquals_nullExpectedValue_matchesAnAbsentField() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(VALID_UUID, 2, config);
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertDoesNotThrow(() -> storage.storeIfFieldEquals(resource, "state", null));

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        // MongoDB's {state: null} matches a document without the field; "= ?" bound to
        // NULL never does
        assertTrue(sql.getValue().contains("data ->> 'state' IS NULL"), sql.getValue());
        verify(preparedStatement, never()).setString(eq(5), any());
    }

    @Test
    void storeIfFieldEquals_deleted_throwsResourceNotFoundException() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"state\":\"AWAITING_APPROVAL\"}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(VALID_UUID, 2, config);

        // UPDATE affects 0 rows → existence probe finds NO row → the resource was
        // deleted.
        when(preparedStatement.executeUpdate()).thenReturn(0);
        when(resultSet.next()).thenReturn(false);

        assertThrows(IResourceStore.ResourceNotFoundException.class,
                () -> storage.storeIfFieldEquals(resource, "state", "AWAITING_APPROVAL"));
    }

    @Test
    void storeIfFieldEquals_fieldMismatch_throwsResourceModifiedException() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{\"state\":\"AWAITING_APPROVAL\"}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(VALID_UUID, 2, config);

        // UPDATE affects 0 rows → existence probe finds a row → the row exists but the
        // field value no longer matches (concurrent state change / lost CAS).
        when(preparedStatement.executeUpdate()).thenReturn(0);
        when(resultSet.next()).thenReturn(true);

        assertThrows(IResourceStore.ResourceModifiedException.class,
                () -> storage.storeIfFieldEquals(resource, "state", "AWAITING_APPROVAL"));
    }

    @Test
    void storeIfFieldEqualsOrMissing_matchesTheValueOrAMissingKeyInOneUpdate() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(VALID_UUID, 1, config);
        when(preparedStatement.executeUpdate()).thenReturn(1);

        storage.storeIfFieldEqualsOrMissing(resource, "revision", "0");

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        // ->> is SQL NULL for an absent key, and NULL = '0' is not true — without the
        // IS NULL branch a document stored before the field existed never matches.
        assertTrue(sql.getValue().contains("(data ->> 'revision' = ? OR data ->> 'revision' IS NULL)"), sql.getValue());
        verify(preparedStatement).setString(5, "0");
    }

    @Test
    void storeIfFieldEqualsOrMissing_nullExpectedValue_isBoundNotRejected() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(VALID_UUID, 1, config);
        when(preparedStatement.executeUpdate()).thenReturn(1);

        // List.of(null) throws before the statement runs; the single-field path must
        // keep binding a null expected value the way setString(5, null) always did.
        storage.storeIfFieldEqualsOrMissing(resource, "revision", null);

        verify(preparedStatement).setString(5, null);
    }

    @Test
    void storeIfFieldEqualsOrMissing_mismatch_throwsResourceModifiedException() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(VALID_UUID, 1, config);
        when(preparedStatement.executeUpdate()).thenReturn(0);
        when(resultSet.next()).thenReturn(true);

        assertThrows(IResourceStore.ResourceModifiedException.class,
                () -> storage.storeIfFieldEqualsOrMissing(resource, "revision", "0"));
    }

    @Test
    void storeIfFieldEquals_traversesADottedFieldPath() throws Exception {
        TestConfig config = new TestConfig("value1");
        when(jsonSerialization.serialize(config)).thenReturn("{}");
        IResourceStorage.IResource<TestConfig> resource = storage.newResource(VALID_UUID, 2, config);
        when(preparedStatement.executeUpdate()).thenReturn(1);

        storage.storeIfFieldEquals(resource, "meta.state", "AWAITING_APPROVAL");

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        // MongoDB resolves a dotted field name in its filter; binding it as a
        // literal key here would compare against a key spelled with a dot, which
        // never exists — the CAS would report a spurious conflict.
        assertTrue(sql.getValue().contains("data -> 'meta' ->> 'state' = ?"), sql.getValue());
    }

    @Test
    void containsIgnoreCase_isAnEscapedIlike_neverAPattern() throws Exception {
        when(resultSet.next()).thenReturn(false);

        storage.findResources(new IResourceFilter.QueryFilters[]{new IResourceFilter.QueryFilters(
                List.of(new IResourceFilter.QueryFilter("title", new IResourceFilter.ContainsIgnoreCase("50%_a\\b"))))}, null, 0, 10);

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("data ->> 'title' ILIKE ? ESCAPE '\\'"), sql.getValue());
        // %, _ and \ are wildcards / the escape in LIKE: each is escaped, so the text
        // is matched literally. Bound as a parameter, never spliced into the SQL.
        verify(preparedStatement).setString(2, "%50\\%\\_a\\\\b%");
        assertFalse(sql.getValue().contains("50"), sql.getValue());
    }

    // ==================== substring search: planning and indexing
    // ====================

    private static IResourceFilter.QueryFilters[] containsSearch() {
        return new IResourceFilter.QueryFilters[]{new IResourceFilter.QueryFilters(
                List.of(new IResourceFilter.QueryFilter("name", new IResourceFilter.Contains("x"))))};
    }

    private PGStatement plannable() throws SQLException {
        PGStatement pgStatement = mock(PGStatement.class);
        when(preparedStatement.isWrapperFor(PGStatement.class)).thenReturn(true);
        when(preparedStatement.unwrap(PGStatement.class)).thenReturn(pgStatement);
        return pgStatement;
    }

    private static PostgresSubstringSearchIndexes indexes(boolean ready) {
        PostgresSubstringSearchIndexes indexes = mock(PostgresSubstringSearchIndexes.class);
        when(indexes.isReady(any())).thenReturn(ready);
        return indexes;
    }

    @Test
    void substringSearch_isPlannedPerExecution_onceItsIndexesAreReady() throws Exception {
        PGStatement pgStatement = plannable();
        storage.useSubstringIndexes(indexes(true));

        storage.findResources(containsSearch(), null, 0, 10);

        verify(pgStatement).setPrepareThreshold(0);
    }

    @Test
    void substringSearch_keepsTheDriversPlanning_untilItsIndexesAreReady() throws Exception {
        // Without the indexes, planning per execution made a common term ~170x slower.
        PGStatement pgStatement = plannable();
        storage.useSubstringIndexes(indexes(false));

        storage.findResources(containsSearch(), null, 0, 10);

        verify(pgStatement, never()).setPrepareThreshold(anyInt());
    }

    @Test
    void substringSearch_checksReadinessOnItsOwnConnection_notASecondOne() throws Exception {
        // Not ready yet, so the search asks the catalogue — on the connection it
        // already
        // holds. A second checkout per search could stall concurrent searches in an
        // exhausted pool.
        storage.useSubstringIndexes(new PostgresSubstringSearchIndexes(dataSource, List.of(PostgresSubstringSearchIndexes.Index.NAME)));
        clearInvocations(dataSource);

        storage.findResources(containsSearch(), null, 0, 10);

        verify(dataSource, times(1)).getConnection();
    }

    @Test
    void readiness_isRecheckedAtMostOncePerInterval() throws Exception {
        var indexes = new PostgresSubstringSearchIndexes(dataSource, List.of(PostgresSubstringSearchIndexes.Index.NAME));
        clearInvocations(connection);

        assertFalse(indexes.isReady(connection)); // the catalogue says the index does not exist
        assertFalse(indexes.isReady(connection)); // within the interval: not asked again

        verify(connection, times(1)).prepareStatement(contains("pg_index"));
    }

    @Test
    void otherQueries_keepTheDriversPlanning_evenWithReadyIndexes() throws Exception {
        PGStatement pgStatement = plannable();
        storage.useSubstringIndexes(indexes(true));

        storage.findResources(new IResourceFilter.QueryFilters[]{new IResourceFilter.QueryFilters(
                List.of(IResourceFilter.QueryFilter.exact("name", "x")))}, null, 0, 10);

        verify(pgStatement, never()).setPrepareThreshold(anyInt());
    }

    @Test
    void indexForSubstringSearch_doesNothing_whenDisabled() throws Exception {
        clearInvocations(statement);

        storage.indexForSubstringSearch("name", "userId");

        Thread.sleep(200); // a build would run on a background thread
        verify(statement, never()).execute(contains("pg_trgm"));
    }

    @Test
    void indexForSubstringSearch_buildsTheCataloguedIndexes_whenEnabled() throws Exception {
        // The advisory lock is granted (and every catalogue lookup answers "valid").
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getBoolean(1)).thenReturn(true);
        var descriptors = new PostgresResourceStorage<>(dataSource, "descriptors", jsonSerialization, TestConfig.class);
        descriptors.substringIndexStartDelayMillis = 0; // in production it waits for boot to settle

        descriptors.withSubstringSearchIndex(true).indexForSubstringSearch("name", "user.id", "userId");

        // In the background: the extension, then one partial GIN index per catalogued
        // field ("user.id" is not one, so it is left out).
        verify(statement, timeout(5_000)).execute("CREATE EXTENSION IF NOT EXISTS pg_trgm");
        verify(statement, timeout(5_000)).execute(PostgresSubstringSearchIndexes.Index.NAME.createStatement());
        verify(statement, timeout(5_000)).execute(PostgresSubstringSearchIndexes.Index.USER_ID.createStatement());
        verify(statement, never()).execute(contains("user.id"));
    }

    @Test
    void indexForSubstringSearch_doesNothing_forACollectionOutsideTheCatalogue() throws Exception {
        clearInvocations(statement);
        storage.substringIndexStartDelayMillis = 0;

        storage.withSubstringSearchIndex(true).indexForSubstringSearch("name", "userId"); // collection "test_collection"

        Thread.sleep(200);
        verify(statement, never()).execute(contains("pg_trgm"));
    }

    @Test
    void catalogue_namesOnlyItsOwnFields_andItsStatementsAreConstants() {
        assertEquals(List.of(PostgresSubstringSearchIndexes.Index.NAME),
                PostgresSubstringSearchIndexes.indexesFor("descriptors", "name", "bogus", "name", "na'me"));
        assertTrue(PostgresSubstringSearchIndexes.indexesFor("other", "name").isEmpty());
        Set<String> names = new HashSet<>();
        for (var index : PostgresSubstringSearchIndexes.Index.values()) {
            String name = index.indexName();
            assertTrue(name.length() <= 63, name);
            assertTrue(names.add(name), "duplicate index name " + name);
            assertTrue(index.createStatement().contains(" " + name + " ON resources USING gin ((data ->> '" + index.field
                    + "') gin_trgm_ops) WHERE collection_name = 'descriptors'"), index.createStatement());
            assertEquals("DROP INDEX CONCURRENTLY IF EXISTS " + name, index.dropStatement());
        }
    }

    @Test
    void primaryReadsIsTheSameStorageBecausePostgresHasNoReplicas() {
        assertSame(storage, storage.primaryReads());
    }

    // Simple test POJO
    record TestConfig(String name) {
    }
}
