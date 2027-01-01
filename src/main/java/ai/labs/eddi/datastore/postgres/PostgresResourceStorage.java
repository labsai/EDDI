/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.ISubstringSearchIndexing;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.org.OrgCollisionException;
import ai.labs.eddi.engine.org.OrgSql;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jboss.logging.Logger;
import org.postgresql.PGStatement;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static ai.labs.eddi.utils.RuntimeUtilities.checkNotNull;

/**
 * PostgreSQL implementation of {@link IResourceStorage}.
 * <p>
 * Stores resource content as JSONB in a shared {@code resources} table,
 * partitioned by {@code collection_name}. History (previous versions and
 * soft-deletes) is stored in {@code resources_history}.
 * <p>
 * Schema is auto-created via {@code CREATE TABLE IF NOT EXISTS}.
 *
 * @param <T>
 *            the resource document type
 */
public class PostgresResourceStorage<T> implements IResourceStorage<T>, ISubstringSearchIndexing {

    private static final Logger LOGGER = Logger.getLogger(PostgresResourceStorage.class);

    /**
     * Whether {@link #indexForSubstringSearch} may build trigram indexes
     * ({@code eddi.datastore.postgres.substring-search-index}); set by the factory.
     */
    private boolean substringSearchIndexEnabled;

    /**
     * The trigram indexes, once a caller asked for them; {@code null} until then.
     */
    private volatile PostgresSubstringSearchIndexes substringIndexes;

    /** How long the background build waits after boot; tests shorten it. */
    long substringIndexStartDelayMillis = PostgresSubstringSearchIndexes.START_DELAY_MILLIS;

    /**
     * Replacements of earlier releases' ascending field indexes that initSchema
     * found and left for {@link #startFieldIndexSwaps}; {@code null} when there are
     * none.
     */
    private PostgresFieldIndexSwaps fieldIndexSwaps;

    // collection_name FIRST: every query in this class filters on it, and a
    // btree index can only be used from its leading column. With (id,
    // collection_name) — the original order — a descriptor listing could not use
    // the primary key at all and degraded to a sequential scan over the single
    // table that holds every agent, workflow, behavior, output and LLM config.
    private static final String CREATE_RESOURCES_TABLE = """
            CREATE TABLE IF NOT EXISTS resources (
                id UUID NOT NULL,
                collection_name TEXT NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                data JSONB NOT NULL,
                created_at TIMESTAMP NOT NULL DEFAULT NOW(),
                PRIMARY KEY (collection_name, id)
            )
            """;

    private static final String CREATE_HISTORY_TABLE = """
            CREATE TABLE IF NOT EXISTS resources_history (
                id UUID NOT NULL,
                collection_name TEXT NOT NULL,
                version INTEGER NOT NULL,
                data JSONB NOT NULL,
                deleted BOOLEAN NOT NULL DEFAULT FALSE,
                created_at TIMESTAMP NOT NULL DEFAULT NOW(),
                PRIMARY KEY (id, collection_name, version)
            )
            """;

    /**
     * Indexes created unconditionally on every startup.
     * <p>
     * The {@code idx_resources_collection_name} entry is deliberately redundant
     * with the primary key on a freshly created table: the PK column order can only
     * be changed by dropping and recreating the constraint, which is not something
     * to do implicitly at startup against a live deployment, so tables created
     * before the PK reorder keep {@code (id, collection_name)} and need a
     * standalone index to make {@code WHERE collection_name = ?} indexable. The
     * duplicate costs one extra btree on new installs; a sequential scan of every
     * config in the system costs far more.
     */
    private static final String[] CREATE_INDEXES = {
            "CREATE INDEX IF NOT EXISTS idx_resources_history_id_collection ON resources_history (id, collection_name)",
            "CREATE INDEX IF NOT EXISTS idx_resources_collection_name ON resources (collection_name)",
            "CREATE INDEX IF NOT EXISTS idx_resources_history_collection_name ON resources_history (collection_name)",
            // Supports the jsonpath existence operator (@?) used by
            // findResourceIdsContaining for reverse "which config references X"
            // lookups. jsonb_path_ops is the smaller, faster operator class and
            // covers @>, @? and @@.
            "CREATE INDEX IF NOT EXISTS idx_resources_data_gin ON resources USING gin (data jsonb_path_ops)",
            "CREATE INDEX IF NOT EXISTS idx_resources_history_data_gin ON resources_history USING gin (data jsonb_path_ops)"};

    private static final String UPDATE_IF_CURRENT_VERSION_SQL = """
            UPDATE resources SET version = ?, data = ?::jsonb
            WHERE id = ?::uuid AND collection_name = ? AND version = ?
            """;

    private static final String INSERT_HISTORY_SQL = """
            INSERT INTO resources_history (id, collection_name, version, data, deleted, org_id)
            VALUES (?::uuid, ?, ?, ?::jsonb, ?, ?)
            ON CONFLICT (id, collection_name, version) DO NOTHING
            """;

    private static final String UPSERT_TOMBSTONE_SQL = """
            INSERT INTO resources_history (id, collection_name, version, data, deleted, org_id)
            VALUES (?::uuid, ?, ?, ?::jsonb, TRUE, ?)
            ON CONFLICT (id, collection_name, version) DO UPDATE SET data = EXCLUDED.data, deleted = TRUE
            """;

    private static final String UPSERT_ARCHIVE_SQL = """
            INSERT INTO resources_history (id, collection_name, version, data, deleted, org_id)
            VALUES (?::uuid, ?, ?, ?::jsonb, FALSE, ?)
            ON CONFLICT (id, collection_name, version) DO UPDATE SET data = EXCLUDED.data, deleted = FALSE
            """;

    private final DataSource dataSource;
    private final String collectionName;
    private final IJsonSerialization jsonSerialization;
    private final Class<T> documentType;

    public PostgresResourceStorage(DataSource dataSource, String collectionName, IJsonSerialization jsonSerialization, Class<T> documentType) {
        this(dataSource, collectionName, jsonSerialization, documentType, new String[0]);
    }

    public PostgresResourceStorage(DataSource dataSource, String collectionName, IJsonSerialization jsonSerialization, Class<T> documentType,
            String... indexes) {
        checkNotNull(dataSource, "dataSource");
        checkNotNull(collectionName, "collectionName");
        this.dataSource = PostgresSanitizingDataSource.wrap(dataSource);
        this.collectionName = collectionName;
        this.jsonSerialization = jsonSerialization;
        this.documentType = documentType;

        initSchema(indexes);
    }

    /**
     * Allows {@link #indexForSubstringSearch} to build trigram indexes. Off unless
     * the factory turns it on, so a storage built directly (tests, tools) never
     * tries to create a database extension.
     */
    PostgresResourceStorage<T> withSubstringSearchIndex(boolean enabled) {
        this.substringSearchIndexEnabled = enabled;
        return this;
    }

    /**
     * Builds {@code pg_trgm} indexes on these fields of this collection, in the
     * background; see {@link PostgresSubstringSearchIndexes}. Does nothing when
     * disabled, or for a collection or field outside its fixed catalogue.
     */
    @Override
    public void indexForSubstringSearch(String... fields) {
        var catalogued = PostgresSubstringSearchIndexes.indexesFor(collectionName, fields);
        if (!substringSearchIndexEnabled || catalogued.isEmpty()) {
            return;
        }
        var indexes = new PostgresSubstringSearchIndexes(dataSource, catalogued);
        substringIndexes = indexes;
        indexes.buildInBackground(substringIndexStartDelayMillis);
    }

    /**
     * Test seam: the indexes a search consults, without starting a background
     * build.
     */
    void useSubstringIndexes(PostgresSubstringSearchIndexes indexes) {
        this.substringIndexes = indexes;
    }

    private void initSchema(String... indexes) {
        List<PostgresFieldIndexSwaps.Swap> swaps = new ArrayList<>();
        try {
            // Not runOnce: the field indexes differ per collection, and the swaps this
            // run decides on must be found by every storage that asks for them.
            PostgresSchema.run(dataSource, "PostgresResourceStorage:" + collectionName, (conn, stmt) -> {
                stmt.execute(CREATE_RESOURCES_TABLE);
                stmt.execute(CREATE_HISTORY_TABLE);
                OrgSql.ensureOrgColumn(conn, "resources");
                OrgSql.ensureOrgColumn(conn, "resources_history");
                for (String createIndex : CREATE_INDEXES) {
                    createIndexQuietly(stmt, createIndex);
                }
                for (String index : indexes) {
                    createFieldIndex(conn, stmt, index, swaps);
                }
            });
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize PostgreSQL schema", e);
        }
        fieldIndexSwaps = swaps.isEmpty() ? null : new PostgresFieldIndexSwaps(dataSource, swaps);
    }

    /**
     * Starts the replacement of earlier releases' ascending field indexes on a
     * background thread, if this database has any; see
     * {@link PostgresFieldIndexSwaps}. The factory calls it; a storage built
     * directly (tests, tools) never starts a thread.
     */
    PostgresResourceStorage<T> startFieldIndexSwaps() {
        if (fieldIndexSwaps != null) {
            fieldIndexSwaps.runInBackground(substringIndexStartDelayMillis);
        }
        return this;
    }

    /** Test seam: the pending replacements, run synchronously by a test. */
    PostgresFieldIndexSwaps fieldIndexSwaps() {
        return fieldIndexSwaps;
    }

    /**
     * Create the expression index backing a caller-declared field hint.
     * <p>
     * Leading with {@code collection_name} matches how the field is always queried
     * (scoped to one collection in the shared table). Dotted paths are skipped:
     * they address values inside arrays, which a btree expression index cannot
     * represent — those queries are served by the GIN index instead.
     * <p>
     * The field is indexed {@code DESC NULLS LAST} — exactly the order
     * {@link #findResources} sorts by — so a sorted, limited page is read off the
     * index in order instead of sorting every row of the collection. The same index
     * still serves equality filters. It replaces the ascending index this method
     * used to build (under {@link #LEGACY_INDEX_NAME_PREFIX}): scanned backwards
     * that one yields {@code DESC NULLS FIRST}, PostgreSQL's default for
     * {@code DESC}, which put documents without the field at the top of every
     * listing while MongoDB puts them at the bottom.
     * <p>
     * Where the legacy index exists — a database an earlier release built — the
     * replacement is not built here: a plain {@code CREATE INDEX} blocks every
     * write to the shared table for the whole build, and that table holds a
     * descriptor per conversation. It is left to {@link PostgresFieldIndexSwaps},
     * which builds it concurrently in the background and drops the legacy index
     * only once the replacement is valid. On a fresh database, or once the swap is
     * done, the index is created here as before.
     */
    private void createFieldIndex(Connection conn, Statement stmt, String field, List<PostgresFieldIndexSwaps.Swap> swaps) {
        String sanitized = sanitizeJsonPath(field);
        if (sanitized.isEmpty() || sanitized.contains(".")) {
            return;
        }
        String name = fieldIndexName(INDEX_NAME_PREFIX, sanitized);
        String target = "resources (collection_name, (data ->> '" + sanitized + "') DESC NULLS LAST)";
        String legacyName = fieldIndexName(LEGACY_INDEX_NAME_PREFIX, sanitized);
        if (legacyIndexMayExist(conn, legacyName)) {
            swaps.add(new PostgresFieldIndexSwaps.Swap(name, target, legacyName));
            return;
        }
        createIndexQuietly(stmt, "CREATE INDEX IF NOT EXISTS " + name + " ON " + target);
    }

    /**
     * Whether the legacy index exists. When the catalogue cannot be asked, assume
     * it does: the background swap is the path that never blocks writes, and it
     * does nothing harmful when there is nothing to replace.
     */
    private static boolean legacyIndexMayExist(Connection conn, String legacyName) {
        try {
            return PostgresFieldIndexSwaps.isValid(conn, legacyName) != null;
        } catch (SQLException e) {
            LOGGER.debugf("Could not look up index %s: %s", legacyName, e.getMessage());
            return true;
        }
    }

    /**
     * Index name for a field hint — case-sensitive even though PostgreSQL
     * identifiers are not.
     * <p>
     * JSON keys are case-sensitive, so {@code userId} and {@code userid} are two
     * different expressions; index names are schema-global and folded to lower
     * case, so both used to resolve to {@code idx_resources_field_userid}.
     * {@code CREATE INDEX IF NOT EXISTS} then made whichever came second a silent
     * no-op — it only emits a NOTICE — leaving one field unindexed while this class
     * believed it was indexed.
     * <p>
     * A hint that is already all lower case keeps its historical name, so existing
     * deployments do not grow a duplicate index on upgrade; anything with an upper
     * case character gets a short digest of the exact expression appended, which is
     * enough to keep case variants apart. A name that would exceed PostgreSQL's
     * 63-byte identifier limit is truncated here rather than by the server, with a
     * fixed-width digest kept at the end — server-side truncation would cut the
     * digest off and collapse distinct hints back together.
     */
    private static String fieldIndexName(String prefix, String sanitizedField) {
        String lowerCased = sanitizedField.toLowerCase(Locale.ROOT);
        String historical = prefix + lowerCased;
        if (lowerCased.equals(sanitizedField) && historical.length() <= MAX_IDENTIFIER_LENGTH) {
            return historical;
        }

        String withDigest = historical + "_" + Integer.toHexString(sanitizedField.hashCode());
        if (withDigest.length() <= MAX_IDENTIFIER_LENGTH) {
            return withDigest;
        }

        // PostgreSQL truncates an over-long identifier to 63 bytes SILENTLY, so two
        // long hints sharing a prefix would collapse to one name and CREATE INDEX IF
        // NOT EXISTS would no-op for the second — the same silent-miss this method
        // exists to prevent, just reached by length instead of by case. Worse, the
        // digest is the part that gets cut, so it stops disambiguating exactly when
        // it is needed. Truncate the BASE ourselves and keep a fixed-width digest of
        // the full expression at the end.
        String digest = String.format("%08x", sanitizedField.hashCode());
        int room = MAX_IDENTIFIER_LENGTH - prefix.length() - 1 - digest.length();
        String base = lowerCased.substring(0, Math.min(lowerCased.length(), Math.max(room, 0)));
        return prefix + base + "_" + digest;
    }

    /** PostgreSQL silently truncates identifiers beyond this many bytes. */
    private static final int MAX_IDENTIFIER_LENGTH = 63;

    /**
     * Field indexes, ordered {@code DESC NULLS LAST}; see
     * {@link #createFieldIndex}.
     */
    private static final String INDEX_NAME_PREFIX = "idx_resources_fdesc_";

    /** The ascending field indexes built before {@link #INDEX_NAME_PREFIX}. */
    private static final String LEGACY_INDEX_NAME_PREFIX = "idx_resources_field_";

    private void createIndexQuietly(Statement stmt, String createIndexSql) {
        try {
            stmt.execute(createIndexSql);
        } catch (SQLException e) {
            // An index is an optimisation, never a correctness requirement — a
            // deployment whose DB role may not CREATE INDEX must still boot.
            LOGGER.warnf("Could not create index (queries will fall back to a scan): %s — %s", createIndexSql, e.getMessage());
        }
    }

    @Override
    public IResource<T> newResource(T content) throws IOException {
        String json = PostgresText.json(jsonSerialization.serialize(content));
        String id = UUID.randomUUID().toString();
        return new Resource(id, 1, json);
    }

    @Override
    public IResource<T> newResource(String id, Integer version, T content) throws IOException {
        String json = PostgresText.json(jsonSerialization.serialize(content));
        return new Resource(id, version, json);
    }

    @Override
    public void store(IResource<T> resource) {
        Resource pgResource = checkInternalResource(resource);
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = """
                INSERT INTO resources (id, collection_name, version, data, org_id)
                VALUES (?::uuid, ?, ?, ?::jsonb, ?)
                ON CONFLICT (id, collection_name) DO UPDATE
                SET version = EXCLUDED.version, data = EXCLUDED.data
                """ + org.conflictGuard("resources");
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pgResource.getId());
            ps.setString(2, collectionName);
            ps.setInt(3, pgResource.getVersion());
            ps.setString(4, pgResource.getJson());
            ps.setString(5, OrgSql.stampValue());
            // Before the marker an upsert always writes its row. After it, 0 rows means
            // the id is another org's: the conflict clause refused to overwrite it.
            if (ps.executeUpdate() == 0 && org.active()) {
                throw anotherOrgs("resource", pgResource.getId(), pgResource.getVersion());
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to store resource", e);
        }
    }

    @Override
    public boolean raiseNumberField(String id, String fieldName, long value) {
        checkNotNull(id, "id");
        IResourceStorage.requireTopLevelFieldName(fieldName);
        if (!PostgresIds.isStorableId(id)) {
            return false;
        }
        // One UPDATE on the live row: jsonb_set rewrites only this key, the version
        // and every other field stay as they are; a larger stored number is kept.
        // The numeric cast sits in a WHEN that the type check before it guards:
        // CASE evaluates its branches in order, so a non-number is never cast.
        OrgSql.Predicate org = OrgSql.predicate();
        String raised = "jsonb_set(data, ?::text[], to_jsonb(?::bigint))";
        String sql = "UPDATE resources SET data = CASE WHEN jsonb_typeof(data -> ?) IS DISTINCT FROM 'number' THEN " + raised
                + " WHEN (data ->> ?)::numeric > ? THEN data ELSE " + raised + " END WHERE id = ?::uuid AND collection_name = ?" + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fieldName);
            ps.setString(2, "{" + fieldName + "}");
            ps.setLong(3, value);
            ps.setString(4, fieldName);
            ps.setLong(5, value);
            ps.setString(6, "{" + fieldName + "}");
            ps.setLong(7, value);
            ps.setString(8, id);
            ps.setString(9, collectionName);
            org.bind(ps, 10);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to set field " + fieldName, e);
        }
    }

    @Override
    public boolean setFieldsIf(String id, Map<String, Object> fields, String guardField, Collection<String> allowedGuardValues) {
        checkNotNull(id, "id");
        IResourceStorage.requireSettableFields(fields, guardField);
        if (!PostgresIds.isStorableId(id)) {
            return false;
        }
        String patch = toJsonPatch(fields);
        List<String> allowed = allowedGuardValues == null ? List.of() : List.copyOf(allowedGuardValues);
        // One UPDATE on the live row: || merges only these keys at the top level, and
        // the guard is part of the same statement, so the check and the write are
        // atomic.
        StringBuilder sql = new StringBuilder("UPDATE resources SET data = data || ?::jsonb WHERE id = ?::uuid AND collection_name = ?");
        if (guardField != null) {
            sql.append(" AND (data ->> ? IS NULL");
            if (!allowed.isEmpty()) {
                sql.append(" OR data ->> ? = ANY (?)");
            }
            sql.append(')');
        }
        OrgSql.Predicate org = OrgSql.predicate();
        sql.append(org.sql());
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int index = 1;
            ps.setString(index++, patch);
            ps.setString(index++, id);
            ps.setString(index++, collectionName);
            if (guardField != null) {
                ps.setString(index++, guardField);
                if (!allowed.isEmpty()) {
                    ps.setString(index++, guardField);
                    ps.setArray(index++, conn.createArrayOf("text", allowed.toArray()));
                }
            }
            org.bind(ps, index);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to set fields " + fields.keySet(), e);
        }
    }

    /**
     * The {@code ||} operand for {@link #setFieldsIf}, built as a tree rather than
     * through the persistence mapper: that mapper omits null map entries, so a
     * field set to null would drop out of the patch and keep its old value, while
     * the contract stores it as JSON null. The values are only strings, booleans
     * and nulls ({@link IResourceStorage#requireSettableFields}).
     */
    private static String toJsonPatch(Map<String, Object> fields) {
        ObjectNode patch = JsonNodeFactory.instance.objectNode();
        fields.forEach((name, value) -> {
            if (value == null) {
                patch.putNull(name);
            } else if (value instanceof Boolean flag) {
                patch.put(name, flag);
            } else {
                patch.put(name, (String) value);
            }
        });
        return patch.toString();
    }

    @Override
    public void storeIfCurrentVersion(IResource<T> newResource, int expectedCurrentVersion)
            throws IResourceStore.ResourceModifiedException {
        Resource pgResource = checkInternalResource(newResource);
        try (Connection conn = dataSource.getConnection()) {
            int rows = updateIfCurrentVersion(conn, pgResource, expectedCurrentVersion, OrgSql.predicate());
            if (rows == 0) {
                throw new IResourceStore.ResourceModifiedException(
                        String.format("Resource was modified concurrently (id=%s, expected version=%d)",
                                pgResource.getId(), expectedCurrentVersion));
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to store resource with version check", e);
        }
    }

    @Override
    public void storeIfFieldEquals(IResource<T> newResource, String fieldName, String expectedValue)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        // The field path is rendered as a traversal expression rather than bound as
        // a literal key, so a dotted fieldName means the same thing here as it does
        // on MongoDB (which resolves dotted paths natively in its filter).
        if (expectedValue == null) {
            // MongoDB's {field: null} matches an absent key; "= NULL" matches nothing in
            // SQL, so
            // a CAS that expects the field to be absent could never succeed here.
            updateIfMatches(newResource, fieldName, null, toTextPathExpression(fieldName) + " IS NULL", List.of());
            return;
        }
        updateIfMatches(newResource, fieldName, expectedValue, toTextPathExpression(fieldName) + " = ?");
    }

    @Override
    public void storeIfFieldsEqual(IResource<T> newResource, Map<String, String> expectedFields)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        checkNotNull(expectedFields, "expectedFields");
        if (expectedFields.isEmpty()) {
            throw new IllegalArgumentException("expectedFields must name at least one field");
        }
        List<String> params = new ArrayList<>();
        String predicate = fieldsEqual(expectedFields, params);
        updateIfMatches(newResource, String.join("+", expectedFields.keySet()), String.valueOf(expectedFields.values()), predicate, params);
    }

    /**
     * One conjunctive predicate for the one statement. A null expected value is IS
     * NULL (absent key and JSON null alike), parity with {field: null} on MongoDB;
     * only the non-null values are added to {@code params}, in predicate order.
     */
    private static String fieldsEqual(Map<String, String> expectedFields, List<String> params) {
        List<String> predicates = new ArrayList<>();
        expectedFields.forEach((field, value) -> {
            String path = toTextPathExpression(field);
            if (value == null) {
                predicates.add(path + " IS NULL");
            } else {
                predicates.add(path + " = ?");
                params.add(value);
            }
        });
        return String.join(" AND ", predicates);
    }

    @Override
    public boolean removeIfFieldsEqual(String id, Map<String, String> expectedFields) {
        checkNotNull(expectedFields, "expectedFields");
        if (expectedFields.isEmpty()) {
            throw new IllegalArgumentException("expectedFields must name at least one field");
        }
        if (!PostgresIds.isStorableId(id)) {
            return false;
        }
        List<String> params = new ArrayList<>();
        String predicate = fieldsEqual(expectedFields, params);
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM resources WHERE id = ?::uuid AND collection_name = ? AND " + predicate + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, collectionName);
            for (int i = 0; i < params.size(); i++) {
                ps.setString(3 + i, params.get(i));
            }
            org.bind(ps, 3 + params.size());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to remove resource", e);
        }
    }

    @Override
    public void storeIfFieldEqualsOrMissing(IResource<T> newResource, String fieldName, String expectedValue)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        // ->> yields SQL NULL for an absent key and for a JSON null alike — parity
        // with MongoDB's {field: null}. Evaluated inside the one UPDATE, so of two
        // writers that both read the field-less row only the first matches.
        String path = toTextPathExpression(fieldName);
        updateIfMatches(newResource, fieldName, expectedValue, "(" + path + " = ? OR " + path + " IS NULL)");
    }

    private void updateIfMatches(IResource<T> newResource, String fieldName, String expectedValue, String fieldPredicate)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        updateIfMatches(newResource, fieldName, expectedValue, fieldPredicate,
                // singletonList, not List.of: a null expected value is bound as SQL NULL, as
                // before
                Collections.singletonList(expectedValue));
    }

    private void updateIfMatches(IResource<T> newResource, String fieldName, String expectedValue, String fieldPredicate,
                                 List<String> predicateParams)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        Resource pgResource = checkInternalResource(newResource);
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "UPDATE resources SET version = ?, data = ?::jsonb "
                + "WHERE id = ?::uuid AND collection_name = ? AND " + fieldPredicate + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, pgResource.getVersion());
            ps.setString(2, pgResource.getJson());
            ps.setString(3, pgResource.getId());
            ps.setString(4, collectionName);
            for (int i = 0; i < predicateParams.size(); i++) {
                ps.setString(5 + i, predicateParams.get(i));
            }
            org.bind(ps, 5 + predicateParams.size());
            if (ps.executeUpdate() == 0) {
                // Distinguish "deleted" (404) from "field mismatch" (409) — parity
                // with the Mongo backend.
                String existsSql = "SELECT 1 FROM resources WHERE id = ?::uuid AND collection_name = ?" + org.sql();
                try (PreparedStatement check = conn.prepareStatement(existsSql)) {
                    check.setString(1, pgResource.getId());
                    check.setString(2, collectionName);
                    org.bind(check, 3);
                    try (ResultSet rs = check.executeQuery()) {
                        if (!rs.next()) {
                            throw new IResourceStore.ResourceNotFoundException(
                                    String.format("Resource no longer exists (id=%s)", pgResource.getId()));
                        }
                    }
                }
                throw new IResourceStore.ResourceModifiedException(
                        String.format("Resource field '%s' was not '%s' (id=%s)", fieldName, expectedValue, pgResource.getId()));
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to store resource with field check", e);
        }
    }

    @Override
    public void storeIfFieldEquals(IResource<T> newResource, String fieldName, long expectedValue)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        // data ->> field renders a JSON number as its canonical text ("3"), so on
        // this backend the numeric CAS is a text comparison against the rendered
        // number. The overload exists for MongoDB, whose typed BSON equality has
        // no such coincidence — see IResourceStorage's Javadoc.
        storeIfFieldEquals(newResource, fieldName, String.valueOf(expectedValue));
    }

    @Override
    public void createNew(IResource<T> resource) {
        Resource pgResource = checkInternalResource(resource);
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "INSERT INTO resources (id, collection_name, version, data, org_id) " + "VALUES (?::uuid, ?, ?, ?::jsonb, ?)"
                + (org.active() ? " ON CONFLICT (id, collection_name) DO NOTHING" : "");
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pgResource.getId());
            ps.setString(2, collectionName);
            ps.setInt(3, pgResource.getVersion());
            ps.setString(4, pgResource.getJson());
            ps.setString(5, OrgSql.stampValue());
            // From the marker on a taken id inserts nothing instead of failing, so that one
            // this org already uses can be told from one another org holds.
            if (ps.executeUpdate() == 0 && org.active()) {
                if (!currentRowExists(conn, pgResource.getId(), org)) {
                    throw anotherOrgs("resource", pgResource.getId(), pgResource.getVersion());
                }
                throw new RuntimeException("Failed to create new resource: the id is already in use");
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to create new resource", e);
        }
    }

    @Override
    public IResource<T> read(String id, Integer version) {
        if (!PostgresIds.isStorableId(id)) {
            return null;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT id, version, data FROM resources " + "WHERE id = ?::uuid AND collection_name = ? AND version = ?" + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, collectionName);
            ps.setInt(3, version);
            org.bind(ps, 4);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new Resource(rs.getString("id"), rs.getInt("version"), rs.getString("data"));
                }
                return null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read resource", e);
        }
    }

    @Override
    public List<IResource<T>> readMany(List<IResourceStore.IResourceId> ids) {
        // An id that cannot be a UUID names nothing; one in the batch must not cost
        // the others their answer.
        List<String> storable = ids.stream().map(IResourceStore.IResourceId::getId).filter(PostgresIds::isStorableId).toList();
        if (storable.isEmpty()) {
            return List.of();
        }

        StringBuilder sql = new StringBuilder("SELECT id, version, data FROM resources WHERE collection_name = ? AND id IN (");
        for (int i = 0; i < storable.size(); i++) {
            sql.append(i == 0 ? "?::uuid" : ", ?::uuid");
        }
        sql.append(')');
        OrgSql.Predicate org = OrgSql.predicate();
        sql.append(org.sql());

        Map<String, Resource> byId = new HashMap<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, collectionName);
            for (int i = 0; i < storable.size(); i++) {
                ps.setString(i + 2, storable.get(i));
            }
            org.bind(ps, storable.size() + 2);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    // Read each column exactly once per row — the id is needed both as the
                    // map key and inside the Resource, and fetching it twice is wasted work.
                    String rowId = rs.getString("id");
                    byId.put(rowId, new Resource(rowId, rs.getInt("version"), rs.getString("data")));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read resources", e);
        }

        // Request order is the caller's sort order and must survive the batching.
        List<IResource<T>> resources = new ArrayList<>(ids.size());
        for (IResourceStore.IResourceId id : ids) {
            Resource resource = byId.get(id.getId());
            if (resource != null && id.getVersion().equals(resource.getVersion())) {
                resources.add(resource);
            }
        }
        return resources;
    }

    @Override
    public void remove(String id) {
        if (!PostgresIds.isStorableId(id)) {
            return;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM resources WHERE id = ?::uuid AND collection_name = ?" + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, collectionName);
            org.bind(ps, 3);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to remove resource", e);
        }
    }

    /**
     * Archive the predecessor and apply the version-checked update inside ONE
     * transaction, so a crash can never leave the two rows disagreeing about which
     * version is current.
     */
    @Override
    public void storeHistoryAndUpdate(IHistoryResource<T> history, IResource<T> newResource, int expectedCurrentVersion)
            throws IResourceStore.ResourceModifiedException {
        HistoryResource pgHistory = checkInternalHistoryResource(history);
        Resource pgResource = checkInternalResource(newResource);
        OrgSql.Predicate org = OrgSql.predicate();

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                // From the marker on, another org's resource answers like a missing one, as on
                // MongoDB, whether or not its history row for this version is there already.
                if (org.active() && !currentRowExists(conn, pgResource.getId(), org)) {
                    conn.rollback();
                    throw new IResourceStore.ResourceModifiedException(
                            String.format("Resource was modified concurrently (id=%s, expected version=%d)",
                                    pgResource.getId(), expectedCurrentVersion));
                }
                insertHistory(conn, pgHistory, org);
                if (updateIfCurrentVersion(conn, pgResource, expectedCurrentVersion, org) == 0) {
                    conn.rollback();
                    throw new IResourceStore.ResourceModifiedException(
                            String.format("Resource was modified concurrently (id=%s, expected version=%d)",
                                    pgResource.getId(), expectedCurrentVersion));
                }
                conn.commit();
            } catch (SQLException | OrgCollisionException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to archive and update resource", e);
        }
    }

    /** The update first: it takes the row lock and decides, then the archive. */
    @Override
    public boolean storeHistoryAndUpdateIfUnchanged(IResource<T> newResource, IResource<T> expected) {
        Resource row = checkInternalResource(newResource);
        Resource read = checkInternalResource(expected);
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                if (replaceIfUnchanged(conn, row, read, org) == 0) {
                    conn.rollback();
                    return false;
                }
                try (PreparedStatement ps = conn.prepareStatement(UPSERT_ARCHIVE_SQL + org.conflictGuard("resources_history"))) {
                    ps.setString(1, read.getId());
                    ps.setString(2, collectionName);
                    ps.setInt(3, read.getVersion());
                    ps.setString(4, read.getJson());
                    ps.setString(5, OrgSql.stampValue());
                    // 0 rows after the marker: another org's row holds the key, and the update
                    // must not commit without its archive.
                    if (ps.executeUpdate() == 0 && org.active()) {
                        throw anotherOrgs("history row", read.getId(), read.getVersion());
                    }
                }
                conn.commit();
                return true;
            } catch (SQLException | OrgCollisionException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to archive and update unchanged resource", e);
        }
    }

    /**
     * Drop the current row and archive the deleted-flagged version inside ONE
     * transaction — the non-transactional sequence could leave a resource that is
     * archived as deleted while still live.
     * <p>
     * The delete comes first and is conditioned on the version, and the tombstone
     * is written only if it removed the row. That order is what makes the call safe
     * against a concurrent {@link #removeAllPermanently}: the delete takes the row
     * lock, so an erasure waits for it (and then also erases the tombstone, which
     * is committed by the time its history delete runs), or has already removed the
     * row, in which case the delete matches nothing and writes <em>nothing</em> — a
     * tombstone written ahead of that check would resurrect the erased resource's
     * data. A mismatch because an update committed in between leaves the new
     * version alone and writes no tombstone either: the version the update archived
     * stays ordinary, non-deleted history. The tombstone sets the flag even on a
     * row that already exists, for the same reason the MongoDB backend upserts it.
     */
    @Override
    public void storeHistoryAndRemove(IHistoryResource<T> history, String id, int expectedCurrentVersion)
            throws IResourceStore.ResourceModifiedException {
        HistoryResource pgHistory = checkInternalHistoryResource(history);

        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                // What the delete removed, not what the caller read: the row may have been
                // rewritten in place since, by a GDPR erasure for one.
                String removed = null;
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM resources WHERE id = ?::uuid AND collection_name = ? AND version = ?" + org.sql() + " RETURNING data")) {
                    ps.setString(1, id);
                    ps.setString(2, collectionName);
                    ps.setInt(3, expectedCurrentVersion);
                    org.bind(ps, 4);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            removed = rs.getString(1);
                        }
                    }
                }
                if (removed == null) {
                    if (currentRowExists(conn, id, org)) {
                        conn.rollback();
                        throw new IResourceStore.ResourceModifiedException(
                                String.format("Resource was modified concurrently (id=%s, expected version=%d)", id, expectedCurrentVersion));
                    }
                    // No live row: a concurrent delete already tombstoned it, or a permanent
                    // removal erased it. Deleted, as asked — and no tombstone of ours.
                    conn.commit();
                    return;
                }
                try (PreparedStatement ps = conn.prepareStatement(UPSERT_TOMBSTONE_SQL + org.conflictGuard("resources_history"))) {
                    ps.setString(1, pgHistory.getId());
                    ps.setString(2, collectionName);
                    ps.setInt(3, pgHistory.getVersion());
                    ps.setString(4, removed);
                    ps.setString(5, OrgSql.stampValue());
                    // Before the marker the upsert always writes its row. After it, 0 rows means
                    // another org's row holds the key: without the tombstone the delete above
                    // must not commit either.
                    if (ps.executeUpdate() == 0 && org.active()) {
                        throw anotherOrgs("history row", pgHistory.getId(), pgHistory.getVersion());
                    }
                }
                conn.commit();
            } catch (SQLException | OrgCollisionException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to archive and remove resource", e);
        }
    }

    private boolean currentRowExists(Connection conn, String id, OrgSql.Predicate org) throws SQLException {
        try (PreparedStatement check = conn.prepareStatement("SELECT 1 FROM resources WHERE id = ?::uuid AND collection_name = ?" + org.sql())) {
            check.setString(1, id);
            check.setString(2, collectionName);
            org.bind(check, 3);
            try (ResultSet rs = check.executeQuery()) {
                return rs.next();
            }
        }
    }

    @Override
    public boolean replaceHistory(IHistoryResource<T> history) {
        HistoryResource pgHistory = checkInternalHistoryResource(history);
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "UPDATE resources_history SET data = ?::jsonb, deleted = ? WHERE id = ?::uuid AND collection_name = ? AND version = ?"
                + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pgHistory.getJson());
            ps.setBoolean(2, pgHistory.isDeleted());
            ps.setString(3, pgHistory.getId());
            ps.setString(4, collectionName);
            ps.setInt(5, pgHistory.getVersion());
            org.bind(ps, 6);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to replace history", e);
        }
    }

    @Override
    public boolean replaceIfUnchanged(IResource<T> replacement, IResource<T> expected) {
        try (Connection conn = dataSource.getConnection()) {
            return replaceIfUnchanged(conn, checkInternalResource(replacement), checkInternalResource(expected), OrgSql.predicate()) > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to replace unchanged resource", e);
        }
    }

    private int replaceIfUnchanged(Connection conn, Resource row, Resource read, OrgSql.Predicate org) throws SQLException {
        // jsonb equality: the whole document, evaluated inside the one UPDATE.
        String sql = "UPDATE resources SET version = ?, data = ?::jsonb "
                + "WHERE id = ?::uuid AND collection_name = ? AND version = ? AND data = ?::jsonb" + org.sql();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, row.getVersion());
            ps.setString(2, row.getJson());
            ps.setString(3, row.getId());
            ps.setString(4, collectionName);
            ps.setInt(5, read.getVersion());
            ps.setString(6, read.getJson());
            org.bind(ps, 7);
            return ps.executeUpdate();
        }
    }

    @Override
    public boolean replaceHistoryIfUnchanged(IHistoryResource<T> history, IHistoryResource<T> expected) {
        HistoryResource row = checkInternalHistoryResource(history);
        HistoryResource read = checkInternalHistoryResource(expected);
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "UPDATE resources_history SET data = ?::jsonb, deleted = ? "
                + "WHERE id = ?::uuid AND collection_name = ? AND version = ? AND deleted = ? AND data = ?::jsonb" + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, row.getJson());
            ps.setBoolean(2, row.isDeleted());
            ps.setString(3, row.getId());
            ps.setString(4, collectionName);
            ps.setInt(5, row.getVersion());
            ps.setBoolean(6, read.isDeleted());
            ps.setString(7, read.getJson());
            org.bind(ps, 8);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to replace unchanged history", e);
        }
    }

    /**
     * Archives the version unless its row is already there: another thread of the
     * same org may have archived it, and the row is then the same. From the marker
     * on, a key that another org's row holds is not that case — nothing was
     * archived — and is refused.
     */
    private void insertHistory(Connection conn, HistoryResource pgHistory, OrgSql.Predicate org) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(INSERT_HISTORY_SQL)) {
            ps.setString(1, pgHistory.getId());
            ps.setString(2, collectionName);
            ps.setInt(3, pgHistory.getVersion());
            ps.setString(4, pgHistory.getJson());
            ps.setBoolean(5, pgHistory.isDeleted());
            ps.setString(6, OrgSql.stampValue());
            if (ps.executeUpdate() == 0 && org.active() && !historyRowExists(conn, pgHistory, org)) {
                throw anotherOrgs("history row", pgHistory.getId(), pgHistory.getVersion());
            }
        }
    }

    private boolean historyRowExists(Connection conn, HistoryResource pgHistory, OrgSql.Predicate org) throws SQLException {
        try (PreparedStatement check = conn.prepareStatement(
                "SELECT 1 FROM resources_history WHERE id = ?::uuid AND collection_name = ? AND version = ?" + org.sql())) {
            check.setString(1, pgHistory.getId());
            check.setString(2, collectionName);
            check.setInt(3, pgHistory.getVersion());
            org.bind(check, 4);
            try (ResultSet rs = check.executeQuery()) {
                return rs.next();
            }
        }
    }

    private OrgCollisionException anotherOrgs(String record, String id, Integer version) {
        return OrgCollisionException.refused(record + " " + id + " v" + version + " of " + collectionName);
    }

    private int updateIfCurrentVersion(Connection conn, Resource pgResource, int expectedCurrentVersion, OrgSql.Predicate org)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_IF_CURRENT_VERSION_SQL + org.sql())) {
            ps.setInt(1, pgResource.getVersion());
            ps.setString(2, pgResource.getJson());
            ps.setString(3, pgResource.getId());
            ps.setString(4, collectionName);
            ps.setInt(5, expectedCurrentVersion);
            org.bind(ps, 6);
            return ps.executeUpdate();
        }
    }

    @Override
    public void removeAllPermanently(String id) {
        if (!PostgresIds.isStorableId(id)) {
            return;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM resources WHERE id = ?::uuid AND collection_name = ?" + org.sql())) {
                    ps.setString(1, id);
                    ps.setString(2, collectionName);
                    org.bind(ps, 3);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM resources_history WHERE id = ?::uuid AND collection_name = ?" + org.sql())) {
                    ps.setString(1, id);
                    ps.setString(2, collectionName);
                    org.bind(ps, 3);
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to permanently remove resource", e);
        }
    }

    @Override
    public void removeHistory(String id) {
        if (!PostgresIds.isStorableId(id)) {
            return;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM resources_history WHERE id = ?::uuid AND collection_name = ?" + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, collectionName);
            org.bind(ps, 3);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to remove the resource's history", e);
        }
    }

    /**
     * One statement: the history rows go only when no current row exists, and the
     * same statement answers whether one existed. Its CTEs share one snapshot, so
     * the answer is the very check the {@code DELETE} acted on — a separate read
     * afterwards could see a current row removed meanwhile by another node and
     * report history as gone that this statement kept.
     */
    @Override
    public boolean removeHistoryIfNoCurrentVersion(String id) {
        if (!PostgresIds.isStorableId(id)) {
            return true;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "WITH current_row AS (SELECT EXISTS (SELECT 1 FROM resources WHERE id = ?::uuid AND collection_name = ?" + org.sql()
                + ") AS present), removed AS (DELETE FROM resources_history WHERE id = ?::uuid AND collection_name = ?" + org.sql()
                + " AND NOT (SELECT present FROM current_row) RETURNING 1) "
                + "SELECT (SELECT present FROM current_row) AS present, (SELECT COUNT(*) FROM removed) AS removed";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, collectionName);
            int index = org.bind(ps, 3);
            ps.setString(index++, id);
            ps.setString(index++, collectionName);
            org.bind(ps, index);
            try (ResultSet rs = ps.executeQuery()) {
                // No current row: the history, if any, is gone — also when there was none.
                return rs.next() && !rs.getBoolean("present");
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to remove the resource's history", e);
        }
    }

    @Override
    public IHistoryResource<T> readHistory(String id, Integer version) {
        if (!PostgresIds.isStorableId(id)) {
            return null;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT id, version, data, deleted FROM resources_history " + "WHERE id = ?::uuid AND collection_name = ? AND version = ?"
                + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, collectionName);
            ps.setInt(3, version);
            org.bind(ps, 4);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new HistoryResource(rs.getString("id"), rs.getInt("version"), rs.getString("data"), rs.getBoolean("deleted"));
                }
                return null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read history", e);
        }
    }

    @Override
    public IHistoryResource<T> readHistoryLatest(String id) {
        if (!PostgresIds.isStorableId(id)) {
            return null;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT id, version, data, deleted FROM resources_history " + "WHERE id = ?::uuid AND collection_name = ?" + org.sql()
                + " ORDER BY version DESC LIMIT 1";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, collectionName);
            org.bind(ps, 3);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new HistoryResource(rs.getString("id"), rs.getInt("version"), rs.getString("data"), rs.getBoolean("deleted"));
                }
                return null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read latest history", e);
        }
    }

    @Override
    public IHistoryResource<T> newHistoryResourceFor(IResource<T> resource, boolean deleted) {
        Resource pgResource = checkInternalResource(resource);
        return new HistoryResource(pgResource.getId(), pgResource.getVersion(), pgResource.getJson(), deleted);
    }

    @Override
    public void store(IHistoryResource<T> history) {
        HistoryResource pgHistory = checkInternalHistoryResource(history);
        try (Connection conn = dataSource.getConnection()) {
            insertHistory(conn, pgHistory, OrgSql.predicate());
        } catch (SQLException e) {
            throw new RuntimeException("Failed to store history", e);
        }
    }

    @Override
    public Integer getCurrentVersion(String id) {
        if (!PostgresIds.isStorableId(id)) {
            return -1;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT version FROM resources " + "WHERE id = ?::uuid AND collection_name = ?" + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, collectionName);
            org.bind(ps, 3);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt("version");
                }
                return -1;
            }
        } catch (SQLException e) {
            // A form isStorableId let through that the server still refuses: an id that
            // cannot exist. Matched on the SQLSTATE — the message is localised.
            if (PostgresIds.isInvalidTextRepresentation(e)) {
                return -1;
            }
            throw new RuntimeException("Failed to get current version", e);
        }
    }

    /**
     * The jsonpath existence operator, written for the JDBC driver rather than for
     * the server.
     * <p>
     * pgjdbc scans the statement character by character and turns every bare
     * {@code ?} into a bind placeholder; {@code @} is not special to it, so a
     * literally spelled {@code data @? ?::jsonpath} is parsed as
     * {@code data @ $1 $2::jsonpath} — three placeholders where only two values are
     * bound, which fails at execution time on a real server. Doubling it
     * ({@code ??}) is pgjdbc's documented escape for a literal question mark: the
     * driver collapses the pair and sends {@code @?} to PostgreSQL. The same escape
     * is used for the {@code ?|} operator in {@code PostgresUserMemoryStore}.
     * <p>
     * The operator form (rather than {@code jsonb_path_exists(...)}) is deliberate
     * — only {@code @?} can be answered from the {@code jsonb_path_ops} GIN index.
     */
    private static final String JSONPATH_EXISTS = " AND data @?? ?::jsonpath";

    @Override
    public List<IResourceStore.IResourceId> findResourceIdsContaining(String jsonPath, String value) {
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT id, version FROM resources WHERE collection_name = ?" + JSONPATH_EXISTS + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, collectionName);
            ps.setString(2, toContainmentJsonPath(jsonPath, value));
            org.bind(ps, 3);
            return extractResourceIds(ps);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to find resources containing value", e);
        }
    }

    @Override
    public List<IResourceStore.IResourceId> findHistoryResourceIdsContaining(String jsonPath, String value) {
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT id, version FROM resources_history WHERE collection_name = ?" + JSONPATH_EXISTS + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, collectionName);
            ps.setString(2, toContainmentJsonPath(jsonPath, value));
            org.bind(ps, 3);
            return extractResourceIds(ps);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to find history resources containing value", e);
        }
    }

    @Override
    public List<IResourceStore.IResourceId> findResourceIdsContainingAny(String jsonPath, Collection<String> values) {
        return findContainingAny("resources", jsonPath, values);
    }

    @Override
    public List<IResourceStore.IResourceId> findHistoryResourceIdsContainingAny(String jsonPath, Collection<String> values) {
        return findContainingAny("resources_history", jsonPath, values);
    }

    /**
     * One {@code @?} query whose filter ORs the values, answered from the same
     * {@code jsonb_path_ops} GIN index as the single-value form.
     */
    private List<IResourceStore.IResourceId> findContainingAny(String table, String jsonPath, Collection<String> values) {
        if (values.isEmpty()) {
            return new LinkedList<>();
        }
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT id, version FROM " + table + " WHERE collection_name = ?" + JSONPATH_EXISTS + org.sql();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, collectionName);
            ps.setString(2, toContainmentJsonPathAny(jsonPath, values));
            org.bind(ps, 3);
            return extractResourceIds(ps);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to find resources containing any of the values", e);
        }
    }

    /**
     * {@link #toContainmentJsonPath} for several values:
     * {@code $."a"[*] ? (@ == "x" || @ == "y")}.
     */
    static String toContainmentJsonPathAny(String jsonPath, Collection<String> values) {
        StringBuilder path = new StringBuilder("$");
        for (String segment : sanitizeJsonPath(jsonPath).split("\\.")) {
            if (!segment.isEmpty()) {
                path.append(".\"").append(segment).append("\"[*]");
            }
        }
        path.append(" ? (");
        boolean first = true;
        for (String value : values) {
            if (!first) {
                path.append(" || ");
            }
            path.append("@ == ").append(toJsonStringLiteral(value));
            first = false;
        }
        return path.append(')').toString();
    }

    /**
     * Translate a dot-separated field path plus an expected value into a SQL/JSON
     * path expression.
     * <p>
     * The {@code ->} operator this used to use looks up a LITERAL top-level key, so
     * {@code data->'workflowSteps.config.uri'} matched a key spelled with dots in
     * it — which never exists. The query therefore returned zero rows forever,
     * silently, while MongoDB traversed the same path correctly. Every reverse
     * lookup built on it (cascade-delete reference guards, "which agents use this
     * workflow") was dead on PostgreSQL.
     * <p>
     * Each segment gets a {@code [*]} accessor: in lax mode (the default) that
     * unwraps arrays and wraps scalars, so one expression handles both
     * {@code workflows} (a top-level array of URIs) and
     * {@code workflowSteps[*].config.uri} (a value nested inside an array of
     * objects).
     * <p>
     * The result is passed as a bind parameter ({@code ?::jsonpath}), never
     * concatenated into the SQL, so neither the path nor the value can alter the
     * statement. {@code value} is additionally emitted as a properly escaped JSON
     * string literal so it cannot break out of the jsonpath either — a literal is
     * used rather than a {@code vars} argument because {@code jsonb_path_exists}
     * with vars is not indexable, whereas the {@code @?} operator can use the GIN
     * index.
     */
    static String toContainmentJsonPath(String jsonPath, String value) {
        // the stored document holds the same replacement (see PostgresText); a lookup
        // built from the
        // raw value would not match it, and a NUL in a jsonpath literal is refused by
        // PostgreSQL
        value = PostgresText.text(value);
        StringBuilder path = new StringBuilder("$");
        for (String segment : sanitizeJsonPath(jsonPath).split("\\.")) {
            if (!segment.isEmpty()) {
                path.append(".\"").append(segment).append("\"[*]");
            }
        }
        return path.append(" ? (@ == ").append(toJsonStringLiteral(value)).append(')').toString();
    }

    private static String toJsonStringLiteral(String value) {
        StringBuilder literal = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> literal.append("\\\"");
                case '\\' -> literal.append("\\\\");
                case '\b' -> literal.append("\\b");
                case '\f' -> literal.append("\\f");
                case '\n' -> literal.append("\\n");
                case '\r' -> literal.append("\\r");
                case '\t' -> literal.append("\\t");
                default -> {
                    if (c < 0x20) {
                        literal.append(String.format("\\u%04x", (int) c));
                    } else {
                        literal.append(c);
                    }
                }
            }
        }
        return literal.append('"').toString();
    }

    /**
     * Has PostgreSQL plan this execution for its actual values, so a substring
     * search can use its trigram indexes. The JDBC driver server-prepares a
     * statement it sees repeatedly, and PostgreSQL then reuses one generic plan,
     * which cannot use them; a prepare threshold of 0 sends this statement unnamed,
     * which PostgreSQL always plans for the bound values. Only for this statement,
     * and only once the indexes are ready — see
     * {@link PostgresSubstringSearchIndexes}.
     */
    private static void planPerExecution(PreparedStatement ps) {
        try {
            if (ps.isWrapperFor(PGStatement.class)) {
                ps.unwrap(PGStatement.class).setPrepareThreshold(0);
            }
        } catch (SQLException e) {
            LOGGER.debugf("Could not have the search planned per execution: %s", e.getMessage());
        }
    }

    /**
     * Makes {@code text} literal inside a {@code LIKE … ESCAPE '\'} pattern: the
     * escape character first, then the two wildcards.
     */
    static String escapeLike(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /**
     * Render a dot-separated field path as a JSONB text extraction expression:
     * {@code a} becomes {@code data ->> 'a'}, {@code a.b.c} becomes
     * {@code data -> 'a' -> 'b' ->> 'c'}. The single-segment form is byte-identical
     * to what this class emitted before, so the expression indexes created for
     * those fields still match.
     */
    private static String toTextPathExpression(String field) {
        String[] segments = sanitizeJsonPath(field).split("\\.");
        StringBuilder expression = new StringBuilder("data");
        for (int i = 0; i < segments.length; i++) {
            if (segments[i].isEmpty()) {
                continue;
            }
            expression.append(i == segments.length - 1 ? " ->> '" : " -> '").append(segments[i]).append('\'');
        }
        return expression.toString();
    }

    @Override
    public List<IResourceStore.IResourceId> findResources(IResourceFilter.QueryFilters[] allQueryFilters, String sortField, int skip, int limit) {

        StringBuilder sql = new StringBuilder("SELECT id, version FROM resources WHERE collection_name = ?");
        List<Object> params = new ArrayList<>();
        params.add(collectionName);
        boolean substringSearch = false;

        for (IResourceFilter.QueryFilters queryFilters : allQueryFilters) {
            List<String> clauses = new ArrayList<>();
            for (IResourceFilter.QueryFilter qf : queryFilters.getQueryFilters()) {
                String fieldExpression = toTextPathExpression(qf.getField());
                if (qf.isExact()) {
                    clauses.add(fieldExpression + " = ?");
                    params.add(qf.getFilter().toString());
                } else if (qf.getFilter() instanceof String filterStr) {
                    // Regex filter → POSIX regex match on the JSONB field as text
                    clauses.add(fieldExpression + " ~ ?");
                    params.add(filterStr);
                } else if (qf.getFilter() instanceof IResourceFilter.NotMatching notMatching) {
                    // COALESCE so an absent field counts as "not matching", as it does on
                    // MongoDB: NULL !~ x is NULL, which a WHERE clause treats as false.
                    clauses.add("COALESCE(" + fieldExpression + ", '') !~ ?");
                    params.add(notMatching.pattern());
                } else if (qf.getFilter() instanceof IResourceFilter.Contains contains) {
                    // A literal substring test, not a regex: 1.2-1.5x cheaper per row than
                    // `~`. LIKE rather than strpos(), which measures the same, because a
                    // pg_trgm GIN index serves LIKE and never strpos(). NULL (an absent
                    // field) is not LIKE anything, so it does not match — as on MongoDB.
                    clauses.add(fieldExpression + " LIKE ? ESCAPE '\\'");
                    params.add("%" + escapeLike(contains.text()) + "%");
                    substringSearch = true;
                } else if (qf.getFilter() instanceof IResourceFilter.IdIn idIn) {
                    // The primary key column, whatever field the filter names. A string that
                    // is no UUID could never have been issued — and would fail the cast.
                    clauses.add("id = ANY(?::uuid[])");
                    params.add(idIn.ids().stream().filter(PostgresResourceStorage::isUuid).toArray(String[]::new));
                } else if (qf.getFilter() instanceof IResourceFilter.ContainsIgnoreCase contains) {
                    // The case-insensitive twin: the same escaped pattern, under ILIKE.
                    clauses.add(fieldExpression + " ILIKE ? ESCAPE '\\'");
                    params.add("%" + escapeLike(contains.text()) + "%");
                } else if (qf.getFilter() instanceof Boolean boolVal) {
                    clauses.add("COALESCE((" + fieldExpression + ")::boolean, false) = ?");
                    params.add(boolVal);
                } else {
                    clauses.add(fieldExpression + " = ?");
                    params.add(qf.getFilter().toString());
                }
            }
            String connector = queryFilters.getConnectingType() == IResourceFilter.QueryFilters.ConnectingType.AND ? " AND " : " OR ";
            sql.append(" AND (").append(String.join(connector, clauses)).append(")");
        }
        OrgSql.Predicate org = OrgSql.predicate();
        sql.append(org.sql());

        if (sortField != null) {
            // NULLS LAST: a document without the sort field goes to the end, as on
            // MongoDB, whose descending sort orders a missing field lowest. PostgreSQL's
            // own default for DESC is NULLS FIRST. The field indexes are built in this
            // exact order (createFieldIndex), so the page is still read off the index.
            // id breaks ties, so OFFSET paging over rows sharing a sort value is stable:
            // without it the same row could appear on two pages and another on none.
            // The index still supplies the leading key; PostgreSQL orders the id
            // within each run of equal values with an incremental sort.
            sql.append(" ORDER BY ").append(toTextPathExpression(sortField)).append(" DESC NULLS LAST, id DESC");
        }

        int effectiveLimit = IResourceStorage.resolveLimit(limit);
        sql.append(" LIMIT ").append(effectiveLimit);
        if (skip > 0) {
            sql.append(" OFFSET ").append(skip);
        }

        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            if (substringSearch && substringIndexes != null && substringIndexes.isReady(conn)) {
                planPerExecution(ps);
            }
            for (int i = 0; i < params.size(); i++) {
                Object param = params.get(i);
                if (param instanceof Boolean b) {
                    ps.setBoolean(i + 1, b);
                } else if (param instanceof String[] ids) {
                    ps.setArray(i + 1, conn.createArrayOf("text", ids));
                } else {
                    ps.setString(i + 1, param.toString());
                }
            }
            org.bind(ps, params.size() + 1);
            return extractResourceIds(ps);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to find resources", e);
        }
    }

    private List<IResourceStore.IResourceId> extractResourceIds(PreparedStatement ps) throws SQLException {
        List<IResourceStore.IResourceId> results = new LinkedList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String id = rs.getString("id");
                int version = rs.getInt("version");
                results.add(new IResourceStore.IResourceId() {
                    @Override
                    public String getId() {
                        return id;
                    }
                    @Override
                    public Integer getVersion() {
                        return version;
                    }
                });
            }
        }
        return results;
    }

    private static boolean isUuid(String id) {
        if (id == null) {
            return false;
        }
        try {
            UUID.fromString(id);
            return id.length() == 36;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String sanitizeJsonPath(String path) {
        // Prevent SQL injection in JSON path
        return path.replaceAll("[^a-zA-Z0-9_.]", "");
    }

    @SuppressWarnings("unchecked")
    private Resource checkInternalResource(IResource<?> resource) {
        if (!(resource instanceof PostgresResourceStorage<?>.Resource)) {
            throw new IllegalArgumentException("Resource must be a PostgresResourceStorage.Resource instance");
        }
        return (Resource) resource;
    }

    @SuppressWarnings("unchecked")
    private HistoryResource checkInternalHistoryResource(IHistoryResource<?> resource) {
        if (!(resource instanceof PostgresResourceStorage<?>.HistoryResource)) {
            throw new IllegalArgumentException("HistoryResource must be a PostgresResourceStorage.HistoryResource instance");
        }
        return (HistoryResource) resource;
    }

    // -- Inner classes implementing IResource<T> and IHistoryResource<T> --

    private class Resource implements IResource<T> {
        private final String id;
        private final int version;
        private final String json;

        Resource(String id, int version, String json) {
            this.id = id;
            this.version = version;
            this.json = json;
        }

        @Override
        public String getId() {
            return id;
        }

        @Override
        public Integer getVersion() {
            return version;
        }

        @Override
        public T getData() throws IOException {
            return jsonSerialization.deserialize(json, documentType);
        }

        String getJson() {
            return json;
        }
    }

    private class HistoryResource implements IHistoryResource<T> {
        private final String id;
        private final int version;
        private final String json;
        private final boolean deleted;

        HistoryResource(String id, int version, String json, boolean deleted) {
            this.id = id;
            this.version = version;
            this.json = json;
            this.deleted = deleted;
        }

        @Override
        public String getId() {
            return id;
        }

        @Override
        public Integer getVersion() {
            return version;
        }

        @Override
        public T getData() throws IOException {
            return jsonSerialization.deserialize(json, documentType);
        }

        @Override
        public boolean isDeleted() {
            return deleted;
        }

        String getJson() {
            return json;
        }
    }
}
