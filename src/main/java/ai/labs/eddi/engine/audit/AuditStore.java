/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.model.AuditEntryRef;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoWriteException;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.InsertManyOptions;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.bson.Document;

import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/**
 * MongoDB implementation of {@link IAuditStore}.
 * <p>
 * Uses a dedicated {@code audit_ledger} collection with insert-only semantics,
 * with exactly two exceptions, both GDPR Art. 17 erasure:
 * {@link #pseudonymizeByUserId} issues an {@code updateMany} to overwrite
 * {@code userId}, and {@link #redactEntry} replaces one row's content fields
 * with the redacted form the ledger service built. Nothing else mutates or
 * removes a stored entry — no {@code deleteOne()}, {@code deleteMany()},
 * {@code replaceOne()}, and no update of any other field.
 * <p>
 * That mutation does <em>not</em> invalidate the entry's HMAC: since the v3
 * canonical form the signature covers
 * {@link ai.labs.eddi.engine.audit.AuditHmac#identityToken}, which maps a user
 * identifier and its pseudonym to the same value — and since v5, a keyed
 * pseudonym, which is why v5 rows are pseudonymised per signing key. Rows
 * written under v1/v2 (which signed {@code userId} verbatim) do not verify
 * after pseudonymisation and are reported as such by the verification endpoint.
 * <p>
 * Annotated {@code @DefaultBean} so PostgreSQL can provide an alternative.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@DefaultBean
public class AuditStore implements IAuditStore {

    private static final String COLLECTION_NAME = "audit_ledger";

    // Document field names
    private static final String F_ID = "_id";
    private static final String F_CONVERSATION_ID = "conversationId";
    private static final String F_AGENT_ID = "agentId";
    private static final String F_AGENT_VERSION = "agentVersion";
    private static final String F_USER_ID = "userId";
    private static final String F_ENVIRONMENT = "environment";
    private static final String F_STEP_INDEX = "stepIndex";
    private static final String F_TASK_ID = "taskId";
    private static final String F_TASK_TYPE = "taskType";
    private static final String F_TASK_INDEX = "taskIndex";
    private static final String F_DURATION_MS = "durationMs";
    private static final String F_INPUT = "input";
    private static final String F_OUTPUT = "output";
    private static final String F_OUTPUT_DOCUMENT_ID = F_OUTPUT + ".documentId";
    private static final String F_LLM_DETAIL = "llmDetail";
    private static final String F_TOOL_CALLS = "toolCalls";
    private static final String F_ACTIONS = "actions";
    private static final String F_COST = "cost";
    private static final String F_TIMESTAMP = "timestamp";
    private static final String F_HMAC = "hmac";
    private static final String F_AGENT_SIGNATURE = "agentSignature";
    private static final String F_SEQUENCE = "sequence";

    /** MongoDB's {@code E11000 duplicate key} error code. */
    private static final int DUPLICATE_KEY_ERROR = 11000;

    private final MongoCollection<Document> collection;

    /**
     * Supplies the keyed pseudonyms v5 rows need; absent for a store built outside
     * CDI, which then pseudonymises every row with the caller's pseudonym as it
     * always did.
     */
    private final Instance<AuditKeyring> keyring;

    public AuditStore(MongoDatabase database) {
        this(database, null);
    }

    @Inject
    public AuditStore(MongoDatabase database, Instance<AuditKeyring> keyring) {
        this.keyring = keyring;
        this.collection = database.getCollection(COLLECTION_NAME);

        // Create indexes for efficient querying
        collection.createIndex(Indexes.ascending(F_CONVERSATION_ID));
        collection.createIndex(Indexes.ascending(F_AGENT_ID, F_AGENT_VERSION));
        collection.createIndex(Indexes.descending(F_TIMESTAMP));
        // GDPR export (getEntriesByUserId) and erasure (pseudonymizeByUserId) both
        // select on userId. audit_ledger is the largest, append-only, never-pruned
        // collection in the system and both operations are legally deadline-bound,
        // so without this they are full collection scans — and updateMany holds a
        // write lock for the duration.
        collection.createIndex(Indexes.ascending(F_USER_ID));
        // The erasure sweep's paged read sorts by (timestamp, _id); this serves filter
        // and sort together.
        collection.createIndex(Indexes.compoundIndex(Indexes.ascending(F_USER_ID), Indexes.descending(F_TIMESTAMP), Indexes.descending(F_ID)));
        // Per-conversation reads sort by timestamp descending; the compound index
        // serves the filter and the sort together, so large conversations stop
        // hitting MongoDB's in-memory sort limit. It also backs maxSequence.
        collection.createIndex(Indexes.compoundIndex(Indexes.ascending(F_CONVERSATION_ID), Indexes.descending(F_TIMESTAMP)));
        collection.createIndex(Indexes.compoundIndex(Indexes.ascending(F_CONVERSATION_ID), Indexes.descending(F_SEQUENCE)));
        // The administrative-action listing selects one taskId (ai.labs.admin) among
        // every pipeline task's entries; without this it walks the timestamp index
        // across the whole ledger. _id is the tie-breaker of that listing's sort. The
        // (taskId, timestamp) index of earlier releases has another name, so this one
        // is built next to it; the old one stays and may be dropped by hand.
        collection.createIndex(Indexes.compoundIndex(Indexes.ascending(F_TASK_ID), Indexes.descending(F_TIMESTAMP), Indexes.descending(F_ID)));
    }

    /**
     * Insert one entry, treating "already stored" as success — see
     * {@link #appendBatch} for why the retry path needs that.
     */
    @Override
    public void appendEntry(AuditEntry entry) {
        try {
            collection.insertOne(toDocument(entry));
        } catch (MongoWriteException e) {
            if (e.getError().getCode() != DUPLICATE_KEY_ERROR) {
                throw e;
            }
        }
    }

    /**
     * Insert a batch, unordered and duplicate-tolerant.
     * <p>
     * Unordered so one rejected document does not stop the ones behind it — an
     * ordered {@code insertMany} persists the prefix and abandons the rest, which
     * combined with the ledger's whole-batch retry meant a single bad entry
     * discarded three flush windows of unrelated conversations' records.
     * Duplicate-key errors are ignored for the same reason the PostgreSQL insert
     * carries {@code ON CONFLICT (id) DO NOTHING}: a retry of a partially-applied
     * batch must be able to re-offer the documents that already landed. Every other
     * write error is still raised, so a genuinely broken store is not hidden.
     * <p>
     * <strong>A write-concern error is not a duplicate.</strong>
     * {@code MongoBulkWriteException} is also how the driver reports a failure of
     * the write concern itself — a {@code w=majority} acknowledgement timing out
     * during a replica-set election, say — and in that shape
     * {@link MongoBulkWriteException#getWriteErrors()} is <em>empty</em> while
     * {@link MongoBulkWriteException#getWriteConcernError()} is set. Filtering only
     * the per-document errors therefore returned normally for a batch whose
     * durability was never confirmed: {@code AuditLedgerService} cleared its
     * in-flight batch, reset its failure counter and left the chain counters past
     * positions a rollback could still erase — no retry, no dead-letter record, no
     * dropped-counter increment, and {@code /auditstore/verify} reporting the
     * conversation {@code BROKEN} later on. The production connection string sets
     * {@code w=majority}, so this is the ordinary failover shape rather than an
     * exotic one.
     */
    @Override
    public void appendBatch(List<AuditEntry> entries) {
        if (entries == null || entries.isEmpty())
            return;

        List<Document> documents = new ArrayList<>(entries.size());
        for (AuditEntry entry : entries) {
            documents.add(toDocument(entry));
        }

        try {
            collection.insertMany(documents, new InsertManyOptions().ordered(false));
        } catch (MongoBulkWriteException e) {
            if (e.getWriteConcernError() != null) {
                throw e;
            }
            List<BulkWriteError> fatal = e.getWriteErrors().stream()
                    .filter(error -> error.getCode() != DUPLICATE_KEY_ERROR)
                    .toList();
            if (!fatal.isEmpty()) {
                throw e;
            }
        }
    }

    @Override
    public List<AuditEntry> getEntries(String conversationId, int skip, int limit) {
        Document filter = new Document(F_CONVERSATION_ID, conversationId);
        return query(filter, skip, limit);
    }

    @Override
    public List<AuditEntry> getEntriesByAgent(String agentId, Integer agentVersion, int skip, int limit) {
        Document filter = new Document(F_AGENT_ID, agentId);
        if (agentVersion != null) {
            filter.append(F_AGENT_VERSION, agentVersion);
        }
        return query(filter, skip, limit);
    }

    @Override
    public long countByConversation(String conversationId) {
        return collection.countDocuments(new Document(F_CONVERSATION_ID, conversationId));
    }

    @Override
    public List<AuditEntry> getEntriesByUserId(String userId, int skip, int limit) {
        Document filter = new Document(F_USER_ID, userId);
        // A unique tie-breaker: timestamps are floored to milliseconds, and the erasure
        // sweep pages through this read. Without one, a page boundary inside a tie
        // group
        // could return a row on neither page, and an erased user's row stayed
        // unredacted. Served by the (userId, timestamp desc, _id desc) index.
        return query(filter, new Document(F_TIMESTAMP, -1).append(F_ID, -1), skip, limit);
    }

    @Override
    public List<AuditEntry> getEntriesByTask(String taskId, String userId, int skip, int limit) {
        return getEntriesByTask(taskId, userId, null, skip, limit);
    }

    @Override
    public List<AuditEntry> getEntriesByTask(String taskId, String userId, String documentId, int skip, int limit) {
        Document filter = new Document(F_TASK_ID, taskId);
        if (userId != null) {
            filter.append(F_USER_ID, userId);
        }
        if (documentId != null) {
            filter.append(F_OUTPUT_DOCUMENT_ID, documentId);
        }
        // Timestamps are floored to milliseconds: without the unique tie-breaker a page
        // boundary among equal ones could show a record on neither page, or on both.
        return query(filter, new Document(F_TIMESTAMP, -1).append(F_ID, -1), skip, limit);
    }

    @Override
    public long maxSequence(String conversationId) {
        Document highest = findHighestSequence(conversationId);
        return highest == null ? AuditEntry.UNSEQUENCED : readSequence(highest);
    }

    /** The conversation's document with the highest sequence, or null for none. */
    private Document findHighestSequence(String conversationId) {
        return collection.find(new Document(F_CONVERSATION_ID, conversationId))
                .sort(new Document(F_SEQUENCE, -1))
                .projection(new Document(F_SEQUENCE, 1))
                .limit(1)
                .first();
    }

    /**
     * The same single read as {@link #maxSequence}: no document at all is
     * {@link IAuditStore#NO_ENTRIES}; a document without a numeric sequence (a
     * legacy row — a missing field sorts last on a descending sort, so the first
     * document lacks one only when every row does) is
     * {@link AuditEntry#UNSEQUENCED}.
     */
    @Override
    public long maxSequenceOrNoEntries(String conversationId) {
        return seedAnswer(findHighestSequence(conversationId));
    }

    /**
     * {@link IAuditStore#NO_ENTRIES} only when no document was found — never
     * derived from the value read. Any negative or non-numeric sequence (a legacy
     * row, or a corrupt or hand-edited one holding -2 or less) answers
     * {@link AuditEntry#UNSEQUENCED}, so the ledger counts the rows instead of
     * re-issuing positions from 0.
     */
    static long seedAnswer(Document highest) {
        if (highest == null) {
            return NO_ENTRIES;
        }
        long sequence = readSequence(highest);
        return sequence >= 0 ? sequence : AuditEntry.UNSEQUENCED;
    }

    @Override
    public Map<String, Long> maxSequences(Collection<String> conversationIds) {
        Map<String, Long> result = new LinkedHashMap<>();
        if (conversationIds.isEmpty()) {
            return result;
        }
        conversationIds.forEach(id -> result.put(id, AuditEntry.UNSEQUENCED));
        // $sort on the (conversationId, sequence desc) index followed by $group/$first
        // is answered from the index (one key per conversation), unlike $max, which
        // would read every entry of every conversation in the batch.
        collection.aggregate(List.of(
                new Document("$match", new Document(F_CONVERSATION_ID, new Document("$in", new ArrayList<>(conversationIds)))),
                new Document("$sort", new Document(F_CONVERSATION_ID, 1).append(F_SEQUENCE, -1)),
                new Document("$group", new Document("_id", "$" + F_CONVERSATION_ID).append(F_SEQUENCE, new Document("$first", "$" + F_SEQUENCE)))))
                .forEach(doc -> result.put(doc.getString("_id"), readSequence(doc)));
        return result;
    }

    /**
     * One branch per conversation, so that each walks the (conversationId,
     * sequence) index from the start of its conversation and stops at the first
     * signed entry. A $group over the batch would read every entry of all of them.
     */
    @Override
    public Map<String, Long> firstSignedSequences(Collection<String> conversationIds) {
        Map<String, Long> result = new HashMap<>();
        List<Document> pipeline = new ArrayList<>();
        for (String conversationId : new LinkedHashSet<>(conversationIds)) {
            List<Document> branch = List.of(
                    new Document("$match", new Document(F_CONVERSATION_ID, conversationId).append(F_SEQUENCE, new Document("$gte", 0L))
                            .append(F_HMAC, new Document("$regex", "\\S"))),
                    new Document("$sort", new Document(F_SEQUENCE, 1)),
                    new Document("$limit", 1),
                    new Document("$project", new Document(F_CONVERSATION_ID, 1).append(F_SEQUENCE, 1)));
            if (pipeline.isEmpty()) {
                pipeline.addAll(branch);
            } else {
                pipeline.add(new Document("$unionWith", new Document("coll", COLLECTION_NAME).append("pipeline", branch)));
            }
        }
        if (!pipeline.isEmpty()) {
            collection.aggregate(pipeline).forEach(doc -> result.put(doc.getString(F_CONVERSATION_ID), readSequence(doc)));
        }
        return result;
    }
    // ==================== Private Helpers ====================

    @Override
    public List<AuditEntry> getEntriesInChainOrder(String conversationId, int skip, int limit) {
        // Served by the (conversationId, sequence desc) index; _id breaks ties between
        // rows without a sequence or with a repeated one, so paging reads each row
        // once.
        return query(new Document(F_CONVERSATION_ID, conversationId), new Document(F_SEQUENCE, -1).append(F_ID, -1), skip, limit);
    }

    private List<AuditEntry> query(Document filter, int skip, int limit) {
        return query(filter, new Document(F_TIMESTAMP, -1), skip, limit);
    }

    private List<AuditEntry> query(Document filter, Document sort, int skip, int limit) {
        List<AuditEntry> result = new ArrayList<>();
        var iterable = collection.find(filter).sort(sort);

        if (skip > 0)
            iterable.skip(skip);
        if (limit > 0)
            iterable.limit(limit);

        for (Document doc : iterable) {
            result.add(fromDocument(doc));
        }
        return result;
    }

    private static Document toDocument(AuditEntry entry) {
        Document doc = new Document();
        doc.put(F_ID, entry.id());
        doc.put(F_CONVERSATION_ID, entry.conversationId());
        doc.put(F_AGENT_ID, entry.agentId());
        doc.put(F_AGENT_VERSION, entry.agentVersion());
        doc.put(F_USER_ID, entry.userId());
        doc.put(F_ENVIRONMENT, entry.environment());
        doc.put(F_STEP_INDEX, entry.stepIndex());
        doc.put(F_TASK_ID, entry.taskId());
        doc.put(F_TASK_TYPE, entry.taskType());
        doc.put(F_TASK_INDEX, entry.taskIndex());
        doc.put(F_DURATION_MS, entry.durationMs());
        if (entry.input() != null)
            doc.put(F_INPUT, new Document(entry.input()));
        if (entry.output() != null)
            doc.put(F_OUTPUT, new Document(entry.output()));
        if (entry.llmDetail() != null)
            doc.put(F_LLM_DETAIL, new Document(entry.llmDetail()));
        if (entry.toolCalls() != null)
            doc.put(F_TOOL_CALLS, new Document(entry.toolCalls()));
        if (entry.actions() != null)
            doc.put(F_ACTIONS, entry.actions());
        doc.put(F_COST, entry.cost());
        if (entry.timestamp() != null)
            doc.put(F_TIMESTAMP, Date.from(entry.timestamp()));
        if (entry.hmac() != null)
            doc.put(F_HMAC, entry.hmac());
        if (entry.agentSignature() != null)
            doc.put(F_AGENT_SIGNATURE, entry.agentSignature());
        doc.put(F_SEQUENCE, entry.sequence());
        return doc;
    }

    private static AuditEntry fromDocument(Document doc) {
        return new AuditEntry(doc.getString(F_ID), doc.getString(F_CONVERSATION_ID), doc.getString(F_AGENT_ID), doc.getInteger(F_AGENT_VERSION),
                doc.getString(F_USER_ID), doc.getString(F_ENVIRONMENT), doc.getInteger(F_STEP_INDEX, 0), doc.getString(F_TASK_ID),
                doc.getString(F_TASK_TYPE), doc.getInteger(F_TASK_INDEX, 0), doc.getLong(F_DURATION_MS) != null ? doc.getLong(F_DURATION_MS) : 0L,
                doc.get(F_INPUT) instanceof Document d ? new LinkedHashMap<>(d) : null,
                doc.get(F_OUTPUT) instanceof Document d ? new LinkedHashMap<>(d) : null,
                doc.get(F_LLM_DETAIL) instanceof Document d ? new LinkedHashMap<>(d) : null,
                doc.get(F_TOOL_CALLS) instanceof Document d ? new LinkedHashMap<>(d) : null, doc.getList(F_ACTIONS, String.class),
                doc.getDouble(F_COST) != null ? doc.getDouble(F_COST) : 0.0,
                doc.getDate(F_TIMESTAMP) != null ? doc.getDate(F_TIMESTAMP).toInstant() : null, doc.getString(F_HMAC),
                doc.getString(F_AGENT_SIGNATURE), readSequence(doc));
    }

    /**
     * Read the chain position, tolerating documents written before the field
     * existed (and any numeric BSON type the driver hands back).
     */
    private static long readSequence(Document doc) {
        Object raw = doc.get(F_SEQUENCE);
        return raw instanceof Number n ? n.longValue() : AuditEntry.UNSEQUENCED;
    }

    /**
     * Pseudonymisation is HMAC-preserving for v3+ rows — see the class javadoc.
     * <p>
     * v5 rows sign a <em>keyed</em> pseudonym, so each key's rows get the pseudonym
     * computed under that key first; the blanket {@code updateMany} then gives
     * every remaining row — v1 to v4, unsigned, or signed with a key this
     * deployment no longer holds — the caller's pseudonym, as before.
     */
    @Override
    public long pseudonymizeByUserId(String userId, String pseudonym) {
        long modified = 0;
        for (var keyed : keyedPseudonymsFor(userId).entrySet()) {
            modified += collection
                    .updateMany(Filters.and(Filters.eq(F_USER_ID, userId), Filters.regex(F_HMAC, "^" + Pattern.quote("v5:" + keyed.getKey() + ":"))),
                            new Document("$set", new Document(F_USER_ID, keyed.getValue())))
                    .getModifiedCount();
        }
        return modified + collection.updateMany(
                new Document(F_USER_ID, userId),
                new Document("$set", new Document(F_USER_ID, pseudonym))).getModifiedCount();
    }

    /**
     * Rewrites only the fields {@link IAuditStore#redactEntry} names, conditional
     * on the stored HMAC — {@code Filters.eq(hmac, null)} also matches a document
     * without the field, which is how an unsigned entry is stored.
     */
    @Override
    public boolean redactEntry(AuditEntry redacted, String expectedHmac) {
        Document set = new Document(F_USER_ID, redacted.userId());
        Document unset = new Document();
        putOrUnset(set, unset, F_INPUT, redacted.input() != null ? new Document(redacted.input()) : null);
        putOrUnset(set, unset, F_OUTPUT, redacted.output() != null ? new Document(redacted.output()) : null);
        putOrUnset(set, unset, F_LLM_DETAIL, redacted.llmDetail() != null ? new Document(redacted.llmDetail()) : null);
        putOrUnset(set, unset, F_TOOL_CALLS, redacted.toolCalls() != null ? new Document(redacted.toolCalls()) : null);
        putOrUnset(set, unset, F_HMAC, redacted.hmac());
        putOrUnset(set, unset, F_AGENT_SIGNATURE, redacted.agentSignature());
        Document update = new Document("$set", set);
        if (!unset.isEmpty()) {
            update.append("$unset", unset);
        }
        return collection.updateOne(Filters.and(Filters.eq(F_ID, redacted.id()), Filters.eq(F_HMAC, expectedHmac)), update)
                .getModifiedCount() == 1;
    }

    private static void putOrUnset(Document set, Document unset, String field, Object value) {
        if (value != null) {
            set.put(field, value);
        } else {
            unset.put(field, "");
        }
    }

    private Map<String, String> keyedPseudonymsFor(String userId) {
        if (keyring == null || !keyring.isResolvable()) {
            return Map.of();
        }
        return keyring.get().keyedPseudonymsFor(userId);
    }

    @Override
    public boolean supportsSequence() {
        return true;
    }

    // === Checkpoints ===

    /**
     * Served by the {@code timestamp} index: a range on it, read in index order, so
     * there is no sort stage and nothing is read beyond the page.
     */
    @Override
    public List<AuditEntryRef> getEntryRefsByTimeRange(Instant fromInclusive, Instant toExclusive, int limit) {
        List<AuditEntryRef> result = new ArrayList<>();
        var rows = collection
                .find(Filters.and(Filters.gte(F_TIMESTAMP, Date.from(fromInclusive)), Filters.lt(F_TIMESTAMP, Date.from(toExclusive))))
                .projection(new Document(F_CONVERSATION_ID, 1).append(F_SEQUENCE, 1).append(F_TIMESTAMP, 1).append(F_HMAC, 1)
                        .append(F_AGENT_SIGNATURE, 1))
                .sort(new Document(F_TIMESTAMP, 1)).limit(Math.max(1, limit));
        for (Document doc : rows) {
            result.add(new AuditEntryRef(doc.getString(F_ID), doc.getString(F_CONVERSATION_ID), readSequence(doc),
                    doc.getDate(F_TIMESTAMP).toInstant(), doc.getString(F_HMAC), doc.getString(F_AGENT_SIGNATURE)));
        }
        return result;
    }

    @Override
    public List<AuditEntry> getEntriesByIds(Collection<String> ids) {
        List<AuditEntry> result = new ArrayList<>();
        if (ids == null || ids.isEmpty()) {
            return result;
        }
        for (Document doc : collection.find(Filters.in(F_ID, new ArrayList<>(ids)))) {
            result.add(fromDocument(doc));
        }
        return result;
    }
}
