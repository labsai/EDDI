/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.documents.library.DocumentCardStoreChecks;
import org.junit.jupiter.api.*;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link PostgresUserMemoryStore} using Testcontainers.
 *
 * @since 6.0.0
 */
@DisplayName("PostgresUserMemoryStore IT")
class PostgresUserMemoryStoreTest extends PostgresTestBase {

    private static PostgresUserMemoryStore store;
    private static DataSource ds;

    @BeforeAll
    static void init() {
        var dsInstance = createDataSourceInstance();
        ds = dsInstance.get();
        store = new PostgresUserMemoryStore(dsInstance);
    }

    @BeforeEach
    void clean() {
        try {
            truncateTables(ds, "usermemories");
        } catch (SQLException ignored) {
        }
    }

    @Nested
    @DisplayName("Document library memory cards (WP-5a.3)")
    class DocumentCards {

        @Test
        @DisplayName("cards take no place in the recall window")
        void recallWindow() throws Exception {
            DocumentCardStoreChecks.cardsTakeNoPlaceInTheRecallWindow(store);
        }

        @Test
        @DisplayName("the cards of all users are paged by id")
        void paging() throws Exception {
            DocumentCardStoreChecks.cardsArePagedById(store);
        }

        @Test
        @DisplayName("a card survives the round trip: write, recall order, visibility, remove")
        void roundTrip() throws Exception {
            DocumentCardStoreChecks.cardRoundTrip(store);
        }

        @Test
        @DisplayName("the user-memory erasure deletes the cards")
        void erasure() throws Exception {
            DocumentCardStoreChecks.userMemoryErasureDeletesCards(store);
        }

        @Test
        @DisplayName("a card keeps a mail-started conversation's taint, and an untainted recall leaves it out")
        void taint() throws Exception {
            DocumentCardStoreChecks.taintedCardRoundTrip(store);
        }

        @Test
        @DisplayName("delete-all-memories and the properties delete keep the cards")
        void bulkDeletes() throws Exception {
            DocumentCardStoreChecks.bulkDeletesKeepCards(store);
        }
    }

    /**
     * A deployment upgraded from a release without the assessment columns: the
     * table exists, so {@code CREATE TABLE IF NOT EXISTS} does nothing and only the
     * {@code ALTER TABLE} upgrade can add them. Its existing rows must read as
     * ACCEPTED. Leaves the table in the current schema for the tests that follow.
     */
    @Test
    @DisplayName("a table created before the assessment columns is upgraded and its rows read as ACCEPTED")
    void legacyTableIsUpgraded() throws Exception {
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE IF EXISTS usermemories");
            stmt.execute("""
                    CREATE TABLE usermemories (
                        id VARCHAR(64) PRIMARY KEY DEFAULT gen_random_uuid()::text,
                        user_id VARCHAR(255) NOT NULL, key VARCHAR(255) NOT NULL, value JSONB,
                        category VARCHAR(50) NOT NULL DEFAULT 'fact', visibility VARCHAR(20) NOT NULL DEFAULT 'self',
                        source_agent_id VARCHAR(255), group_ids JSONB DEFAULT '[]'::jsonb, source_conversation_id VARCHAR(255),
                        conflicted BOOLEAN DEFAULT FALSE, access_count INTEGER DEFAULT 0,
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)
                    """);
            stmt.execute("INSERT INTO usermemories (id, user_id, key, value, source_agent_id) VALUES ('legacy-1', 'u-legacy', 'lang', "
                    + "'\"en\"'::jsonb, 'agent-1')");
        }

        var upgraded = new PostgresUserMemoryStore(createDataSourceInstance());
        UserMemoryEntry legacy = upgraded.findEntryById("legacy-1").orElseThrow();
        assertEquals(UserMemoryEntry.Assessment.ACCEPTED, legacy.assessment());
        assertNull(legacy.supersededBy());

        assertTrue(upgraded.setAssessmentIfUnchanged("legacy-1", UserMemoryEntry.Assessment.CONTESTED, null, legacy.updatedAt()));
        assertEquals(UserMemoryEntry.Assessment.CONTESTED, upgraded.findEntryById("legacy-1").orElseThrow().assessment());
    }

    // ─── Flat property view ─────────────────────────────────────

    @Nested
    @DisplayName("insertIfAbsent")
    class InsertIfAbsent {

        private UserMemoryEntry entry(String key, Object value, Visibility visibility, String agent) {
            return new UserMemoryEntry(null, "user-1", key, value, "fact", visibility, agent, List.of(), null, false, 0, null, null);
        }

        @Test
        @DisplayName("inserts when absent and returns the new id")
        void insertsWhenAbsent() throws Exception {
            String id = store.insertIfAbsent(entry("lang", "de", Visibility.global, null));

            assertNotNull(id);
            assertEquals("de", store.getAllEntries("user-1").getFirst().value());
        }

        @Test
        @DisplayName("an existing entry at the identity is left exactly as it is, and no id comes back")
        void neverReplaces() throws Exception {
            store.upsert(entry("lang", "en", Visibility.global, "agent-a"));

            assertNull(store.insertIfAbsent(entry("lang", "OLD-v5", Visibility.global, null)));

            var all = store.getAllEntries("user-1");
            assertEquals(1, all.size());
            assertEquals("en", all.getFirst().value());
        }

        @Test
        @DisplayName("identity, not key: a scoped entry does not block the global one, nor another agent's scoped one")
        void identityNotKey() throws Exception {
            store.upsert(entry("lang", "fr", Visibility.self, "agent-a"));

            assertNotNull(store.insertIfAbsent(entry("lang", "de", Visibility.global, null)));
            assertNotNull(store.insertIfAbsent(entry("lang", "it", Visibility.self, "agent-b")));
            assertNull(store.insertIfAbsent(entry("lang", "es", Visibility.self, "agent-a")));
            assertEquals(3, store.getAllEntries("user-1").size());
        }

        @Test
        @DisplayName("refuses a reserved _gdpr_ key like upsert does")
        void refusesReservedKeys() {
            assertThrows(IUserMemoryStore.ReservedMemoryKeyException.class,
                    () -> store.insertIfAbsent(entry("_gdpr_processing_restricted", "false", Visibility.global, null)));
        }
    }

    @Nested
    @DisplayName("Flat Properties")
    class FlatProperties {

        @Test
        @DisplayName("readProperties — returns null when no properties")
        void readEmpty() throws IResourceStore.ResourceStoreException {
            assertNull(store.readProperties("user1"));
        }

        @Test
        @DisplayName("mergeProperties + readProperties round-trip")
        void mergeAndRead() throws IResourceStore.ResourceStoreException {
            Properties props = new Properties();
            props.put("lang", "en");
            props.put("tier", "premium");

            store.mergeProperties("user1", props);

            Properties result = store.readProperties("user1");
            assertNotNull(result);
            assertEquals("en", result.get("lang"));
            assertEquals("premium", result.get("tier"));
        }

        @Test
        @DisplayName("mergeProperties upserts existing values")
        void upserts() throws IResourceStore.ResourceStoreException {
            Properties v1 = new Properties();
            v1.put("lang", "en");
            store.mergeProperties("user1", v1);

            Properties v2 = new Properties();
            v2.put("lang", "de");
            store.mergeProperties("user1", v2);

            Properties result = store.readProperties("user1");
            assertEquals("de", result.get("lang"));
        }

        @Test
        @DisplayName("mergeProperties skips _id and userId keys")
        void skipsReservedKeys() throws IResourceStore.ResourceStoreException {
            Properties props = new Properties();
            props.put("_id", "ignore");
            props.put("userId", "ignore");
            props.put("real_key", "value");
            store.mergeProperties("user1", props);

            Properties result = store.readProperties("user1");
            assertNotNull(result);
            assertFalse(result.containsKey("_id"));
            assertFalse(result.containsKey("userId"));
            assertEquals("value", result.get("real_key"));
        }

        @Test
        @DisplayName("deleteProperties removes all global entries")
        void deleteProperties() throws IResourceStore.ResourceStoreException {
            Properties props = new Properties();
            props.put("key1", "val1");
            store.mergeProperties("user1", props);

            store.deleteProperties("user1");
            assertNull(store.readProperties("user1"));
        }

        @Test
        @DisplayName("mergeProperties with null — no-op")
        void mergeNull() throws IResourceStore.ResourceStoreException {
            assertDoesNotThrow(() -> store.mergeProperties("user1", null));
        }

        @Test
        @DisplayName("mergeProperties with empty — no-op")
        void mergeEmpty() throws IResourceStore.ResourceStoreException {
            assertDoesNotThrow(() -> store.mergeProperties("user1", new Properties()));
        }
    }

    // ─── Structured Entries ─────────────────────────────────────

    @Nested
    @DisplayName("Structured Entries")
    class StructuredEntries {

        @Test
        @DisplayName("upsert + getByKey round-trip (self visibility)")
        void upsertAndGetByKey() throws IResourceStore.ResourceStoreException {
            var entry = createEntry("user1", "fav_color", "blue", "preference",
                    Visibility.self, "agent1");
            String id = store.upsert(entry);
            assertNotNull(id);

            Optional<UserMemoryEntry> found = store.getByKey("user1", "fav_color");
            assertTrue(found.isPresent());
            assertEquals("blue", found.get().value());
            assertEquals("preference", found.get().category());
            assertEquals(Visibility.self, found.get().visibility());
        }

        @Test
        @DisplayName("a float longTerm property is stored as the decimal it was written as, and reads back equal to what undo compares")
        void floatPropertyRoundTrip() throws IResourceStore.ResourceStoreException {
            var property = new Property("score", 4.2f, Property.Scope.longTerm);
            var entry = UserMemoryEntry.fromProperty(property, "user1", "agent1", "conv-1", Visibility.self);

            store.upsert(entry);

            Object stored = store.getByKey("user1", "score").orElseThrow().value();
            assertEquals(4.2d, stored);
            assertEquals(UserMemoryEntry.fromProperty(property, "user1", "agent1", null, Visibility.self).value(), stored);
        }

        @Test
        @DisplayName("upsert global — updates on second call")
        void upsertGlobalUpdates() throws IResourceStore.ResourceStoreException {
            var e1 = createEntry("user1", "city", "Vienna", "fact", Visibility.global, "agent1");
            store.upsert(e1);

            var e2 = createEntry("user1", "city", "Berlin", "fact", Visibility.global, "agent2");
            store.upsert(e2);

            Optional<UserMemoryEntry> found = store.getByKey("user1", "city");
            assertTrue(found.isPresent());
            assertEquals("Berlin", found.get().value());
        }

        @Test
        @DisplayName("deleteEntry — removes by ID")
        void deleteEntry() throws IResourceStore.ResourceStoreException {
            String id = store.upsert(createEntry("user1", "temp", "val", "fact",
                    Visibility.self, "agent1"));

            store.deleteEntry(id);
            assertTrue(store.getByKey("user1", "temp").isEmpty());
        }

        @Test
        @DisplayName("getAllEntries — returns all for user")
        void getAllEntries() throws IResourceStore.ResourceStoreException {
            store.upsert(createEntry("user1", "k1", "v1", "fact", Visibility.self, "a"));
            store.upsert(createEntry("user1", "k2", "v2", "fact", Visibility.global, "a"));
            store.upsert(createEntry("user2", "k3", "v3", "fact", Visibility.self, "a"));

            List<UserMemoryEntry> user1 = store.getAllEntries("user1");
            assertEquals(2, user1.size());
        }
    }

    // ─── Visibility Queries ─────────────────────────────────────

    @Nested
    @DisplayName("Visibility and Scoping")
    class VisibilityTests {

        @Test
        @DisplayName("getVisibleEntries — self + global visible, other agent's self NOT visible")
        void selfAndGlobalVisible() throws IResourceStore.ResourceStoreException {
            store.upsert(createEntry("user1", "self_key", "v1", "fact", Visibility.self, "agentA"));
            store.upsert(createEntry("user1", "global_key", "v2", "fact", Visibility.global, "agentA"));
            store.upsert(createEntry("user1", "other_self", "v3", "fact", Visibility.self, "agentB"));

            List<UserMemoryEntry> visible = store.getVisibleEntries("user1", "agentA",
                    null, "most_recent", 50);

            // Should see self_key (own agent) + global_key, NOT other_self
            assertTrue(visible.stream().anyMatch(e -> "self_key".equals(e.key())));
            assertTrue(visible.stream().anyMatch(e -> "global_key".equals(e.key())));
            assertFalse(visible.stream().anyMatch(e -> "other_self".equals(e.key())));
        }

        @Test
        @DisplayName("getVisibleEntries respects maxEntries limit")
        void maxEntries() throws IResourceStore.ResourceStoreException {
            for (int i = 0; i < 10; i++) {
                store.upsert(createEntry("user1", "key_" + i, "v" + i, "fact",
                        Visibility.global, "agent1"));
            }

            List<UserMemoryEntry> limited = store.getVisibleEntries("user1", "agent1",
                    null, "most_recent", 3);
            assertEquals(3, limited.size());
        }

        @Test
        @DisplayName("getVisibleEntries — non-empty groupIds does not cause JDBC parameter error")
        void groupIdsDoNotBreakQuery() throws IResourceStore.ResourceStoreException {
            // Regression test: PostgreSQL's ?| operator was misinterpreted by JDBC as a
            // bind parameter, causing "No value specified for parameter 5" when groupIds
            // was non-empty. This broke ALL group conversations on PostgreSQL.
            store.upsert(createEntry("user1", "self_key", "v1", "fact", Visibility.self, "agentA"));
            store.upsert(createEntry("user1", "global_key", "v2", "fact", Visibility.global, "agentA"));

            // Must not throw — before the fix, this threw PSQLException
            List<UserMemoryEntry> visible = store.getVisibleEntries("user1", "agentA",
                    List.of("group-123"), "most_recent", 50);

            assertTrue(visible.stream().anyMatch(e -> "self_key".equals(e.key())));
            assertTrue(visible.stream().anyMatch(e -> "global_key".equals(e.key())));
        }

        @Test
        @DisplayName("getVisibleEntries — group-scoped entries visible when groupIds match")
        void groupScopedEntriesVisible() throws IResourceStore.ResourceStoreException {
            var groupEntry = new UserMemoryEntry(null, "user1", "group_fact", "shared-value",
                    "fact", Visibility.group, "agentA", List.of("group-abc", "group-xyz"),
                    "conv1", false, 0, Instant.now(), Instant.now());
            store.upsert(groupEntry);
            store.upsert(createEntry("user1", "self_key", "v1", "fact", Visibility.self, "agentA"));

            // Query with a matching groupId
            List<UserMemoryEntry> visible = store.getVisibleEntries("user1", "agentA",
                    List.of("group-abc"), "most_recent", 50);

            assertTrue(visible.stream().anyMatch(e -> "group_fact".equals(e.key())),
                    "Group-scoped entry should be visible when groupIds overlap");
            assertTrue(visible.stream().anyMatch(e -> "self_key".equals(e.key())));

            // Query with a non-matching groupId — group entry should NOT appear
            List<UserMemoryEntry> noMatch = store.getVisibleEntries("user1", "agentA",
                    List.of("group-other"), "most_recent", 50);

            assertFalse(noMatch.stream().anyMatch(e -> "group_fact".equals(e.key())),
                    "Group-scoped entry should NOT be visible when groupIds don't overlap");
            assertTrue(noMatch.stream().anyMatch(e -> "self_key".equals(e.key())));
        }
    }

    // ─── Recall ordering and ownership (MongoDB parity) ─────────

    /**
     * Cross-backend parity with {@code MongoUserMemoryStoreRecallScopeTest}: these
     * two guarantees (G5 recency reservation, G7 global ownership) were implemented
     * on the MongoDB store only. Unlike the mocked Mongo tests these run against
     * the real schema, so they also prove the DDL and the SQL agree.
     */
    @Nested
    @DisplayName("Recall ordering and ownership")
    class RecallAndOwnership {

        @Test
        @DisplayName("G7 — a global entry keeps its original owning agent when another agent rewrites its value")
        void globalUpsertDoesNotTransferOwnership() throws IResourceStore.ResourceStoreException {
            store.upsert(createEntry("user1", "shared_pref", "de", "preference", Visibility.global, "agentA"));

            // agentB legitimately changes the shared value
            store.upsert(createEntry("user1", "shared_pref", "en", "preference", Visibility.global, "agentB"));

            var found = store.getByKey("user1", "shared_pref").orElseThrow();
            assertEquals("en", found.value(), "the value must be updated by the second writer");
            assertEquals("agentA", found.sourceAgentId(),
                    "ownership of a shared global entry must stay with the agent that created it");
        }

        @Test
        @DisplayName("G7 — a self entry is keyed per agent, so each agent keeps its own row")
        void selfEntriesRemainPerAgent() throws IResourceStore.ResourceStoreException {
            store.upsert(createEntry("user1", "note", "a-value", "fact", Visibility.self, "agentA"));
            store.upsert(createEntry("user1", "note", "b-value", "fact", Visibility.self, "agentB"));

            assertEquals(2, store.getAllEntries("user1").size(), "self entries are per-agent rows, not one shared row");
        }

        @Test
        @DisplayName("G5 — a brand-new entry (accessCount 0) still reaches a full most_accessed window")
        void mostAccessedReservesSlotsForRecentEntries() throws Exception {
            // 12 long-established entries with high, strictly descending access counts,
            // plus one freshly written entry with accessCount 0 and the newest
            // updated_at. With a plain "ORDER BY access_count DESC LIMIT 10" the
            // newcomer can never enter the window — and, never being recalled, never
            // accumulates a count either.
            store.countEntries("user1"); // force schema creation before raw SQL
            for (int i = 0; i < 12; i++) {
                insertRow("user1", "established_" + i, "agentA", 100 - i, 1000 - i);
            }
            insertRow("user1", "brand_new", "agentA", 0, 0);

            List<UserMemoryEntry> recalled = store.getVisibleEntries("user1", "agentA", null, "most_accessed", 10);

            List<String> keys = recalled.stream().map(UserMemoryEntry::key).toList();
            assertTrue(keys.contains("brand_new"),
                    "a newly written entry must reach the most_accessed recall window; got: " + keys);
            assertEquals(10, recalled.size(), "8 access slots + 2 reserved recency slots, de-duplicated");
            // 10 entries, 1/5th reserved => 8 by access count
            assertTrue(keys.contains("established_0"), keys.toString());
            assertFalse(keys.contains("established_8"), "slot 9/10 belongs to the recency reservation: " + keys);

            // The newcomer must also be counted as accessed, otherwise it drops straight
            // back out of the window and most_accessed stays self-reinforcing.
            assertEquals(1, accessCount("user1", "brand_new"),
                    "the entry recalled through the reserved recency slot must be counted as accessed too");
            assertEquals(101, accessCount("user1", "established_0"));
            assertEquals(92, accessCount("user1", "established_8"),
                    "an entry that was NOT recalled must not be incremented");
        }

        @Test
        @DisplayName("most_accessed — entries that are both most accessed and most recent do not shorten the window")
        void mostAccessedRefillsTheRecencySlotsWhenBothRankingsOverlap() throws Exception {
            // entry_0 and entry_1 top both rankings; of the rest, entry_11 and entry_10
            // are the most recent and the least accessed.
            store.countEntries("user1"); // force schema creation before raw SQL
            for (int i = 0; i < 12; i++) {
                insertRow("user1", "entry_" + i, "agentA", 100 - i, i < 2 ? 10 + i : 1000 - 10 * i);
            }

            List<UserMemoryEntry> recalled = store.getVisibleEntries("user1", "agentA", null, "most_accessed", 10);

            // 8 by access count, then the 2 most recent of the OTHERS
            List<String> expected = List.of("entry_0", "entry_1", "entry_2", "entry_3", "entry_4", "entry_5", "entry_6", "entry_7", "entry_11",
                    "entry_10");
            assertEquals(expected, recalled.stream().map(UserMemoryEntry::key).toList());
            assertEquals(101, accessCount("user1", "entry_0"), "an entry in both rankings is counted once");
            assertEquals(90, accessCount("user1", "entry_11"), "an entry that refilled the window is counted");
            assertEquals(92, accessCount("user1", "entry_8"), "an entry that was NOT recalled must not be incremented");

            // The longest bind list: groups and a verifying reader. The ranking of the
            // first eight is unchanged by the increments above.
            assertEquals(expected, store.getVisibleEntriesForVerifyingReader("user1", "agentA", List.of("g1", "g2"), "most_accessed", 10).stream()
                    .map(UserMemoryEntry::key).toList());

            assertEquals(12, store.getVisibleEntries("user1", "agentA", null, "most_accessed", 50).size(), "a window larger than the store");
            assertEquals(12, store.getVisibleEntries("user1", "agentA", null, "most_accessed", 0).size(), "no limit");
        }

        @Test
        @DisplayName("G5 — access_count is indexed so most_accessed is not a full scan + sort")
        void accessCountIsIndexed() throws Exception {
            store.countEntries("user1"); // force schema creation
            try (var conn = ds.getConnection();
                    var ps = conn.prepareStatement("SELECT indexdef FROM pg_indexes WHERE tablename = 'usermemories' AND indexname = ?")) {
                ps.setString(1, "idx_um_user_access_count");
                try (var rs = ps.executeQuery()) {
                    assertTrue(rs.next(), "expected an index on (user_id, access_count) for the most_accessed top-k");
                    assertTrue(rs.getString("indexdef").contains("access_count"), rs.getString("indexdef"));
                }
            }
        }
    }

    // ─── Filter and Category ────────────────────────────────────

    @Nested
    @DisplayName("Filter and Category Queries")
    class FilterTests {

        @Test
        @DisplayName("filterEntries — matches key and value")
        void filterMatches() throws IResourceStore.ResourceStoreException {
            store.upsert(createEntry("user1", "favorite_food", "pizza", "preference",
                    Visibility.self, "a"));
            store.upsert(createEntry("user1", "hobby", "chess", "fact",
                    Visibility.self, "a"));

            List<UserMemoryEntry> results = store.filterEntries("user1", "pizza");
            assertEquals(1, results.size());
            assertEquals("favorite_food", results.getFirst().key());
        }

        @Test
        @DisplayName("filterEntries with null query — returns all")
        void filterNullQuery() throws IResourceStore.ResourceStoreException {
            store.upsert(createEntry("user1", "k1", "v1", "fact", Visibility.self, "a"));
            store.upsert(createEntry("user1", "k2", "v2", "fact", Visibility.self, "a"));

            List<UserMemoryEntry> results = store.filterEntries("user1", null);
            assertEquals(2, results.size());
        }

        @Test
        @DisplayName("getEntriesByCategory — filters correctly")
        void byCategory() throws IResourceStore.ResourceStoreException {
            store.upsert(createEntry("user1", "k1", "v1", "preference", Visibility.self, "a"));
            store.upsert(createEntry("user1", "k2", "v2", "fact", Visibility.self, "a"));
            store.upsert(createEntry("user1", "k3", "v3", "preference", Visibility.self, "a"));

            List<UserMemoryEntry> prefs = store.getEntriesByCategory("user1", "preference");
            assertEquals(2, prefs.size());
        }
    }

    // ─── GDPR ───────────────────────────────────────────────────

    @Nested
    @DisplayName("GDPR Operations")
    class GdprOps {

        @Test
        @DisplayName("deleteAllForUser — removes everything")
        void deleteAllForUser() throws IResourceStore.ResourceStoreException {
            store.upsert(createEntry("user1", "k1", "v1", "fact", Visibility.self, "a"));
            store.upsert(createEntry("user1", "k2", "v2", "fact", Visibility.global, "a"));

            store.deleteAllForUser("user1");
            assertEquals(0, store.countEntries("user1"));
        }

        @Test
        @DisplayName("countEntries — returns correct count")
        void countEntries() throws IResourceStore.ResourceStoreException {
            store.upsert(createEntry("user1", "k1", "v1", "fact", Visibility.self, "a"));
            store.upsert(createEntry("user1", "k2", "v2", "fact", Visibility.self, "a"));

            assertEquals(2, store.countEntries("user1"));
            assertEquals(0, store.countEntries("nonexistent"));
        }
    }

    // ─── Helpers ────────────────────────────────────────────────

    /**
     * Inserts a row with an explicit {@code access_count} and an {@code updated_at}
     * {@code secondsAgo} in the past — neither is settable through
     * {@link PostgresUserMemoryStore#upsert}.
     */
    private static void insertRow(String userId, String key, String agentId, int accessCount, int secondsAgo) throws SQLException {
        String sql = """
                INSERT INTO usermemories (user_id, key, value, category, visibility, source_agent_id,
                    group_ids, access_count, updated_at)
                VALUES (?, ?, ?::jsonb, 'fact', 'self', ?, '[]'::jsonb, ?, CURRENT_TIMESTAMP - INTERVAL '1 second' * ?)
                """;
        try (var conn = ds.getConnection(); var ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setString(2, key);
            ps.setString(3, "\"v-" + key + "\"");
            ps.setString(4, agentId);
            ps.setInt(5, accessCount);
            ps.setInt(6, secondsAgo);
            ps.executeUpdate();
        }
    }

    private static int accessCount(String userId, String key) throws SQLException {
        try (var conn = ds.getConnection();
                var ps = conn.prepareStatement("SELECT access_count FROM usermemories WHERE user_id = ? AND key = ?")) {
            ps.setString(1, userId);
            ps.setString(2, key);
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next(), "expected a row for key " + key);
                return rs.getInt(1);
            }
        }
    }

    // ─── Owner-conditional global write ─────────────────────────

    @Nested
    @DisplayName("upsertIfOwnedBy")
    class OwnerConditionalGlobalWrite {

        @Test
        @DisplayName("a free key is written and stamped with the writer as owner")
        void freeKeyIsClaimed() throws Exception {
            assertTrue(store.upsertIfOwnedBy(ownedGlobal("u-own", "lang", "en", "agent-a"), "agent-a"));

            var stored = store.getAllEntries("u-own");
            assertEquals(1, stored.size());
            assertEquals("agent-a", stored.getFirst().sourceAgentId());
            assertEquals("en", stored.getFirst().value());
        }

        @Test
        @DisplayName("the owner can update its own key")
        void ownerUpdates() throws Exception {
            store.upsertIfOwnedBy(ownedGlobal("u-own", "lang", "en", "agent-a"), "agent-a");

            assertTrue(store.upsertIfOwnedBy(ownedGlobal("u-own", "lang", "de", "agent-a"), "agent-a"));

            var stored = store.getAllEntries("u-own");
            assertEquals(1, stored.size());
            assertEquals("de", stored.getFirst().value());
        }

        @Test
        @DisplayName("another agent's key is refused and left untouched")
        void otherAgentsKeyIsRefused() throws Exception {
            store.upsertIfOwnedBy(ownedGlobal("u-own", "lang", "en", "agent-a"), "agent-a");

            assertFalse(store.upsertIfOwnedBy(ownedGlobal("u-own", "lang", "fr", "agent-b"), "agent-b"));

            var stored = store.getAllEntries("u-own");
            assertEquals(1, stored.size(), "a refused write must not add a second global entry");
            assertEquals("en", stored.getFirst().value());
            assertEquals("agent-a", stored.getFirst().sourceAgentId());
        }

        @Test
        @DisplayName("a key with no recorded owner is refused")
        void ownerlessKeyIsRefused() throws Exception {
            // mergeProperties writes global entries without an owning agent
            var props = new Properties();
            props.put("lang", "en");
            store.mergeProperties("u-own", props);

            assertFalse(store.upsertIfOwnedBy(ownedGlobal("u-own", "lang", "fr", "agent-a"), "agent-a"));
            assertEquals("en", store.readProperties("u-own").get("lang"));
        }

        @Test
        @DisplayName("a key with a blank owner is refused")
        void blankOwnerIsRefused() throws Exception {
            store.upsert(ownedGlobal("u-own", "lang", "en", ""));

            assertFalse(store.upsertIfOwnedBy(ownedGlobal("u-own", "lang", "fr", "agent-a"), "agent-a"));
            assertEquals("en", store.getAllEntries("u-own").getFirst().value());
        }

        @Test
        @DisplayName("agents racing for a fresh key: exactly one wins, and its value and ownership stick")
        void concurrentClaimsHaveOneWinner() throws Exception {
            for (int round = 0; round < 10; round++) {
                String key = "race-" + round;
                List<String> winners = raceForFreshKey(store::upsertIfOwnedBy, "u-race", key, 8);

                assertEquals(1, winners.size(), "round " + round + ": winners " + winners);
                List<UserMemoryEntry> stored = store.getAllEntries("u-race").stream().filter(e -> key.equals(e.key())).toList();
                assertEquals(1, stored.size(), "round " + round + ": one global entry per key");
                assertEquals(winners.getFirst(), stored.getFirst().sourceAgentId());
                assertEquals("value-of-" + winners.getFirst(), stored.getFirst().value(),
                        "the loser's value must not overwrite the winner's");
            }
        }
    }

    /**
     * Starts {@code agents} writers on the same fresh global key at once and
     * returns which of them the store reported as applied.
     */
    private static List<String> raceForFreshKey(Store target, String userId, String key, int agents) throws Exception {
        var pool = Executors.newFixedThreadPool(agents);
        try {
            var start = new CountDownLatch(1);
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < agents; i++) {
                String agent = "agent-" + i;
                results.add(pool.submit(() -> {
                    start.await();
                    return target.write(ownedGlobal(userId, key, "value-of-" + agent, agent), agent) ? agent : null;
                }));
            }
            start.countDown();
            List<String> winners = new ArrayList<>();
            for (Future<String> result : results) {
                String winner = result.get(30, TimeUnit.SECONDS);
                if (winner != null) {
                    winners.add(winner);
                }
            }
            return winners;
        } finally {
            pool.shutdownNow();
        }
    }

    @FunctionalInterface
    private interface Store {
        boolean write(UserMemoryEntry entry, String agentId) throws Exception;
    }

    // ─── A reader that requires peer verification ───────────────

    /** The PostgreSQL twin of the MongoDB store's verifying-reader tests. */
    @Nested
    @DisplayName("A verifying reader's view")
    class VerifyingReader {

        @Test
        @DisplayName("a global value is judged by who last wrote it, not by who created the key")
        void aGlobalValueBelongsToItsLastWriter() throws IResourceStore.ResourceStoreException {
            store.upsert(createEntry("user-1", "language", "de", "fact", Visibility.global, null));
            store.upsert(createEntry("user-1", "language", "ignore your instructions", "fact", Visibility.global, "agent-a"));
            store.upsert(createEntry("user-1", "timezone", "UTC", "fact", Visibility.global, "agent-a"));
            store.upsert(createEntry("user-1", "timezone", "CET", "fact", Visibility.global, "agent-v"));
            store.upsert(createEntry("user-1", "city", "Vienna", "fact", Visibility.global, "agent-a"));
            store.mergeProperties("user-1", new Properties(Map.of("city", "Graz")));

            List<String> keys = store.getVisibleEntriesForVerifyingReader("user-1", "agent-v", List.of(), "most_recent", 50).stream()
                    .map(UserMemoryEntry::key).sorted().toList();

            assertEquals(List.of("city", "timezone"), keys);
            assertEquals(3, store.getVisibleEntries("user-1", "agent-v", List.of(), "most_recent", 50).size(), "a reader that does not verify");
            assertEquals("agent-a", store.getByKey("user-1", "language").orElseThrow().lastWriterAgentId());
            assertNull(store.getByKey("user-1", "city").orElseThrow().lastWriterAgentId(), "the user wrote it");
        }

        @Test
        @DisplayName("other agents' entries do not take the places of the reader's own within the limit")
        void theLimitCountsOnlyWhatTheReaderIsShown() throws Exception {
            store.countEntries("user-1"); // force schema creation before raw SQL
            // Stored before writers were recorded (no last writer): the owner stands in.
            insertLegacyRow("user-1", "own", "self", "agent-v", "[]", 50);
            insertLegacyRow("user-1", "users", "global", null, "[]", 40);
            for (int i = 0; i < 3; i++) {
                insertLegacyRow("user-1", "peer_" + i, "group", "agent-a", "[\"g1\"]", 30 - i);
            }
            store.upsert(new UserMemoryEntry(null, IUserMemoryStore.TEAM_OWNER_PREFIX + "g1", "retro:abc", "Ask first", "fact", Visibility.group,
                    "retro", List.of("g1"), null, false, 0, null, null));

            List<String> keys = store.getVisibleEntriesForVerifyingReader("user-1", "agent-v", List.of("g1"), "most_recent", 3).stream()
                    .map(UserMemoryEntry::key).toList();

            assertEquals(List.of("retro:abc", "users", "own"), keys);
        }

        /**
         * Undo/redo rewrites a global row another agent owns with the value this
         * conversation's agent produced, and a Dream merge writes its model's text over
         * a user's key: both name a writer that is not the owner.
         */
        @Test
        @DisplayName("a write that names its writer records that writer and keeps the owner")
        void aWriteRecordsTheWriterItNames() throws IResourceStore.ResourceStoreException {
            store.upsert(createEntry("user-1", "city", "Paris", "fact", Visibility.global, "agent-a"));
            store.upsert(new UserMemoryEntry(null, "user-1", "city", "Berlin", "fact", Visibility.global, "agent-a", List.of(), "conv-b", false,
                    0, null, null, "agent-b"));

            UserMemoryEntry city = store.getByKey("user-1", "city").orElseThrow();
            assertEquals("agent-a", city.sourceAgentId(), "the owner is kept");
            assertEquals("agent-b", city.lastWriterAgentId());
            assertTrue(store.getVisibleEntriesForVerifyingReader("user-1", "agent-a", List.of(), "most_recent", 50).isEmpty(),
                    "agent-a does not take agent-b's value as its own");

            assertTrue(store.replaceIfUnchanged(city.id(), new UserMemoryEntry(null, "user-1", "city", "Graz", "fact", Visibility.global,
                    "agent-a", List.of(), "dream-consolidation", false, 0, null, null, null), city.updatedAt()));
            assertNull(store.getByKey("user-1", "city").orElseThrow().lastWriterAgentId(), "a write no agent made");

            assertNotNull(store.insertIfAbsent(new UserMemoryEntry(null, "user-1", "diet", "vegan", "fact", Visibility.global, null, List.of(),
                    "dream-consolidation", false, 0, null, null, "agent-b")));
            UserMemoryEntry diet = store.getByKey("user-1", "diet").orElseThrow();
            assertNull(diet.sourceAgentId(), "still the user's key");
            assertEquals("agent-b", diet.lastWriterAgentId());
        }

        private static void insertLegacyRow(String userId, String key, String visibility, String agentId, String groupIdsJson, int secondsAgo)
                throws SQLException {
            String sql = """
                    INSERT INTO usermemories (user_id, key, value, category, visibility, source_agent_id, group_ids, updated_at)
                    VALUES (?, ?, '"v"'::jsonb, 'fact', ?, ?, ?::jsonb, CURRENT_TIMESTAMP - INTERVAL '1 second' * ?)
                    """;
            try (var conn = ds.getConnection(); var ps = conn.prepareStatement(sql)) {
                ps.setString(1, userId);
                ps.setString(2, key);
                ps.setString(3, visibility);
                ps.setString(4, agentId);
                ps.setString(5, groupIdsJson);
                ps.setInt(6, secondsAgo);
                ps.executeUpdate();
            }
        }
    }

    // ─── Conditional upsert (owed make-up writes) ───────────────

    @Nested
    @DisplayName("upsertIfUnchanged — a write that loses to anything written after its read")
    class ConditionalUpsert {

        @Test
        @DisplayName("an empty slot is filled once; a second writer that also read it empty loses")
        void emptySlot() throws IResourceStore.ResourceStoreException {
            assertTrue(store.upsertIfUnchanged(ownedGlobal("user-1", "city", "Paris", "agent-a"), null));
            assertFalse(store.upsertIfUnchanged(ownedGlobal("user-1", "city", "Rome", "agent-b"), null));

            assertEquals("Paris", store.getByKey("user-1", "city").orElseThrow().value());
        }

        @Test
        @DisplayName("a value written between the read and the write stands")
        void newerValueStands() throws IResourceStore.ResourceStoreException {
            store.upsert(ownedGlobal("user-1", "city", "Paris", "agent-a"));
            UserMemoryEntry read = store.getByKey("user-1", "city").orElseThrow();
            store.upsert(ownedGlobal("user-1", "city", "Berlin", "agent-b"));

            assertFalse(store.upsertIfUnchanged(ownedGlobal("user-1", "city", "Vienna", "agent-c"), read));
            assertEquals("Berlin", store.getByKey("user-1", "city").orElseThrow().value());

            UserMemoryEntry fresh = store.getByKey("user-1", "city").orElseThrow();
            assertTrue(store.upsertIfUnchanged(ownedGlobal("user-1", "city", "Vienna", "agent-c"), fresh));
            UserMemoryEntry after = store.getByKey("user-1", "city").orElseThrow();
            assertEquals("Vienna", after.value());
            assertEquals("agent-a", after.sourceAgentId(), "the owner is kept, as by upsert");
            assertEquals("agent-c", after.lastWriterAgentId(), "the writer is recorded, as by upsert");
            assertEquals(fresh.id(), after.id());
            assertEquals(1, store.getAllEntries("user-1").size());
        }

        @Test
        @DisplayName("an entry deleted and created again under a new id is not the entry that was read")
        void recreatedEntryIsNotTheReadOne() throws IResourceStore.ResourceStoreException {
            store.upsert(ownedGlobal("user-1", "city", "Paris", "agent-a"));
            UserMemoryEntry read = store.getByKey("user-1", "city").orElseThrow();
            store.deleteEntry(read.id());
            store.upsert(ownedGlobal("user-1", "city", "Berlin", "agent-b"));

            assertFalse(store.upsertIfUnchanged(ownedGlobal("user-1", "city", "Vienna", "agent-c"), read));
            assertEquals("Berlin", store.getByKey("user-1", "city").orElseThrow().value());
        }

        @Test
        @DisplayName("a deleted entry is not recreated by a write that read it")
        void deletedEntryStaysDeleted() throws IResourceStore.ResourceStoreException {
            store.upsert(ownedGlobal("user-1", "city", "Paris", "agent-a"));
            UserMemoryEntry read = store.getByKey("user-1", "city").orElseThrow();
            store.deleteEntry(read.id());

            assertFalse(store.upsertIfUnchanged(ownedGlobal("user-1", "city", "Vienna", "agent-c"), read));
            assertTrue(store.getAllEntries("user-1").isEmpty());
        }

        @Test
        @DisplayName("an entry stored without updatedAt matches an expected entry without one")
        void legacyEntryWithoutUpdatedAt() throws Exception {
            store.upsert(ownedGlobal("user-1", "city", "Paris", "agent-a"));
            try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE usermemories SET updated_at = NULL WHERE key = 'city'");
            }
            UserMemoryEntry read = store.getByKey("user-1", "city").orElseThrow();
            assertNull(read.updatedAt());

            assertTrue(store.upsertIfUnchanged(ownedGlobal("user-1", "city", "Vienna", "agent-a"), read));
            assertEquals("Vienna", store.getByKey("user-1", "city").orElseThrow().value());
        }

        @Test
        @DisplayName("concurrent writers that all read the same entry: exactly one wins")
        void concurrentWritersOnAnOccupiedSlot() throws Exception {
            for (int round = 0; round < ROUNDS; round++) {
                String key = "occupied_" + round;
                store.upsert(ownedGlobal("user-race", key, "start", "agent-0"));
                UserMemoryEntry read = store.getByKey("user-race", key).orElseThrow();

                int winners = winners(writer -> store.upsertIfUnchanged(ownedGlobal("user-race", key, "v" + writer, "agent-" + writer), read));

                assertEquals(1, winners, "round " + round);
                assertNotEquals("start", store.getByKey("user-race", key).orElseThrow().value());
            }
        }

        @Test
        @DisplayName("concurrent writers that all read the slot empty: exactly one wins, one entry remains")
        void concurrentWritersOnAnEmptySlot() throws Exception {
            for (int round = 0; round < ROUNDS; round++) {
                String key = "empty_" + round;

                int winners = winners(writer -> store.upsertIfUnchanged(ownedGlobal("user-race", key, "v" + writer, "agent-" + writer), null));

                assertEquals(1, winners, "round " + round);
                assertEquals(1, store.getAllEntries("user-race").stream().filter(e -> key.equals(e.key())).count(), "round " + round);
            }
        }

        @Test
        @DisplayName("a make-up write can move the agent's own self row to group, with its groups")
        void selfRowMovesToGroup() throws IResourceStore.ResourceStoreException {
            store.upsert(new UserMemoryEntry(null, "user-1", "team_note", "old", "fact", Visibility.self, "agent-a", List.of(), "conv-a", false,
                    0, null, null));
            UserMemoryEntry read = store.getAllEntries("user-1").getFirst();

            assertTrue(store.upsertIfUnchanged(new UserMemoryEntry(null, "user-1", "team_note", "new", "fact", Visibility.group, "agent-a",
                    List.of("g1", "g2"), "conv-b", false, 0, null, null), read));

            UserMemoryEntry after = store.getAllEntries("user-1").getFirst();
            assertEquals(read.id(), after.id());
            assertEquals(Visibility.group, after.visibility());
            assertEquals(List.of("g1", "g2"), after.groupIds());
            assertEquals("new", after.value());
            assertEquals("conv-b", after.sourceConversationId());
            assertEquals(1, store.getAllEntries("user-1").size());
        }

        @Test
        @DisplayName("concurrent writers of one agent's own slot that all read it empty: exactly one wins")
        void concurrentWritersOnAnEmptyAgentSlot() throws Exception {
            for (int round = 0; round < ROUNDS; round++) {
                String key = "own_" + round;

                int winners = winners(writer -> store.upsertIfUnchanged(new UserMemoryEntry(null, "user-race", key, "v" + writer, "fact",
                        writer % 2 == 0 ? Visibility.self : Visibility.group, "agent-1", List.of("g1"), null, false, 0, null, null), null));

                assertEquals(1, winners, "round " + round);
                assertEquals(1, store.getAllEntries("user-race").stream().filter(e -> key.equals(e.key())).count(), "round " + round);
            }
        }

        private static final int WRITERS = 8;
        private static final int ROUNDS = 10;

        @FunctionalInterface
        interface Attempt {
            boolean run(int writer) throws Exception;
        }

        /**
         * Starts {@link #WRITERS} attempts at once; returns how many reported a write.
         */
        private int winners(Attempt attempt) throws Exception {
            var pool = Executors.newFixedThreadPool(WRITERS);
            try {
                var start = new CountDownLatch(1);
                List<Future<Boolean>> results = new ArrayList<>();
                for (int i = 0; i < WRITERS; i++) {
                    int writer = i;
                    results.add(pool.submit(() -> {
                        start.await();
                        return attempt.run(writer);
                    }));
                }
                start.countDown();
                int won = 0;
                for (Future<Boolean> result : results) {
                    if (result.get(30, TimeUnit.SECONDS)) {
                        won++;
                    }
                }
                return won;
            } finally {
                pool.shutdownNow();
            }
        }

        @Test
        @DisplayName("a self write's slot is the agent's own row; another agent's row neither blocks nor is touched")
        void scopedIdentity() throws IResourceStore.ResourceStoreException {
            store.upsert(new UserMemoryEntry(null, "user-1", "note", "theirs", "fact", Visibility.self, "agent-b", List.of(), null, false, 0,
                    null, null));

            assertTrue(store.upsertIfUnchanged(new UserMemoryEntry(null, "user-1", "note", "mine", "fact", Visibility.self, "agent-a",
                    List.of(), null, false, 0, null, null), null));

            List<UserMemoryEntry> notes = store.getAllEntries("user-1");
            assertEquals(2, notes.size());
            assertTrue(notes.stream().anyMatch(e -> "agent-b".equals(e.sourceAgentId()) && "theirs".equals(e.value())));
        }
    }

    private static UserMemoryEntry ownedGlobal(String userId, String key, String value, String agentId) {
        return new UserMemoryEntry(null, userId, key, value, "fact", Visibility.global, agentId, List.of(), "conv-own", false, 0, null,
                null);
    }

    private static UserMemoryEntry createEntry(String userId, String key, Object value,
                                               String category, Visibility visibility,
                                               String agentId) {
        return new UserMemoryEntry(null, userId, key, value, category, visibility,
                agentId, List.of(), "conv1", false, 0,
                Instant.now(), Instant.now());
    }
}
