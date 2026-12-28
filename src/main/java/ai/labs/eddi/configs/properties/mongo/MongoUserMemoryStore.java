/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.mongo;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.UserMemoryWriteRules;
import ai.labs.eddi.configs.properties.MemorySearchTerms;
import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.utils.RuntimeUtilities;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.*;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import org.bson.BsonValue;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import ai.labs.eddi.engine.audit.AuditHmac;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Sorts.descending;

/**
 * MongoDB implementation of {@link IUserMemoryStore}.
 * <p>
 * All data lives in a single {@code usermemories} collection. Flat property
 * methods ({@link #readProperties}, {@link #mergeProperties},
 * {@link #deleteProperties}) operate on {@code global} entries.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@DefaultBean
public class MongoUserMemoryStore implements IUserMemoryStore {

    private static final Logger LOGGER = Logger.getLogger(MongoUserMemoryStore.class);

    private static final String COLLECTION_MEMORIES = "usermemories";
    private static final String FIELD_ID = "_id";
    private static final String FIELD_USER_ID = "userId";
    private static final String FIELD_KEY = "key";
    /**
     * Anchored match for {@link IUserMemoryStore#isReservedKey}; the prefix has no
     * regex metacharacters.
     */
    private static final String RESERVED_KEY_REGEX = "^" + RESERVED_KEY_PREFIX;
    private static final String FIELD_VALUE = "value";
    private static final String FIELD_CATEGORY = "category";
    private static final String FIELD_VISIBILITY = "visibility";
    private static final String FIELD_SOURCE_AGENT_ID = "sourceAgentId";
    /**
     * The agent whose write produced the stored value, {@link #NO_AGENT_WRITER} for
     * a write no agent made (the user's, an admin's). Set on every write, unlike
     * the owner, which a global entry keeps from its insert. Missing on an entry
     * stored before it existed, which then reads back with its owner as writer.
     */
    static final String FIELD_LAST_WRITER_AGENT_ID = "lastWriterAgentId";
    /** What {@link #FIELD_LAST_WRITER_AGENT_ID} holds for a write no agent made. */
    private static final String NO_AGENT_WRITER = "";
    private static final String FIELD_GROUP_IDS = "groupIds";
    private static final String FIELD_SOURCE_CONVERSATION_ID = "sourceConversationId";
    private static final String FIELD_CONFLICTED = "conflicted";
    /**
     * {@link UserMemoryEntry.Assessment} by name. Absent on documents written
     * before it existed, which read as {@code ACCEPTED}.
     */
    private static final String FIELD_ASSESSMENT = "assessment";
    private static final String FIELD_SUPERSEDED_BY = "supersededBy";
    /**
     * Ids of the entries a Dream consolidation built this one from. Absent on
     * documents written before it existed, which read as none.
     */
    private static final String FIELD_SOURCE_ENTRY_IDS = "sourceEntryIds";
    /**
     * The origin taint of the write that produced the value
     * ({@link UserMemoryEntry#origin()}); absent or null for an untainted one and
     * for a document stored before origins were recorded.
     */
    static final String FIELD_ORIGIN = "origin";
    private static final String FIELD_ACCESS_COUNT = "accessCount";
    private static final String FIELD_CREATED_AT = "createdAt";
    private static final String FIELD_UPDATED_AT = "updatedAt";

    /**
     * Unique index on {@code (userId, key)} over global entries only, the Mongo
     * counterpart of PostgreSQL's {@code idx_um_upsert_global}. It is what makes
     * {@link #upsertIfOwnedBy} atomic: an owner-filtered upsert that misses because
     * another agent holds the key tries to insert a second global entry, and the
     * index refuses it.
     */
    static final String GLOBAL_KEY_INDEX = "idx_um_upsert_global";

    private final MongoCollection<Document> memoriesCollection;
    /**
     * Whether {@link #GLOBAL_KEY_INDEX} exists. It cannot be built over data that
     * already holds duplicate global keys; until those are merged, owned writes
     * fall back to a check-then-write that is not atomic.
     */
    private final boolean globalKeyUnique;

    @Inject
    public MongoUserMemoryStore(MongoDatabase database) {
        RuntimeUtilities.checkNotNull(database, "database");
        this.memoriesCollection = database.getCollection(COLLECTION_MEMORIES);
        ensureIndexes();
        this.globalKeyUnique = ensureGlobalKeyIndex();
    }

    private boolean ensureGlobalKeyIndex() {
        try {
            memoriesCollection.createIndex(Indexes.compoundIndex(Indexes.ascending(FIELD_USER_ID), Indexes.ascending(FIELD_KEY)),
                    new IndexOptions().name(GLOBAL_KEY_INDEX).unique(true)
                            .partialFilterExpression(eq(FIELD_VISIBILITY, Visibility.global.name())));
            return true;
        } catch (MongoException e) {
            LOGGER.warnf("[MEMORY] Could not build the unique index on global memory keys (%s). Duplicate global keys probably "
                    + "exist for some user; until they are merged, an agent's global memory writes are checked for ownership "
                    + "non-atomically.", LogSanitizer.sanitize(e.getMessage()));
            return false;
        }
    }

    private void ensureIndexes() {
        // Primary lookup index
        memoriesCollection
                .createIndex(
                        Indexes.compoundIndex(Indexes.ascending(FIELD_USER_ID), Indexes.ascending(FIELD_VISIBILITY),
                                Indexes.ascending(FIELD_SOURCE_AGENT_ID), Indexes.ascending(FIELD_KEY)),
                        new IndexOptions().name("idx_user_vis_agent_key").background(true));

        // Ordering index for recall
        memoriesCollection.createIndex(Indexes.compoundIndex(Indexes.ascending(FIELD_USER_ID), Indexes.descending(FIELD_UPDATED_AT)),
                new IndexOptions().name("idx_user_updated").background(true));

        // Paging a user's entries (getEntriesPage): newest update first, the id
        // breaking
        // ties, so a page boundary never moves between two reads
        memoriesCollection.createIndex(
                Indexes.compoundIndex(Indexes.ascending(FIELD_USER_ID), Indexes.descending(FIELD_UPDATED_AT), Indexes.descending("_id")),
                new IndexOptions().name("idx_user_updated_id").background(true));

        // Category filtering
        memoriesCollection.createIndex(Indexes.compoundIndex(Indexes.ascending(FIELD_USER_ID), Indexes.ascending(FIELD_CATEGORY)),
                new IndexOptions().name("idx_user_category").background(true));

        // The document cards of all users in id order (pageOfDocumentCards)
        memoriesCollection.createIndex(Indexes.ascending(FIELD_CATEGORY, FIELD_ID), new IndexOptions().name("idx_document_cards").background(true)
                .partialFilterExpression(eq(FIELD_CATEGORY, UserMemoryWriteRules.DOCUMENT_CATEGORY)));

        // Ordering index for "most_accessed" recall — without it the top-k is an
        // in-memory sort over every entry of the user on every conversation init.
        memoriesCollection.createIndex(Indexes.compoundIndex(Indexes.ascending(FIELD_USER_ID), Indexes.descending(FIELD_ACCESS_COUNT)),
                new IndexOptions().name("idx_user_access_count").background(true));

        // The upsert identities of buildUpsertFilter, made unique — merges any
        // duplicates an earlier release let concurrent first writes create.
        UserMemoryIdentityIndexes.ensure(memoriesCollection);
    }

    // === Flat property view (reads/writes global entries in usermemories) ===

    @Override
    public Properties readProperties(String userId) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);

        // Query all global entries for this user and convert to flat Properties map
        Bson filter = and(eq(FIELD_USER_ID, userId), eq(FIELD_VISIBILITY, Visibility.global.name()));
        Properties properties = new Properties();

        for (Document doc : memoriesCollection.find(filter)) {
            String key = doc.getString(FIELD_KEY);
            Object value = doc.get(FIELD_VALUE);
            if (key != null && value != null) {
                properties.put(key, value);
            }
        }

        return properties.isEmpty() ? null : properties;
    }

    @Override
    public void mergeProperties(String userId, Properties properties) throws IResourceStore.ResourceStoreException {
        mergeProperties(userId, properties, null);
    }

    @Override
    public void mergeProperties(String userId, Properties properties, String origin) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        RuntimeUtilities.checkNotNull(properties, "properties");
        if (properties.isEmpty()) {
            return;
        }

        // Refused before the first write, so a rejected call leaves nothing half
        // merged behind.
        properties.keySet().forEach(IUserMemoryStore::rejectReservedKey);

        // Upsert each key-value pair as a global entry in usermemories
        Instant now = Instant.now();
        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            String key = entry.getKey();
            if ("_id".equals(key) || FIELD_USER_ID.equals(key))
                continue;

            Bson filter = and(eq(FIELD_USER_ID, userId), eq(FIELD_KEY, key), eq(FIELD_VISIBILITY, Visibility.global.name()));
            // A new value is a new statement of the fact: it resolves a contest.
            Bson update = Updates.combine(Updates.set(FIELD_VALUE, entry.getValue()), Updates.set(FIELD_UPDATED_AT, now.toString()),
                    Updates.set(FIELD_LAST_WRITER_AGENT_ID, NO_AGENT_WRITER), Updates.set(FIELD_ORIGIN, blankToNull(origin)),
                    Updates.set(FIELD_ASSESSMENT, UserMemoryEntry.Assessment.ACCEPTED.name()), Updates.set(FIELD_SUPERSEDED_BY, null),
                    Updates.set(FIELD_SOURCE_ENTRY_IDS, List.of()), Updates.set(FIELD_CONFLICTED, false),
                    Updates.setOnInsert(FIELD_USER_ID, userId), Updates.setOnInsert(FIELD_KEY, key),
                    Updates.setOnInsert(FIELD_VISIBILITY, Visibility.global.name()), Updates.setOnInsert(FIELD_CATEGORY, "property"),
                    Updates.setOnInsert(FIELD_CREATED_AT, now.toString()), Updates.setOnInsert(FIELD_ACCESS_COUNT, 0));

            upsertRetryingDuplicate(filter, update);
        }
    }

    @Override
    public void deleteProperties(String userId) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        // Delete all global entries for this user — except the GDPR bookkeeping keys,
        // which only the admin unrestrict path and the erasure cascade may remove,
        // and a document library's memory cards, which go with their documents.
        memoriesCollection.deleteMany(and(eq(FIELD_USER_ID, userId), eq(FIELD_VISIBILITY, Visibility.global.name()),
                Filters.not(Filters.regex(FIELD_KEY, RESERVED_KEY_REGEX)), ne(FIELD_CATEGORY, UserMemoryWriteRules.DOCUMENT_CATEGORY)));
    }

    // === Structured entries ===

    @Override
    public String upsert(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(entry, "entry");
        IUserMemoryStore.rejectReservedKey(entry.key());
        return write(entry);
    }

    @Override
    public String upsertReserved(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(entry, "entry");
        if (!IUserMemoryStore.isReservedKey(entry.key())) {
            throw new IllegalArgumentException("upsertReserved accepts only reserved keys, got '" + entry.key() + "'");
        }
        return write(entry);
    }

    private String write(UserMemoryEntry entry) {
        entry = entry.asStatement();
        RuntimeUtilities.checkNotNull(entry.userId(), FIELD_USER_ID);
        RuntimeUtilities.checkNotNull(entry.key(), FIELD_KEY);

        Bson filter = buildUpsertFilter(entry);
        Bson update = buildUpsertUpdate(entry, Instant.now());

        // Check for cross-agent global write (value changes, ownership does not)
        if (entry.visibility() == Visibility.global) {
            Document existing = memoriesCollection.find(filter).first();
            if (existing != null) {
                String existingAgent = existing.getString(FIELD_SOURCE_AGENT_ID);
                if (existingAgent != null && !existingAgent.equals(entry.sourceAgentId())) {
                    LOGGER.infof("[MEMORY] Cross-agent global write: key='%s', user='%s', " + "owning agent='%s' (preserved), writing agent='%s'",
                            LogSanitizer.sanitize(entry.key()), LogSanitizer.sanitize(entry.userId()), LogSanitizer.sanitize(existingAgent),
                            LogSanitizer.sanitize(entry.sourceAgentId()));
                }
            }
        }

        var result = upsertRetryingDuplicate(filter, update);
        if (result.getUpsertedId() != null) {
            return result.getUpsertedId().asObjectId().getValue().toHexString();
        }

        // Existing document updated — return its ID
        Document existing = memoriesCollection.find(filter).first();
        return existing != null ? existing.getObjectId("_id").toHexString() : null;
    }

    @Override
    public boolean upsertIfOwnedBy(UserMemoryEntry entry, String agentId) throws IResourceStore.ResourceStoreException {
        IUserMemoryStore.checkOwnedWrite(entry, agentId);
        entry = entry.asStatement();
        Bson keyFilter = buildUpsertFilter(entry);
        if (!globalKeyUnique && globalKeyHeldByAnother(keyFilter, agentId)) {
            return false;
        }

        // Matches only an entry this agent owns. If the key is free, the upsert
        // inserts it with this agent as owner. If another agent (or no recorded
        // owner) holds it, the filter misses, the upsert tries to insert a second
        // global entry for the key, and GLOBAL_KEY_INDEX refuses it: nothing is
        // written. Two agents racing for a free key likewise get one insert and one
        // duplicate-key refusal.
        Bson ownedFilter = and(keyFilter, eq(FIELD_SOURCE_AGENT_ID, agentId));
        try {
            memoriesCollection.updateOne(ownedFilter, buildUpsertUpdate(entry, Instant.now()), new UpdateOptions().upsert(true));
            return true;
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return false;
            }
            throw e;
        }
    }

    /**
     * Fallback for {@link #upsertIfOwnedBy} while {@link #GLOBAL_KEY_INDEX} is
     * missing: whether some global entry for the key has an owner other than
     * {@code agentId}, a missing or blank owner included. Not atomic.
     */
    private boolean globalKeyHeldByAnother(Bson keyFilter, String agentId) {
        for (Document doc : memoriesCollection.find(keyFilter)) {
            if (!agentId.equals(doc.getString(FIELD_SOURCE_AGENT_ID))) {
                return true;
            }
        }
        return false;
    }

    /**
     * An upsert that survives losing an insert race. With {@link #GLOBAL_KEY_INDEX}
     * in place, two concurrent upserts of a new global key can both miss the filter
     * and both try to insert; the loser gets a duplicate-key error. The entry now
     * exists, so running the upsert again updates it, which is what the loser asked
     * for.
     */
    private UpdateResult upsertRetryingDuplicate(Bson filter, Bson update) {
        var options = new UpdateOptions().upsert(true);
        try {
            return memoriesCollection.updateOne(filter, update, options);
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                throw e;
            }
            return memoriesCollection.updateOne(filter, update, options);
        }
    }

    private static Bson buildUpsertUpdate(UserMemoryEntry entry, Instant now) {
        // A global entry is keyed on (userId, key, visibility) ONLY — it is shared
        // across agents, so any agent that merely RECALLS it would otherwise rewrite
        // sourceAgentId to itself and silently steal ownership. setOnInsert pins the
        // owner to the agent that created the entry; self/group entries are keyed per
        // agent, so there sourceAgentId is part of the identity and $set is correct.
        Bson sourceAgentUpdate = entry.visibility() == Visibility.global
                ? Updates.setOnInsert(FIELD_SOURCE_AGENT_ID, entry.sourceAgentId())
                : Updates.set(FIELD_SOURCE_AGENT_ID, entry.sourceAgentId());

        // A document card (written only by the library) never clears a stored taint: a
        // card write with no origin leaves the field as it is, atomically, so a clean
        // rewrite that read the card before a mail-started one committed cannot
        // overwrite that taint. Every other write keeps its overwrite semantics.
        Bson originUpdate = entry.origin() == null && UserMemoryWriteRules.DOCUMENT_CATEGORY.equals(entry.category())
                ? Updates.combine()
                : Updates.set(FIELD_ORIGIN, entry.origin());

        return Updates.combine(Updates.set(FIELD_VALUE, entry.value()), Updates.set(FIELD_CATEGORY, entry.category()),
                Updates.set(FIELD_VISIBILITY, entry.visibility().name()), sourceAgentUpdate,
                Updates.set(FIELD_LAST_WRITER_AGENT_ID, writerOf(entry)),
                Updates.set(FIELD_GROUP_IDS, entry.groupIds()), Updates.set(FIELD_SOURCE_CONVERSATION_ID, entry.sourceConversationId()),
                Updates.set(FIELD_CONFLICTED, entry.conflicted()), Updates.set(FIELD_ASSESSMENT, entry.assessment().name()),
                Updates.set(FIELD_SUPERSEDED_BY, entry.supersededBy()), Updates.set(FIELD_SOURCE_ENTRY_IDS, entry.sourceEntryIds()),
                originUpdate,
                Updates.set(FIELD_UPDATED_AT, now.toString()), Updates.setOnInsert(FIELD_USER_ID, entry.userId()),
                Updates.setOnInsert(FIELD_KEY, entry.key()),
                Updates.setOnInsert(FIELD_CREATED_AT, now.toString()), Updates.setOnInsert(FIELD_ACCESS_COUNT, 0));
    }

    @Override
    public void deleteEntry(String entryId) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(entryId, "entryId");
        if (!ObjectId.isValid(entryId)) {
            // Names no entry here (the PostgreSQL store's ids are UUID text): nothing
            // to delete, the same answer as for an unknown ObjectId.
            return;
        }
        memoriesCollection.deleteOne(eq("_id", new ObjectId(entryId)));
    }

    /**
     * One conditional {@code deleteOne}. {@code updatedAt} is stored as the
     * {@link Instant#toString()} of the write, and {@link #documentToEntry} parses
     * it back, so the expected value round-trips to the exact stored string.
     */
    @Override
    public boolean deleteEntryIfUnchanged(String entryId, Instant expectedUpdatedAt) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(entryId, "entryId");
        return memoriesCollection.deleteOne(and(eq(FIELD_ID, new ObjectId(entryId)), updatedAtIs(expectedUpdatedAt))).getDeletedCount() == 1;
    }

    @Override
    public boolean replaceIfUnchanged(String entryId, UserMemoryEntry entry, Instant expectedUpdatedAt)
            throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(entryId, "entryId");
        RuntimeUtilities.checkNotNull(entry, "entry");
        IUserMemoryStore.rejectReservedKey(entry.key());
        if (!ObjectId.isValid(entryId)) {
            // Names no entry here (the PostgreSQL store's ids are UUID text): nothing
            // was read under it, so nothing is replaced.
            return false;
        }
        entry = entry.asStatement();
        Bson update = Updates.combine(Updates.set(FIELD_VALUE, entry.value()), Updates.set(FIELD_CATEGORY, entry.category()),
                Updates.set(FIELD_VISIBILITY, entry.visibility().name()), Updates.set(FIELD_GROUP_IDS, entry.groupIds()),
                Updates.set(FIELD_SOURCE_CONVERSATION_ID, entry.sourceConversationId()), Updates.set(FIELD_CONFLICTED, entry.conflicted()),
                Updates.set(FIELD_LAST_WRITER_AGENT_ID, writerOf(entry)),
                Updates.set(FIELD_ASSESSMENT, entry.assessment().name()), Updates.set(FIELD_SUPERSEDED_BY, entry.supersededBy()),
                Updates.set(FIELD_SOURCE_ENTRY_IDS, entry.sourceEntryIds()), Updates.set(FIELD_ORIGIN, entry.origin()),
                Updates.set(FIELD_UPDATED_AT, Instant.now().toString()));
        // Judged by the match, like setAssessmentIfUnchanged: the condition is what
        // decides, not whether the new updatedAt string happens to differ.
        return memoriesCollection.updateOne(and(eq(FIELD_ID, new ObjectId(entryId)), updatedAtIs(expectedUpdatedAt)), update)
                .getMatchedCount() == 1;
    }

    /**
     * One conditional {@code updateOne} that leaves {@code updatedAt} alone. A
     * match whose fields already hold the values reports
     * {@code modifiedCount == 0}, so success is judged by the match.
     */
    @Override
    public boolean setAssessmentIfUnchanged(String entryId, UserMemoryEntry.Assessment assessment, String supersededBy,
                                            Instant expectedUpdatedAt)
            throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(entryId, "entryId");
        RuntimeUtilities.checkNotNull(assessment, "assessment");
        if (!ObjectId.isValid(entryId)) {
            return false;
        }
        Bson update = Updates.combine(Updates.set(FIELD_ASSESSMENT, assessment.name()),
                Updates.set(FIELD_SUPERSEDED_BY, assessment == UserMemoryEntry.Assessment.SUPERSEDED ? supersededBy : null),
                Updates.set(FIELD_CONFLICTED, assessment == UserMemoryEntry.Assessment.CONTESTED));
        return memoriesCollection.updateOne(and(eq(FIELD_ID, new ObjectId(entryId)), updatedAtIs(expectedUpdatedAt)), update)
                .getMatchedCount() == 1;
    }

    /** {@code eq(updatedAt, null)} also matches a document without the field. */
    private static Bson updatedAtIs(Instant expectedUpdatedAt) {
        return eq(FIELD_UPDATED_AT, expectedUpdatedAt != null ? expectedUpdatedAt.toString() : null);
    }

    @Override
    public Optional<UserMemoryEntry> findEntryById(String entryId) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(entryId, "entryId");
        if (!ObjectId.isValid(entryId)) {
            return Optional.empty();
        }
        Document doc = memoriesCollection.find(eq("_id", new ObjectId(entryId))).first();
        return doc != null ? Optional.of(documentToEntry(doc)) : Optional.empty();
    }

    // === Queries ===

    @Override
    public List<UserMemoryEntry> getVisibleEntries(String userId, String agentId, List<String> groupIds, String recallOrder, int maxEntries)
            throws IResourceStore.ResourceStoreException {
        return getVisibleEntries(userId, agentId, groupIds, recallOrder, maxEntries, false);
    }

    @Override
    public List<UserMemoryEntry> getVisibleEntries(String userId, String agentId, List<String> groupIds, String recallOrder, int maxEntries,
                                                   boolean includeTainted)
            throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        return visibleEntries(withOriginFilter(buildVisibilityFilter(userId, agentId, groupIds, false), includeTainted), recallOrder,
                maxEntries);
    }

    @Override
    public List<UserMemoryEntry> getVisibleEntriesForVerifyingReader(String userId, String agentId, List<String> groupIds, String recallOrder,
                                                                     int maxEntries)
            throws IResourceStore.ResourceStoreException {
        return getVisibleEntriesForVerifyingReader(userId, agentId, groupIds, recallOrder, maxEntries, false);
    }

    @Override
    public List<UserMemoryEntry> getVisibleEntriesForVerifyingReader(String userId, String agentId, List<String> groupIds, String recallOrder,
                                                                     int maxEntries, boolean includeTainted)
            throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        return visibleEntries(withOriginFilter(buildVisibilityFilter(userId, agentId, groupIds, true), includeTainted), recallOrder,
                maxEntries);
    }

    @Override
    public List<UserMemoryEntry> getGroupEntries(String userId, String agentId, List<String> groupIds, String recallOrder, int maxEntries,
                                                 boolean includeTainted, boolean verifyingReader)
            throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        if (groupIds == null || groupIds.isEmpty()) {
            return new ArrayList<>();
        }
        return visibleEntries(groupEntriesFilter(userId, agentId, groupIds, includeTainted, verifyingReader), recallOrder, maxEntries);
    }

    @Override
    public List<UserMemoryEntry> searchGroupEntries(String userId, String agentId, List<String> groupIds, String query, boolean includeTainted,
                                                    boolean verifyingReader)
            throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        if (groupIds == null || groupIds.isEmpty()) {
            return new ArrayList<>();
        }
        Bson scope = and(groupEntriesFilter(userId, agentId, groupIds, includeTainted, verifyingReader),
                ne(FIELD_CATEGORY, UserMemoryWriteRules.DOCUMENT_CATEGORY));
        boolean everything = query == null || query.isBlank();
        List<String> terms = everything ? List.of() : MemorySearchTerms.tokenize(query);
        if (!everything && terms.isEmpty()) {
            return new ArrayList<>();
        }
        // A plain find: a search raises no access count. One page, also for a blank
        // query: what a model is handed stays bounded.
        Bson filter = everything ? scope : and(scope, and(termFilters(terms)));
        List<UserMemoryEntry> entries = new ArrayList<>();
        for (Document doc : memoriesCollection.find(filter).sort(descending(FIELD_UPDATED_AT)).limit(MAX_FILTER_RESULTS)) {
            entries.add(documentToEntry(doc));
        }
        return entries;
    }

    /**
     * The recall filter of {@link #buildVisibilityFilter} narrowed to the entries
     * the groups share: the user's own {@code group} entries and the team's
     * lessons. Part of the query, so every limit after it counts those alone.
     * Package-private static so the filter's shape is directly assertable.
     */
    static Bson groupEntriesFilter(String userId, String agentId, List<String> groupIds, boolean includeTainted, boolean verifyingReader) {
        return and(withOriginFilter(buildVisibilityFilter(userId, agentId, groupIds, verifyingReader), includeTainted),
                eq(FIELD_VISIBILITY, Visibility.group.name()));
    }

    /** One filter per search term: it appears in the key or in the value. */
    private static List<Bson> termFilters(List<String> terms) {
        return terms.stream().map(term -> {
            Pattern pattern = Pattern.compile(Pattern.quote(term), Pattern.CASE_INSENSITIVE);
            return or(Filters.regex(FIELD_KEY, pattern), Filters.regex(FIELD_VALUE, pattern));
        }).toList();
    }

    /**
     * {@code filter} restricted to untainted entries unless {@code includeTainted}
     * — in the query, so the recall limit counts only entries the reader is shown.
     * {@code eq(origin, null)} also matches a document without the field (stored
     * before origins were recorded).
     */
    static Bson withOriginFilter(Bson filter, boolean includeTainted) {
        return includeTainted ? filter : and(filter, eq(FIELD_ORIGIN, null));
    }

    private List<UserMemoryEntry> visibleEntries(Bson visibility, String recallOrder, int maxEntries) {
        // A document library's memory cards are not recalled as memories: they would
        // take places in the recall window, and Conversation loads them on their own,
        // capped, through getEntriesByCategory (WP-5a.3). Same rule as the PostgreSQL
        // store.
        Bson filter = and(visibility, ne(FIELD_CATEGORY, UserMemoryWriteRules.DOCUMENT_CATEGORY));

        if (!RECALL_ORDER_MOST_ACCESSED.equals(recallOrder)) {
            List<UserMemoryEntry> entries = new ArrayList<>();
            collectInto(new LinkedHashMap<>(), entries, filter, descending(FIELD_UPDATED_AT), maxEntries > 0 ? maxEntries : -1);
            return entries;
        }

        return mostAccessedWithRecencyReservation(filter, maxEntries);
    }

    /**
     * Visibility filter for a recall: the user's own scope — self(agentId) OR
     * group(groupIds) OR global, always constrained to the user's own entries —
     * plus, additively, the TEAM-OWNED scope (I8): entries whose owner is the
     * synthetic {@code "group:"+groupId} user with {@code group} visibility.
     * Package-private static so the filter's shape is directly assertable.
     * <p>
     * The team branch is deliberately narrow: it matches ONLY synthetic team owners
     * derived from the supplied group ids, with group visibility, with a group-id
     * overlap — never another human user's entries. The user's own branch is
     * untouched, so personal recall behaves exactly as before.
     * <p>
     * For a reader that requires peer verification ({@code verifyingReader}) the
     * user's branch keeps only the entries whose value this agent or no agent wrote
     * ({@link UserMemoryEntry#writtenByAgentOtherThan}), in the query, so the limit
     * counts only entries the reader is shown. The team branch is left as it is: a
     * team's lessons are the engine's.
     */
    static Bson buildVisibilityFilter(String userId, String agentId, List<String> groupIds, boolean verifyingReader) {
        List<Bson> visibilityFilters = new ArrayList<>();

        // Self: entries created by this agent for this user
        visibilityFilters.add(and(eq(FIELD_VISIBILITY, Visibility.self.name()), eq(FIELD_SOURCE_AGENT_ID, agentId)));

        // Group: entries with group visibility where groupIds overlap
        if (groupIds != null && !groupIds.isEmpty()) {
            visibilityFilters.add(and(eq(FIELD_VISIBILITY, Visibility.group.name()), in(FIELD_GROUP_IDS, groupIds)));
        }

        // Global: all global entries for this user
        visibilityFilters.add(eq(FIELD_VISIBILITY, Visibility.global.name()));

        Bson userScope = verifyingReader
                ? and(eq(FIELD_USER_ID, userId), or(visibilityFilters), writtenByThisOrNoAgent(agentId))
                : and(eq(FIELD_USER_ID, userId), or(visibilityFilters));
        if (groupIds == null || groupIds.isEmpty()) {
            return userScope;
        }

        // I8: team-owned lessons. Owner ids are DERIVED from the supplied group
        // ids, never caller-supplied strings — a caller cannot name an arbitrary
        // owner this way.
        List<String> teamOwners = groupIds.stream().map(gid -> IUserMemoryStore.TEAM_OWNER_PREFIX + gid).toList();
        Bson teamScope = and(in(FIELD_USER_ID, teamOwners), eq(FIELD_VISIBILITY, Visibility.group.name()),
                in(FIELD_GROUP_IDS, groupIds));
        return or(userScope, teamScope);
    }

    /**
     * The entries whose value {@code agentId} or no agent wrote: the query form of
     * {@code !UserMemoryEntry.writtenByAgentOtherThan(agentId)}. An entry stored
     * before writers were recorded has no {@link #FIELD_LAST_WRITER_AGENT_ID}
     * ({@code eq(field, null)} matches a missing field), and its owner stands in.
     */
    private static Bson writtenByThisOrNoAgent(String agentId) {
        return or(eq(FIELD_LAST_WRITER_AGENT_ID, agentId), eq(FIELD_LAST_WRITER_AGENT_ID, NO_AGENT_WRITER),
                and(eq(FIELD_LAST_WRITER_AGENT_ID, null),
                        or(eq(FIELD_SOURCE_AGENT_ID, agentId), eq(FIELD_SOURCE_AGENT_ID, null), eq(FIELD_SOURCE_AGENT_ID, NO_AGENT_WRITER))));
    }

    /**
     * {@code most_accessed} recall: the bulk of the window is filled by access
     * count, a reserved slice by recency (the split comes from
     * {@link RecallWindow}, shared with the PostgreSQL store so both backends
     * answer this recall order identically), and the {@code accessCount} increments
     * are applied in ONE batched write AFTER both cursors are drained — never
     * per-document inside an open cursor.
     * <p>
     * The recency query leaves out what the access query already recalled. Dropping
     * those entries only after its limit was applied left their slots empty, and
     * the recall came back short although more entries were visible.
     */
    private List<UserMemoryEntry> mostAccessedWithRecencyReservation(Bson filter, int maxEntries) {
        var window = RecallWindow.forMaxEntries(maxEntries);

        Map<ObjectId, UserMemoryEntry> recalled = new LinkedHashMap<>();
        List<UserMemoryEntry> ordered = new ArrayList<>();
        collectInto(recalled, ordered, filter, descending(FIELD_ACCESS_COUNT), window.accessSlots());
        Bson notYetRecalled = recalled.isEmpty() ? filter : and(filter, nin(FIELD_ID, List.copyOf(recalled.keySet())));
        collectInto(recalled, ordered, notYetRecalled, descending(FIELD_UPDATED_AT), window.recencySlots());

        if (!recalled.isEmpty()) {
            memoriesCollection.updateMany(in(FIELD_ID, recalled.keySet()), Updates.inc(FIELD_ACCESS_COUNT, 1));
        }

        return ordered;
    }

    /**
     * Drains one sorted query into {@code ordered}, de-duplicating against
     * {@code seen} (keyed by document id). {@code limit < 0} means "no limit";
     * {@code limit == 0} skips the query entirely (a Mongo {@code limit(0)} would
     * mean unlimited, which is never what a zero-slot budget wants).
     */
    private void collectInto(Map<ObjectId, UserMemoryEntry> seen, List<UserMemoryEntry> ordered, Bson filter, Bson sort, int limit) {
        if (limit == 0) {
            return;
        }
        FindIterable<Document> found = memoriesCollection.find(filter).sort(sort);
        if (limit > 0) {
            found = found.limit(limit);
        }
        for (Document doc : found) {
            var entry = documentToEntry(doc);
            ObjectId id = doc.getObjectId(FIELD_ID);
            if (id == null) {
                ordered.add(entry);
            } else if (seen.putIfAbsent(id, entry) == null) {
                ordered.add(entry);
            }
        }
    }

    @Override
    public List<UserMemoryEntry> filterEntries(String userId, String query) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        if (query == null || query.isBlank()) {
            return getAllEntries(userId);
        }

        // Every term must appear in the key or the value — see MemorySearchTerms.
        List<String> terms = MemorySearchTerms.tokenize(query);
        if (terms.isEmpty()) {
            return new ArrayList<>();
        }
        Bson filter = and(eq(FIELD_USER_ID, userId), and(termFilters(terms)));

        List<UserMemoryEntry> entries = new ArrayList<>();
        for (Document doc : memoriesCollection.find(filter).sort(descending(FIELD_UPDATED_AT)).limit(MAX_FILTER_RESULTS)) {
            entries.add(documentToEntry(doc));
        }
        return entries;
    }

    @Override
    public List<UserMemoryEntry> getEntriesByCategory(String userId, String category) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        Bson filter = and(eq(FIELD_USER_ID, userId), eq(FIELD_CATEGORY, category));

        List<UserMemoryEntry> entries = new ArrayList<>();
        for (Document doc : memoriesCollection.find(filter).sort(descending(FIELD_UPDATED_AT))) {
            entries.add(documentToEntry(doc));
        }
        return entries;
    }

    @Override
    public List<UserMemoryEntry> pageOfDocumentCards(String afterEntryIdOrNull, int limit) throws IResourceStore.ResourceStoreException {
        Bson cards = eq(FIELD_CATEGORY, UserMemoryWriteRules.DOCUMENT_CATEGORY);
        Bson filter = afterEntryIdOrNull == null ? cards : and(cards, gt(FIELD_ID, new ObjectId(afterEntryIdOrNull)));
        List<UserMemoryEntry> entries = new ArrayList<>();
        for (Document doc : memoriesCollection.find(filter).sort(Sorts.ascending(FIELD_ID)).limit(limit)) {
            entries.add(documentToEntry(doc));
        }
        return entries;
    }

    @Override
    public Optional<UserMemoryEntry> getByKey(String userId, String key) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        RuntimeUtilities.checkNotNull(key, FIELD_KEY);
        Document doc = memoriesCollection.find(and(eq(FIELD_USER_ID, userId), eq(FIELD_KEY, key))).first();
        return doc != null ? Optional.of(documentToEntry(doc)) : Optional.empty();
    }

    @Override
    public List<UserMemoryEntry> getAllEntries(String userId) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        List<UserMemoryEntry> entries = new ArrayList<>();
        for (Document doc : memoriesCollection.find(eq(FIELD_USER_ID, userId)).sort(descending(FIELD_UPDATED_AT, "_id"))) {
            entries.add(documentToEntry(doc));
        }
        return entries;
    }

    @Override
    public List<UserMemoryEntry> getEntriesPage(String userId, int offset, int limit) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        List<UserMemoryEntry> entries = new ArrayList<>();
        if (limit < 1) {
            return entries;
        }
        for (Document doc : memoriesCollection.find(eq(FIELD_USER_ID, userId)).sort(descending(FIELD_UPDATED_AT, "_id")).skip(Math.max(offset, 0))
                .limit(limit)) {
            entries.add(documentToEntry(doc));
        }
        return entries;
    }

    // === GDPR ===

    @Override
    public void deleteAllForUser(String userId) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        DeleteResult result = memoriesCollection.deleteMany(eq(FIELD_USER_ID, userId));
        // The pseudonym, not the identifier - see PostgresUserMemoryStore for the
        // reasoning. Both stores must agree, or an operator reading one log and not
        // the other draws a different conclusion about what was erased.
        LOGGER.infof("[MEMORY] GDPR delete-all for user '%s': %d entries removed",
                AuditHmac.pseudonymFor(userId), result.getDeletedCount());
    }

    @Override
    public long countEntries(String userId) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(userId, FIELD_USER_ID);
        return memoriesCollection.countDocuments(eq(FIELD_USER_ID, userId));
    }

    @Override
    public long deleteOlderThan(int olderThanDays) throws IResourceStore.ResourceStoreException {
        Instant cutoff = Instant.now().minus(Duration.ofDays(olderThanDays));
        // Exclude GDPR system keys (e.g. _gdpr_processing_restricted) from retention
        // cleanup
        Bson filter = and(
                Filters.lt(FIELD_UPDATED_AT, cutoff.toString()),
                Filters.not(Filters.regex(FIELD_KEY, RESERVED_KEY_REGEX)));
        DeleteResult result = memoriesCollection.deleteMany(filter);
        return result.getDeletedCount();
    }

    // === Atomic insert ===

    /**
     * Atomic: every field is {@code $setOnInsert}, so an existing entry at the
     * identity is left exactly as it is — a writer that lands between a lookup and
     * this call can no longer be overwritten.
     */
    @Override
    public String insertIfAbsent(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(entry, "entry");
        RuntimeUtilities.checkNotNull(entry.userId(), FIELD_USER_ID);
        RuntimeUtilities.checkNotNull(entry.key(), FIELD_KEY);
        // Same refusal as upsert: reserved keys are written only through
        // upsertReserved.
        IUserMemoryStore.rejectReservedKey(entry.key());
        String now = Instant.now().toString();
        return insertIfAbsent(entry.asStatement(), 0, now, now);
    }

    @Override
    public String insertCopyIfAbsent(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(entry, "entry");
        RuntimeUtilities.checkNotNull(entry.userId(), FIELD_USER_ID);
        RuntimeUtilities.checkNotNull(entry.key(), FIELD_KEY);
        IUserMemoryStore.rejectReservedKey(entry.key());
        String now = Instant.now().toString();
        return insertIfAbsent(entry.withAssessment(entry.assessment(), entry.supersededBy()), entry.accessCount(),
                entry.createdAt() != null ? entry.createdAt().toString() : now, entry.updatedAt() != null ? entry.updatedAt().toString() : now);
    }

    private String insertIfAbsent(UserMemoryEntry entry, int accessCount, String createdAt, String updatedAt) {
        Bson insertOnly = Updates.combine(Updates.setOnInsert(FIELD_USER_ID, entry.userId()), Updates.setOnInsert(FIELD_KEY, entry.key()),
                Updates.setOnInsert(FIELD_VALUE, entry.value()), Updates.setOnInsert(FIELD_CATEGORY, entry.category()),
                Updates.setOnInsert(FIELD_VISIBILITY, entry.visibility().name()),
                Updates.setOnInsert(FIELD_SOURCE_AGENT_ID, entry.sourceAgentId()),
                Updates.setOnInsert(FIELD_LAST_WRITER_AGENT_ID, writerOf(entry)), Updates.setOnInsert(FIELD_GROUP_IDS, entry.groupIds()),
                Updates.setOnInsert(FIELD_SOURCE_CONVERSATION_ID, entry.sourceConversationId()),
                Updates.setOnInsert(FIELD_CONFLICTED, entry.conflicted()), Updates.setOnInsert(FIELD_ASSESSMENT, entry.assessment().name()),
                Updates.setOnInsert(FIELD_SUPERSEDED_BY, entry.supersededBy()), Updates.setOnInsert(FIELD_SOURCE_ENTRY_IDS, entry.sourceEntryIds()),
                Updates.setOnInsert(FIELD_ORIGIN, entry.origin()), Updates.setOnInsert(FIELD_ACCESS_COUNT, accessCount),
                Updates.setOnInsert(FIELD_CREATED_AT, createdAt), Updates.setOnInsert(FIELD_UPDATED_AT, updatedAt));
        BsonValue upserted;
        try {
            upserted = memoriesCollection.updateOne(buildUpsertFilter(entry), insertOnly, new UpdateOptions().upsert(true)).getUpsertedId();
        } catch (MongoWriteException e) {
            // GLOBAL_KEY_INDEX: a concurrent writer inserted the same global key
            // first. The entry exists, which is exactly the "already there" answer.
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return null;
            }
            throw e;
        }
        return upserted != null ? upserted.asObjectId().getValue().toHexString() : null;
    }

    /**
     * The document an upsert of {@code entry} replaces.
     * <p>
     * Global entries are one shared document per {@code (userId, key)}. Self and
     * group entries are one document per {@code (userId, key, sourceAgentId)} among
     * the agent's <em>non-global</em> entries — the same identity PostgreSQL
     * enforces with its partial unique index
     * {@code (user_id, key, source_agent_id) WHERE visibility != 'global'}.
     * <p>
     * The visibility term is load-bearing. Without it a self write matched the
     * global entry the same agent had created (a global entry keeps its creator in
     * {@code sourceAgentId}), and the {@code $set} flipped the shared memory to
     * {@code self} — every other agent silently lost it. A model saving "a private
     * note" under a key it had once shared was enough to trigger it.
     */
    static Bson buildUpsertFilter(UserMemoryEntry entry) {
        if (entry.visibility() == Visibility.global) {
            // Global: single shared entry per (userId, key)
            return and(eq(FIELD_USER_ID, entry.userId()), eq(FIELD_KEY, entry.key()), eq(FIELD_VISIBILITY, Visibility.global.name()));
        }
        // Self/Group: per-agent entries, never the shared global one
        return and(eq(FIELD_USER_ID, entry.userId()), eq(FIELD_KEY, entry.key()), eq(FIELD_SOURCE_AGENT_ID, entry.sourceAgentId()),
                ne(FIELD_VISIBILITY, Visibility.global.name()));
    }

    // === Document conversion ===

    private UserMemoryEntry documentToEntry(Document doc) {
        String visStr = doc.getString(FIELD_VISIBILITY);
        Visibility vis;
        try {
            vis = visStr != null ? Visibility.valueOf(visStr) : Visibility.self;
        } catch (IllegalArgumentException e) {
            vis = Visibility.self;
        }

        String createdAtStr = doc.getString(FIELD_CREATED_AT);
        String updatedAtStr = doc.getString(FIELD_UPDATED_AT);

        return new UserMemoryEntry(doc.getObjectId("_id") != null ? doc.getObjectId("_id").toHexString() : null, doc.getString(FIELD_USER_ID),
                doc.getString(FIELD_KEY), doc.get(FIELD_VALUE), doc.getString(FIELD_CATEGORY), vis, doc.getString(FIELD_SOURCE_AGENT_ID),
                doc.getList(FIELD_GROUP_IDS, String.class, List.of()), doc.getString(FIELD_SOURCE_CONVERSATION_ID),
                doc.getBoolean(FIELD_CONFLICTED, false), doc.getInteger(FIELD_ACCESS_COUNT, 0),
                createdAtStr != null ? Instant.parse(createdAtStr) : null, updatedAtStr != null ? Instant.parse(updatedAtStr) : null,
                UserMemoryEntry.Assessment.parse(doc.getString(FIELD_ASSESSMENT)), doc.getString(FIELD_SUPERSEDED_BY),
                doc.getList(FIELD_SOURCE_ENTRY_IDS, String.class, List.of()),
                lastWriterOf(doc.getString(FIELD_LAST_WRITER_AGENT_ID), doc.getString(FIELD_SOURCE_AGENT_ID)), originOf(doc.get(FIELD_ORIGIN)));
    }

    /**
     * The stored origin as text; a value of another type (written by hand or by a
     * later version) is still an origin, so it reads as tainted rather than failing
     * the recall or reading as untainted.
     */
    static String originOf(Object stored) {
        return stored == null ? null : blankToNull(String.valueOf(stored));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * What {@link #FIELD_LAST_WRITER_AGENT_ID} stores for {@code entry}'s write:
     * the writer it names, which is not always its owner — a rewrite of another
     * agent's global row, a Dream merge of the user's keys.
     */
    private static String writerOf(UserMemoryEntry entry) {
        return entry.lastWriterAgentId() != null && !entry.lastWriterAgentId().isBlank() ? entry.lastWriterAgentId() : NO_AGENT_WRITER;
    }

    /**
     * The entry's {@link UserMemoryEntry#lastWriterAgentId} from the stored field:
     * {@code null} for {@link #NO_AGENT_WRITER}, the owner when the field is
     * missing (an entry stored before writers were recorded).
     */
    private static String lastWriterOf(String stored, String owner) {
        if (stored == null) {
            return owner;
        }
        return stored.isEmpty() ? null : stored;
    }
}
