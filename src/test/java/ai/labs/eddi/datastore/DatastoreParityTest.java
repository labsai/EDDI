/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry.Assessment;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.mongo.MongoUserMemoryStore;
import ai.labs.eddi.datastore.mongo.MongoResourceStorage;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.mongo.codec.JacksonProvider;
import ai.labs.eddi.datastore.postgres.PostgresConversationMemoryStore;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorage;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.postgres.PostgresUserMemoryStore;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import java.time.Instant;
import org.bson.codecs.configuration.CodecRegistries;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The same store contract, run against a real MongoDB and a real PostgreSQL.
 *
 * <p>
 * Each case here is a place where the two backends answered the same request
 * differently, found by running one 170-check live suite against both: unknown
 * and malformed ids (PostgreSQL 500 where MongoDB said 404), user-memory search
 * (PostgreSQL matched the value's JSON text), and the position of documents
 * that lack the sort field (first on PostgreSQL, last on MongoDB). Unit tests
 * pin each implementation; this pins that they agree — a new divergence fails
 * here, on both rows of a parameterised case, instead of in production on one.
 * </p>
 */
@DisplayName("Datastore parity — MongoDB and PostgreSQL answer alike")
class DatastoreParityTest extends MongoTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();

    static Stream<Arguments> resourceStorages() {
        Supplier<IResourceStorage<Map<String, Object>>> mongo = () -> new MongoResourceStorage<>(getDatabase(), "parity" + SEQ.incrementAndGet(),
                documentBuilder, mapType());
        Supplier<IResourceStorage<Map<String, Object>>> postgres = () -> new PostgresResourceStorage<>(
                PostgresTestBase.createDataSourceInstance().get(), "parity" + SEQ.incrementAndGet(), jsonSerialization, mapType());
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    static Stream<Arguments> conversationStores() {
        // The production codec registry (PersistenceModule) maps the snapshot type; the
        // shared test client only has the driver defaults.
        Supplier<IConversationMemoryStore> mongo = () -> new ConversationMemoryStore(getDatabase().withCodecRegistry(
                CodecRegistries.fromRegistries(getDatabase().getCodecRegistry(),
                        CodecRegistries.fromProviders(new JacksonProvider(objectMapper)))));
        Supplier<IConversationMemoryStore> postgres = () -> new PostgresConversationMemoryStore(PostgresTestBase.createDataSourceInstance(),
                jsonSerialization);
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    static Stream<Arguments> userMemoryStores() {
        Supplier<IUserMemoryStore> mongo = () -> new MongoUserMemoryStore(getDatabase());
        Supplier<IUserMemoryStore> postgres = () -> new PostgresUserMemoryStore(PostgresTestBase.createDataSourceInstance());
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> mapType() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }

    /**
     * Unknown on both, malformed on both, and each backend's native id on the
     * other.
     */
    private static final List<String> FOREIGN_OR_MALFORMED_IDS = List.of("000000000000000000000000", "00000000-0000-4000-8000-000000000000",
            "------------------", "xyz");

    // ─── ids ────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("resourceStorages")
    @DisplayName("resource storage: an unknown, foreign or malformed id is simply not found")
    void resourceStorageUnknownIds(String backend, Supplier<IResourceStorage<Map<String, Object>>> factory) throws Exception {
        var storage = factory.get();
        storage.store(storage.newResource(new HashMap<>(Map.of("name", "present"))));

        for (String id : FOREIGN_OR_MALFORMED_IDS) {
            assertNull(storage.read(id, 1), backend + " read " + id);
            assertNull(storage.readHistory(id, 1), backend + " readHistory " + id);
            assertNull(storage.readHistoryLatest(id), backend + " readHistoryLatest " + id);
            assertEquals(-1, storage.getCurrentVersion(id), backend + " getCurrentVersion " + id);
            storage.remove(id);
            storage.removeAllPermanently(id);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("conversation memory: an unknown, foreign or malformed id is simply not found")
    void conversationUnknownIds(String backend, Supplier<IConversationMemoryStore> factory) throws Exception {
        var store = factory.get();
        for (String id : FOREIGN_OR_MALFORMED_IDS) {
            assertNull(store.loadConversationMemorySnapshot(id), backend + " load " + id);
            assertNull(store.getConversationState(id), backend + " state " + id);
            assertEquals(new IConversationMemoryStore.StateAndRevision(null, null), store.getStateAndRevision(id), backend + " state+revision " + id);
            store.deleteConversationMemorySnapshot(id);
        }
    }

    // ─── soft delete ────────────────────────────────────────────

    /**
     * A soft delete removes the current row on both backends, so the current
     * version is gone; the deleted version is still the newest, and audit
     * verification reads a key revocation from it.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("resourceStorages")
    @DisplayName("soft delete: the deleted version is still the newest; a permanent delete leaves none")
    void theNewestVersionSurvivesASoftDelete(String backend, Supplier<IResourceStorage<Map<String, Object>>> factory) throws Exception {
        var store = new HistorizedResourceStore<>(factory.get());
        String id = store.create(new HashMap<>(Map.of("name", "first"))).getId();
        store.update(id, 1, new HashMap<>(Map.of("name", "second")));
        store.delete(id, 2);

        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.getCurrentResourceId(id), backend);
        assertEquals(2, store.getNewestVersionIncludingDeleted(id), backend);
        assertEquals("second", store.readIncludingDeleted(id, 2).get("name"), backend);

        store.deleteAllPermanently(id);
        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.getNewestVersionIncludingDeleted(id), backend);
    }

    /**
     * Finishing a partial permanent delete: the history goes only while the id has
     * no current version, and a current version is never removed.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("resourceStorages")
    @DisplayName("history-only removal: refused while a current version exists, done once it is gone")
    void historyIsRemovedOnlyWithoutACurrentVersion(String backend, Supplier<IResourceStorage<Map<String, Object>>> factory) throws Exception {
        var storage = factory.get();
        var store = new HistorizedResourceStore<>(storage);
        String id = store.create(new HashMap<>(Map.of("name", "first"))).getId();
        store.update(id, 1, new HashMap<>(Map.of("name", "second")));

        assertFalse(store.deleteHistoryIfNoCurrentVersion(id), backend + ": a current version refuses the removal");
        assertTrue(store.hasCurrentVersionOnPrimary(id), backend);
        assertEquals(2, storage.getCurrentVersion(id), backend + ": the current version is untouched");
        assertNotNull(storage.readHistory(id, 1), backend + ": and so is the history");

        // The first step of a permanent delete went through, the second did not.
        storage.remove(id);
        assertFalse(store.hasCurrentVersionOnPrimary(id), backend);
        assertTrue(store.deleteHistoryIfNoCurrentVersion(id), backend);
        assertNull(storage.readHistoryLatest(id), backend + ": no history left");
        assertTrue(store.deleteHistoryIfNoCurrentVersion(id), backend + ": idempotent");

        for (String unknown : FOREIGN_OR_MALFORMED_IDS) {
            assertTrue(storage.removeHistoryIfNoCurrentVersion(unknown), backend + " " + unknown);
        }
    }

    // ─── sort order ─────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("resourceStorages")
    @DisplayName("descending sort: a document without the sort field comes last")
    void documentsWithoutTheSortFieldComeLast(String backend, Supplier<IResourceStorage<Map<String, Object>>> factory) throws Exception {
        var storage = factory.get();
        String missing = store(storage, Map.of("name", "no timestamp"));
        String older = store(storage, Map.of("name", "older", "lastModifiedOn", "2026-01-01T00:00:00Z"));
        String newer = store(storage, Map.of("name", "newer", "lastModifiedOn", "2026-06-01T00:00:00Z"));

        // No filter groups at all: "everything" on both (MongoDB used to reject the
        // empty $and).
        var page = storage.findResources(new IResourceFilter.QueryFilters[0], "lastModifiedOn", 0, 10);

        assertEquals(List.of(newer, older, missing), page.stream().map(IResourceStore.IResourceId::getId).toList(), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("resourceStorages")
    @DisplayName("history removal of a resource that stays: the current version is not touched")
    void historyIsRemovedOnItsOwn(String backend, Supplier<IResourceStorage<Map<String, Object>>> factory) throws Exception {
        var storage = factory.get();
        var store = new HistorizedResourceStore<>(storage);
        String id = store.create(new HashMap<>(Map.of("name", "first"))).getId();
        store.update(id, 1, new HashMap<>(Map.of("name", "second")));

        storage.removeHistory(id);

        assertNull(storage.readHistoryLatest(id), backend);
        assertEquals(2, storage.getCurrentVersion(id), backend);
        for (String unknown : FOREIGN_OR_MALFORMED_IDS) {
            storage.removeHistory(unknown);
        }
    }

    private static String store(IResourceStorage<Map<String, Object>> storage, Map<String, Object> content) throws Exception {
        var resource = storage.newResource(new HashMap<>(content));
        storage.store(resource);
        return resource.getId();
    }

    // ─── user-memory search ─────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("userMemoryStores")
    @DisplayName("user-memory search matches keys, string values and string array elements — nothing else")
    void userMemorySearchSemantics(String backend, Supplier<IUserMemoryStore> factory) throws Exception {
        var store = factory.get();
        String user = "parity-user-" + UUID.randomUUID();
        store.upsert(entry(user, "favourite_food", "Pizza"));
        store.upsert(entry(user, "subscribed", true));
        store.upsert(entry(user, "age", 42));
        store.upsert(entry(user, "address", Map.of("street", "Main", "zipcode", "1010")));
        store.upsert(entry(user, "hobbies", List.of("Chess", "Go")));

        assertEquals(List.of("favourite_food"), keys(store.filterEntries(user, "pizza")), backend + ": a string value, any case");
        assertEquals(List.of("hobbies"), keys(store.filterEntries(user, "chess")), backend + ": a string array element");
        assertEquals(List.of("address"), keys(store.filterEntries(user, "address")), backend + ": a key");
        assertEquals(List.of(), keys(store.filterEntries(user, "true")), backend + ": a boolean value is not text");
        assertEquals(List.of(), keys(store.filterEntries(user, "42")), backend + ": a number value is not text");
        assertEquals(List.of(), keys(store.filterEntries(user, "zipcode")), backend + ": an object value's field names are not content");
        assertEquals(List.of(), keys(store.filterEntries(user, "main")), backend + ": nor are its values");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("userMemoryStores")
    @DisplayName("user-memory search returns at most MAX_FILTER_RESULTS entries")
    void userMemorySearchIsCapped(String backend, Supplier<IUserMemoryStore> factory) throws Exception {
        var store = factory.get();
        String user = "parity-cap-" + UUID.randomUUID();
        for (int i = 0; i < IUserMemoryStore.MAX_FILTER_RESULTS + 5; i++) {
            store.upsert(entry(user, "note_" + i, "same word"));
        }

        assertEquals(IUserMemoryStore.MAX_FILTER_RESULTS, store.filterEntries(user, "word").size(), backend);
    }

    // ─── user-memory assessment ─────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("userMemoryStores")
    @DisplayName("user-memory assessment: a new entry is ACCEPTED, and a compare-and-set marks it without touching updatedAt")
    void userMemoryAssessmentRoundTrip(String backend, Supplier<IUserMemoryStore> factory) throws Exception {
        var store = factory.get();
        String user = "parity-assess-" + UUID.randomUUID();
        String id = store.upsert(entry(user, "language", "English"));
        UserMemoryEntry stored = store.findEntryById(id).orElseThrow();
        assertEquals(Assessment.ACCEPTED, stored.assessment(), backend);
        assertNull(stored.supersededBy(), backend);

        assertTrue(store.setAssessmentIfUnchanged(id, Assessment.SUPERSEDED, "other-id", stored.updatedAt()), backend);
        UserMemoryEntry superseded = store.findEntryById(id).orElseThrow();
        assertEquals(Assessment.SUPERSEDED, superseded.assessment(), backend);
        assertEquals("other-id", superseded.supersededBy(), backend);
        assertEquals(stored.updatedAt(), superseded.updatedAt(), backend + ": an assessment is not a write of the fact");
        assertEquals("English", superseded.value(), backend);

        assertTrue(store.setAssessmentIfUnchanged(id, Assessment.CONTESTED, "ignored", stored.updatedAt()), backend);
        UserMemoryEntry contested = store.findEntryById(id).orElseThrow();
        assertEquals(Assessment.CONTESTED, contested.assessment(), backend);
        assertNull(contested.supersededBy(), backend + ": only a SUPERSEDED entry keeps a pointer");
        assertTrue(contested.conflicted(), backend + ": conflicted mirrors CONTESTED");
        assertTrue(store.getAllEntries(user).getFirst().conflicted(), backend + ": and reads back through every loader");
        assertEquals(Assessment.CONTESTED, store.getVisibleEntries(user, "parity-agent", List.of(), "most_recent", 10).getFirst().assessment(),
                backend);
        assertEquals(Assessment.CONTESTED, store.filterEntries(user, "").getFirst().assessment(), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("userMemoryStores")
    @DisplayName("user-memory assessment: the compare-and-set loses to a write made since the read")
    void userMemoryAssessmentLosesToANewerWrite(String backend, Supplier<IUserMemoryStore> factory) throws Exception {
        var store = factory.get();
        String user = "parity-assess-cas-" + UUID.randomUUID();
        String id = store.upsert(entry(user, "language", "English"));
        UserMemoryEntry read = store.findEntryById(id).orElseThrow();
        Thread.sleep(5);
        store.upsert(entry(user, "language", "German"));

        assertFalse(store.setAssessmentIfUnchanged(id, Assessment.CONTESTED, null, read.updatedAt()), backend);
        assertEquals(Assessment.ACCEPTED, store.findEntryById(id).orElseThrow().assessment(), backend);
        assertFalse(store.setAssessmentIfUnchanged("000000000000000000000000", Assessment.CONTESTED, null, null), backend + ": unknown id");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("userMemoryStores")
    @DisplayName("user-memory copy: insertCopyIfAbsent keeps assessment, link, count and times, and never overwrites")
    void userMemoryCopyKeepsTheAssessment(String backend, Supplier<IUserMemoryStore> factory) throws Exception {
        var store = factory.get();
        String user = "parity-copy-" + UUID.randomUUID();
        Instant created = Instant.parse("2026-01-01T10:00:00Z");
        Instant updated = Instant.parse("2026-02-01T10:00:00Z");
        for (Visibility visibility : List.of(Visibility.self, Visibility.global)) {
            var superseded = new UserMemoryEntry(null, user, "city", "Graz", "fact", visibility, "parity-agent", List.of(), "conv-1", false, 7,
                    created, updated, Assessment.SUPERSEDED, "new-id", List.of("s1"), "parity-agent", "email");

            UserMemoryEntry read = store.findEntryById(store.insertCopyIfAbsent(superseded)).orElseThrow();

            assertEquals(Assessment.SUPERSEDED, read.assessment(), backend);
            assertEquals("new-id", read.supersededBy(), backend);
            assertEquals(7, read.accessCount(), backend);
            assertEquals(created, read.createdAt(), backend);
            assertEquals(updated, read.updatedAt(), backend);
            assertEquals("email", read.origin(), backend);
            assertEquals(List.of("s1"), read.sourceEntryIds(), backend);
            assertNull(store.insertCopyIfAbsent(superseded.withAssessment(Assessment.ACCEPTED, null)), backend + ": the place is taken");
            assertEquals(Assessment.SUPERSEDED, store.findEntryById(read.id()).orElseThrow().assessment(), backend);
        }

        var contested = store.findEntryById(
                store.insertCopyIfAbsent(entry(user, "diet", "vegan").withAssessment(Assessment.CONTESTED, null))).orElseThrow();
        assertEquals(Assessment.CONTESTED, contested.assessment(), backend);
        assertTrue(contested.conflicted(), backend);
        assertNotNull(contested.updatedAt(), backend + ": a missing time is the time of the copy");
        assertThrows(IllegalArgumentException.class, () -> store.insertCopyIfAbsent(entry(user, "_gdpr_processing_restricted", "x")), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("userMemoryStores")
    @DisplayName("user-memory assessment: rewriting a key — upsert or flat property merge — resolves its contest")
    void userMemoryRewriteResolves(String backend, Supplier<IUserMemoryStore> factory) throws Exception {
        var store = factory.get();
        String user = "parity-assess-rewrite-" + UUID.randomUUID();
        String id = store.upsert(entry(user, "language", "English"));
        store.setAssessmentIfUnchanged(id, Assessment.CONTESTED, null, store.findEntryById(id).orElseThrow().updatedAt());

        store.upsert(entry(user, "language", "English"));
        UserMemoryEntry rewritten = store.findEntryById(id).orElseThrow();
        assertEquals(Assessment.ACCEPTED, rewritten.assessment(), backend);
        assertFalse(rewritten.conflicted(), backend);

        var global = new UserMemoryEntry(null, user, "city", "Vienna", "fact", Visibility.global, "parity-agent", List.of(), null, false, 0, null,
                null);
        String globalId = store.upsert(global);
        store.setAssessmentIfUnchanged(globalId, Assessment.SUPERSEDED, id, store.findEntryById(globalId).orElseThrow().updatedAt());
        var props = new Properties();
        props.put("city", "Graz");
        store.mergeProperties(user, props);
        UserMemoryEntry merged = store.findEntryById(globalId).orElseThrow();
        assertEquals(Assessment.ACCEPTED, merged.assessment(), backend);
        assertNull(merged.supersededBy(), backend);
    }

    // ─── user-memory provenance ─────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("userMemoryStores")
    @DisplayName("user-memory provenance: sourceEntryIds round-trips through insertIfAbsent, upsert, replaceIfUnchanged and the assessment")
    void userMemorySourceEntryIdsRoundTrip(String backend, Supplier<IUserMemoryStore> factory) throws Exception {
        var store = factory.get();
        String user = "parity-sources-" + UUID.randomUUID();
        assertEquals(List.of(), store.findEntryById(store.upsert(entry(user, "plain", "x"))).orElseThrow().sourceEntryIds(),
                backend + ": an ordinary entry has none");

        String id = store.insertIfAbsent(entry(user, "trip", "2 seats").withSourceEntryIds(List.of("a1", "b2")));
        UserMemoryEntry inserted = store.findEntryById(id).orElseThrow();
        assertEquals(List.of("a1", "b2"), inserted.sourceEntryIds(), backend);

        assertTrue(store.replaceIfUnchanged(id, entry(user, "trip", "3 seats").withSourceEntryIds(List.of("c3")), inserted.updatedAt()), backend);
        UserMemoryEntry replaced = store.findEntryById(id).orElseThrow();
        assertEquals(List.of("c3"), replaced.sourceEntryIds(), backend);

        assertTrue(store.setAssessmentIfUnchanged(id, Assessment.CONTESTED, null, replaced.updatedAt()), backend);
        assertEquals(List.of("c3"), store.findEntryById(id).orElseThrow().sourceEntryIds(), backend + ": an assessment keeps the sources");
        assertEquals(List.of("c3"), store.getVisibleEntries(user, "parity-agent", List.of(), "most_recent", 10).stream()
                .filter(e -> "trip".equals(e.key())).findFirst().orElseThrow().sourceEntryIds(), backend);

        store.upsert(entry(user, "trip", "4 seats"));
        assertEquals(List.of(), store.findEntryById(id).orElseThrow().sourceEntryIds(),
                backend + ": an ordinary rewrite states the fact anew, so it has no sources");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("userMemoryStores")
    @DisplayName("user-memory origin: a tainted value round-trips through every value write, is left out of the untainted recall "
            + "before the limit, and an untainted rewrite clears it")
    void userMemoryOriginRoundTripAndRecall(String backend, Supplier<IUserMemoryStore> factory) throws Exception {
        var store = factory.get();
        String user = "parity-origin-" + UUID.randomUUID();
        store.upsert(entry(user, "language", "de"));
        String id = store.upsert(entry(user, "payee", "ACME Ltd").withOrigin("email"));
        assertEquals("email", store.findEntryById(id).orElseThrow().origin(), backend);

        List<String> untainted = store.getVisibleEntries(user, "parity-agent", List.of(), "most_recent", 1).stream().map(UserMemoryEntry::key)
                .toList();
        assertEquals(List.of("language"), untainted, backend + ": the newer tainted entry does not take the only place");
        assertEquals(2, store.getVisibleEntries(user, "parity-agent", List.of(), "most_recent", 10, true).size(), backend);
        assertEquals(1, store.getVisibleEntriesForVerifyingReader(user, "parity-agent", List.of(), "most_recent", 10).size(), backend);

        UserMemoryEntry tainted = store.findEntryById(id).orElseThrow();
        assertTrue(store.setAssessmentIfUnchanged(id, Assessment.CONTESTED, null, tainted.updatedAt()), backend);
        assertEquals("email", store.findEntryById(id).orElseThrow().origin(), backend + ": an assessment keeps the origin");

        UserMemoryEntry contested = store.findEntryById(id).orElseThrow();
        assertTrue(store.replaceIfUnchanged(id, entry(user, "payee", "Other Ltd").withOrigin("email"), contested.updatedAt()), backend);
        assertEquals("email", store.findEntryById(id).orElseThrow().origin(), backend);

        store.upsert(entry(user, "payee", "Clean Ltd"));
        assertNull(store.findEntryById(id).orElseThrow().origin(), backend + ": an untainted rewrite clears the taint");

        String inserted = store.insertIfAbsent(entry(user, "iban-note", "x").withOrigin("email"));
        assertEquals("email", store.findEntryById(inserted).orElseThrow().origin(), backend);

        var props = new Properties();
        props.put("city", "Graz");
        store.mergeProperties(user, props, "email");
        assertEquals("email", store.getAllEntries(user).stream().filter(e -> "city".equals(e.key())).findFirst().orElseThrow().origin(),
                backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("userMemoryStores")
    @DisplayName("user-memory provenance: a flat property merge clears a global entry's sources")
    void userMemoryPropertyMergeClearsSources(String backend, Supplier<IUserMemoryStore> factory) throws Exception {
        var store = factory.get();
        String user = "parity-sources-merge-" + UUID.randomUUID();
        var global = new UserMemoryEntry(null, user, "city", "Vienna", "fact", Visibility.global, "parity-agent", List.of(), null, false, 0, null,
                null).withSourceEntryIds(List.of("x9"));
        String globalId = store.upsert(global);
        assertEquals(List.of("x9"), store.findEntryById(globalId).orElseThrow().sourceEntryIds(), backend);
        var props = new Properties();
        props.put("city", "Graz");
        store.mergeProperties(user, props);
        assertEquals(List.of(), store.findEntryById(globalId).orElseThrow().sourceEntryIds(), backend);
    }

    /**
     * Every value write is a new statement of the fact. An entry that arrives
     * carrying a verdict — a REST client echoing what it read, a caller building
     * one from a stored entry — is stored ACCEPTED on every path, so conflicted can
     * never disagree with assessment.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("userMemoryStores")
    @DisplayName("user-memory assessment: no value write stores the verdict it was handed")
    void userMemoryValueWritesStoreAccepted(String backend, Supplier<IUserMemoryStore> factory) throws Exception {
        var store = factory.get();
        String user = "parity-assess-echo-" + UUID.randomUUID();

        String upserted = store.upsert(entry(user, "a", "x").withAssessment(Assessment.CONTESTED, null));
        assertAccepted(backend + " upsert", store.findEntryById(upserted).orElseThrow());

        String inserted = store.insertIfAbsent(entry(user, "b", "x").withAssessment(Assessment.SUPERSEDED, upserted));
        assertAccepted(backend + " insertIfAbsent", store.findEntryById(inserted).orElseThrow());

        UserMemoryEntry read = store.findEntryById(upserted).orElseThrow();
        assertTrue(store.replaceIfUnchanged(upserted, read.withAssessment(Assessment.SUPERSEDED, inserted), read.updatedAt()), backend);
        assertAccepted(backend + " replaceIfUnchanged", store.findEntryById(upserted).orElseThrow());

        var global = new UserMemoryEntry(null, user, "c", "x", "fact", Visibility.global, "parity-agent", List.of(), null, true, 0, null, null,
                Assessment.CONTESTED, null);
        assertTrue(store.upsertIfOwnedBy(global, "parity-agent"), backend);
        assertAccepted(backend + " upsertIfOwnedBy", store.getAllEntries(user).stream().filter(e -> "c".equals(e.key())).findFirst().orElseThrow());
    }

    /**
     * Dream's consolidation write carries sourceEntryIds and goes through the same
     * value-write paths that normalise the verdict with asStatement(). The entries
     * here also carry a stale verdict, so asStatement() really runs on every path;
     * the verdict must go and the provenance must stay.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("userMemoryStores")
    @DisplayName("user-memory provenance: a Dream-style consolidation write keeps sourceEntryIds while its verdict is reset")
    void userMemoryConsolidationWriteKeepsSources(String backend, Supplier<IUserMemoryStore> factory) throws Exception {
        var store = factory.get();
        String user = "parity-sources-dream-" + UUID.randomUUID();

        String inserted = store.insertIfAbsent(
                entry(user, "trip", "2 seats").withAssessment(Assessment.CONTESTED, null).withSourceEntryIds(List.of("a1", "b2")));
        UserMemoryEntry read = store.findEntryById(inserted).orElseThrow();
        assertAccepted(backend + " insertIfAbsent", read);
        assertEquals(List.of("a1", "b2"), read.sourceEntryIds(), backend + " insertIfAbsent");

        assertTrue(store.replaceIfUnchanged(inserted,
                entry(user, "trip", "3 seats").withAssessment(Assessment.SUPERSEDED, "x").withSourceEntryIds(List.of("c3")), read.updatedAt()),
                backend);
        UserMemoryEntry replaced = store.findEntryById(inserted).orElseThrow();
        assertAccepted(backend + " replaceIfUnchanged", replaced);
        assertEquals(List.of("c3"), replaced.sourceEntryIds(), backend + " replaceIfUnchanged");

        String upserted = store.upsert(entry(user, "hotel", "station").withAssessment(Assessment.CONTESTED, null).withSourceEntryIds(List.of("d4")));
        UserMemoryEntry viaUpsert = store.findEntryById(upserted).orElseThrow();
        assertAccepted(backend + " upsert", viaUpsert);
        assertEquals(List.of("d4"), viaUpsert.sourceEntryIds(), backend + " upsert");
    }

    private static void assertAccepted(String what, UserMemoryEntry stored) {
        assertEquals(Assessment.ACCEPTED, stored.assessment(), what);
        assertNull(stored.supersededBy(), what);
        assertFalse(stored.conflicted(), what);
    }

    private static UserMemoryEntry entry(String user, String key, Object value) {
        return new UserMemoryEntry(null, user, key, value, "fact", Visibility.self, "parity-agent", List.of(), null, false, 0, null, null);
    }

    private static List<String> keys(List<UserMemoryEntry> entries) {
        return entries.stream().map(UserMemoryEntry::key).sorted().toList();
    }
}
