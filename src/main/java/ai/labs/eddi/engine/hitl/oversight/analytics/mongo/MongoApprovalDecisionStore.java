/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.oversight.analytics.mongo;

import ai.labs.eddi.engine.hitl.oversight.OversightJson;
import ai.labs.eddi.engine.hitl.oversight.analytics.ApprovalDecision;
import ai.labs.eddi.engine.hitl.oversight.analytics.DecisionFilter;
import ai.labs.eddi.engine.hitl.oversight.analytics.IApprovalDecisionStore;
import com.mongodb.MongoException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Sorts;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.exists;
import static com.mongodb.client.model.Filters.gt;
import static com.mongodb.client.model.Filters.gte;
import static com.mongodb.client.model.Filters.lt;
import static com.mongodb.client.model.Filters.ne;
import static com.mongodb.client.model.Filters.or;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.inc;
import static com.mongodb.client.model.Updates.set;
import static com.mongodb.client.model.Updates.unset;

/**
 * MongoDB implementation of {@link IApprovalDecisionStore}: collection
 * {@code approval_decisions}. The indexed fields are top-level; the rest of the
 * row is the JSON in {@code data} (without {@code userId} and
 * {@code decidedBy}, which live only in their own fields so an erasure is a
 * plain field update). Times are epoch milliseconds, as in the PostgreSQL
 * table.
 *
 * @since 6.7.0
 */
@ApplicationScoped
@DefaultBean
public class MongoApprovalDecisionStore implements IApprovalDecisionStore {

    static final String COLLECTION = "approval_decisions";
    private static final int DUPLICATE_KEY = 11000;

    static final String ID = "_id";
    static final String AGENT_ID = "agentId";
    static final String GROUP_ID = "groupId";
    static final String CATEGORY = "category";
    static final String DECIDED_AT = "decidedAt";
    static final String SURFACE = "surface";
    static final String PAUSE_TYPE = "pauseType";
    static final String CHANNEL = "channel";
    static final String AGENT_VERSION = "agentVersion";
    static final String USER_ID = "userId";
    static final String DECIDED_BY = "decidedBy";
    static final String DATA = "data";
    static final String PENDING_CHECK = "pendingCheck";
    static final String SETTLE_VERSION = "settleVersion";
    /**
     * Whether settling a pending row owes earned autonomy a hand-off (absent:
     * true).
     */
    static final String HAND_OFF = "handOff";
    /** Rows that are not pending — what every read sees. */
    private static final Bson SETTLED = ne(PENDING_CHECK, true);

    private final MongoCollection<Document> collection;

    @Inject
    public MongoApprovalDecisionStore(MongoDatabase database) {
        this.collection = database.getCollection(COLLECTION);
        collection.createIndex(Indexes.compoundIndex(Indexes.ascending(AGENT_ID), Indexes.ascending(CATEGORY), Indexes.descending(DECIDED_AT)),
                new IndexOptions().name("idx_decision_agent_category"));
        collection.createIndex(Indexes.compoundIndex(Indexes.ascending(GROUP_ID), Indexes.ascending(CATEGORY), Indexes.descending(DECIDED_AT)),
                new IndexOptions().name("idx_decision_group_category").partialFilterExpression(exists(GROUP_ID, true)));
        collection.createIndex(Indexes.descending(DECIDED_AT), new IndexOptions().name("idx_decision_decided"));
        collection.createIndex(Indexes.ascending(USER_ID), new IndexOptions().name("idx_decision_user").sparse(true));
        collection.createIndex(Indexes.ascending(DECIDED_BY), new IndexOptions().name("idx_decision_decider"));
        collection.createIndex(Indexes.ascending(PENDING_CHECK, ID),
                new IndexOptions().name("idx_decision_pending").partialFilterExpression(eq(PENDING_CHECK, true)));
    }

    @Override
    public boolean insertIfAbsent(ApprovalDecision decision) {
        try {
            collection.insertOne(toDocument(decision).append(SETTLE_VERSION, INITIAL_VERSION));
            return true;
        } catch (MongoException e) {
            if (e.getCode() == DUPLICATE_KEY) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public boolean insertPendingIfAbsent(ApprovalDecision decision, boolean handOff, long version) {
        try {
            collection.insertOne(toDocument(decision).append(PENDING_CHECK, true).append(SETTLE_VERSION, version).append(HAND_OFF, handOff));
            return true;
        } catch (MongoException e) {
            if (e.getCode() == DUPLICATE_KEY) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public List<ApprovalDecision> query(DecisionFilter filter, int skip, int limit) {
        return find(toBson(filter), skip, limit);
    }

    @Override
    public List<ApprovalDecision> queryIncludingPending(DecisionFilter filter, int skip, int limit) {
        return find(toBson(filter, false), skip, limit);
    }

    private List<ApprovalDecision> find(Bson filter, int skip, int limit) {
        List<ApprovalDecision> rows = new ArrayList<>();
        if (limit <= 0) {
            // limit(0) means "no limit" to MongoDB.
            return rows;
        }
        for (Document doc : collection.find(filter).sort(Sorts.orderBy(Sorts.descending(DECIDED_AT), Sorts.descending(ID)))
                .skip(Math.max(0, skip)).limit(Math.max(0, limit)).batchSize(1000)) {
            rows.add(fromDocument(doc));
        }
        return rows;
    }

    @Override
    public long count(DecisionFilter filter) {
        return collection.countDocuments(toBson(filter));
    }

    @Override
    public long deleteDecidedBefore(Instant cutoff) {
        return collection.deleteMany(lt(DECIDED_AT, cutoff.toEpochMilli())).getDeletedCount();
    }

    @Override
    public List<ApprovalDecision> readByUser(String userId, int limit) {
        List<ApprovalDecision> rows = new ArrayList<>();
        if (limit <= 0) {
            return rows;
        }
        for (Document doc : collection.find(and(or(eq(USER_ID, userId), eq(DECIDED_BY, userId)), SETTLED)).limit(limit)) {
            rows.add(fromDocument(doc));
        }
        return rows;
    }

    @Override
    public long eraseUser(String userId, String pseudonym) {
        long changed = collection.updateMany(eq(USER_ID, userId), combine(set(USER_ID, null), inc(SETTLE_VERSION, 1L))).getModifiedCount();
        changed += collection.updateMany(eq(DECIDED_BY, userId), combine(set(DECIDED_BY, pseudonym), inc(SETTLE_VERSION, 1L)))
                .getModifiedCount();
        return changed;
    }

    @Override
    public List<ApprovalDecision> readByDecider(String decidedBy, int limit) {
        List<ApprovalDecision> rows = new ArrayList<>();
        if (limit <= 0) {
            // limit(0) is "no limit" to the driver; PostgreSQL's LIMIT 0 reads nothing.
            return rows;
        }
        for (Document doc : collection.find(and(eq(DECIDED_BY, decidedBy), SETTLED)).limit(limit)) {
            rows.add(fromDocument(doc));
        }
        return rows;
    }

    @Override
    public long eraseDecider(String decidedBy, String pseudonym) {
        // Bumps the settlement version as eraseUser does: a pending row's settlement
        // read the decider before this write and must not put it back.
        return collection.updateMany(eq(DECIDED_BY, decidedBy), combine(set(DECIDED_BY, pseudonym), inc(SETTLE_VERSION, 1L)))
                .getModifiedCount();
    }

    @Override
    public boolean updateIdentities(String id, long expectedVersion, String userId, String decidedBy, boolean pending) {
        Bson mark = pending ? set(PENDING_CHECK, true) : combine(unset(PENDING_CHECK), unset(HAND_OFF));
        // A document stored before the version existed has no field; pendingCheck reads
        // it
        // as the initial version, so the initial version must match it too.
        Bson version = expectedVersion == INITIAL_VERSION
                ? or(eq(SETTLE_VERSION, INITIAL_VERSION), exists(SETTLE_VERSION, false))
                : eq(SETTLE_VERSION, expectedVersion);
        return collection.updateOne(and(eq(ID, id), version),
                combine(set(USER_ID, userId), set(DECIDED_BY, decidedBy), mark, inc(SETTLE_VERSION, 1L))).getMatchedCount() > 0;
    }

    @Override
    public List<Pending> pendingCheck(String afterId, int limit, Instant from, Instant to) {
        List<Pending> rows = new ArrayList<>();
        if (limit <= 0) {
            // limit(0) means "no limit" to MongoDB.
            return rows;
        }
        List<Bson> parts = new ArrayList<>();
        parts.add(eq(PENDING_CHECK, true));
        if (afterId != null) {
            parts.add(gt(ID, afterId));
        }
        // decidedAt 0 is a row without a decision time: the caller places it.
        if (from != null) {
            parts.add(or(gte(DECIDED_AT, from.toEpochMilli()), eq(DECIDED_AT, 0L)));
        }
        if (to != null) {
            parts.add(or(lt(DECIDED_AT, to.toEpochMilli()), eq(DECIDED_AT, 0L)));
        }
        for (Document doc : collection.find(and(parts)).sort(Sorts.ascending(ID)).limit(limit)) {
            Object version = doc.get(SETTLE_VERSION);
            rows.add(new Pending(fromDocument(doc), version instanceof Number n ? n.longValue() : INITIAL_VERSION,
                    !Boolean.FALSE.equals(doc.get(HAND_OFF))));
        }
        return rows;
    }

    public static Document toDocument(ApprovalDecision d) {
        Document doc = new Document(ID, d.id());
        doc.put(AGENT_ID, d.agentId());
        if (d.groupId() != null) {
            doc.put(GROUP_ID, d.groupId());
        }
        doc.put(CATEGORY, d.category());
        doc.put(DECIDED_AT, d.decidedAt() != null ? d.decidedAt().toEpochMilli() : 0L);
        doc.put(SURFACE, d.surface());
        doc.put(PAUSE_TYPE, d.pauseType());
        doc.put(CHANNEL, d.channel());
        doc.put(AGENT_VERSION, d.agentVersion());
        doc.put(USER_ID, d.userId());
        doc.put(DECIDED_BY, d.decidedBy());
        doc.put(DATA, OversightJson.write(d.withoutPersonalFields()));
        return doc;
    }

    public static ApprovalDecision fromDocument(Document doc) {
        ApprovalDecision stored = OversightJson.read(doc.getString(DATA), ApprovalDecision.class);
        return stored.withPersonalFields(doc.getString(USER_ID), doc.getString(DECIDED_BY));
    }

    static Bson toBson(DecisionFilter f) {
        return toBson(f, true);
    }

    /** The filter; with {@code settledOnly}, pending rows are left out. */
    static Bson toBson(DecisionFilter f, boolean settledOnly) {
        List<Bson> parts = new ArrayList<>();
        if (settledOnly) {
            parts.add(SETTLED);
        }
        if (f.agentId() != null) {
            parts.add(eq(AGENT_ID, f.agentId()));
        }
        if (f.groupId() != null) {
            parts.add(eq(GROUP_ID, f.groupId()));
        }
        if (f.category() != null) {
            parts.add(eq(CATEGORY, f.category()));
        }
        if (f.from() != null) {
            parts.add(gte(DECIDED_AT, f.from().toEpochMilli()));
        }
        if (f.to() != null) {
            parts.add(lt(DECIDED_AT, f.to().toEpochMilli()));
        }
        if (f.surface() != null) {
            parts.add(eq(SURFACE, f.surface()));
        }
        if (f.pauseType() != null) {
            parts.add(eq(PAUSE_TYPE, f.pauseType()));
        }
        if (f.channel() != null) {
            parts.add(eq(CHANNEL, f.channel()));
        }
        if (f.agentVersion() != null) {
            parts.add(eq(AGENT_VERSION, f.agentVersion()));
        }
        // An empty $and is rejected by MongoDB: no predicate matches every row.
        return parts.isEmpty() ? new Document() : and(parts);
    }
}
