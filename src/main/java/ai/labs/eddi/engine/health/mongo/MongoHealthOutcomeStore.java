/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.IHealthOutcomeStore;
import ai.labs.eddi.engine.health.model.HealthFeedCursor;
import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeCount;
import ai.labs.eddi.engine.health.model.HealthOutcomeRevision;
import ai.labs.eddi.engine.health.model.HealthPortfolioSessions;
import ai.labs.eddi.engine.health.model.HealthSessionQuery;
import ai.labs.eddi.engine.health.model.HealthUsageQuery;
import com.mongodb.MongoCommandException;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.DeleteOneModel;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.InsertOneModel;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.model.WriteModel;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.jboss.logging.Logger;
import org.bson.conversions.Bson;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.exists;
import static com.mongodb.client.model.Filters.gt;
import static com.mongodb.client.model.Filters.gte;
import static com.mongodb.client.model.Filters.in;
import static com.mongodb.client.model.Filters.lt;
import static com.mongodb.client.model.Filters.lte;
import static com.mongodb.client.model.Filters.ne;
import static com.mongodb.client.model.Filters.or;

/**
 * MongoDB implementation of {@link IHealthOutcomeStore}: collection
 * {@code healthoutcomes}, one document per session, {@code _id}
 * {@code <conversationId>|<sessionNo>}, written by an update conditional on its
 * {@code revision} (an insert for a new session). {@code day} is an ISO
 * {@code yyyy-MM-dd} string, as in {@code healthturns}. The incremental feed's
 * cursor (its watermark and the overlap replay's position) lives in
 * {@code healthrollupstate} (the rollup's own state collection) as the one
 * document {@value #WATERMARK_ID}. Rating marks a shutdown could not store wait
 * in {@code healthpendingmarks}, one document per conversation ({@code _id} the
 * conversation id, {@code at} its time, {@code revision} a random value each
 * save sets; absent on a document an older node wrote).
 */
@ApplicationScoped
@DefaultBean
public class MongoHealthOutcomeStore implements IHealthOutcomeStore {

    private static final Logger LOGGER = Logger.getLogger(MongoHealthOutcomeStore.class);

    static final String COLLECTION = "healthoutcomes";
    static final String STATE_COLLECTION = "healthrollupstate";
    static final String WATERMARK_ID = "outcomes";
    /** The orphan sweep's full-scan position, in the state collection. */
    static final String ORPHAN_SCAN_ID = "outcomes.orphan-scan";
    static final String PENDING_COLLECTION = "healthpendingmarks";
    /** The most pending marks one delete of a trim removes. */
    static final int TRIM_BATCH = 1_000;
    /**
     * The most count-select-and-delete rounds one trim runs; what is left over is
     * trimmed by the next. A full batch per round, then halving rounds for the last
     * {@code 2 * TRIM_BATCH}.
     */
    static final int TRIM_ROUNDS = 120;

    static final String FIELD_CONVERSATION = "conversationId";
    static final String FIELD_SESSION = "sessionNo";
    static final String FIELD_AGENT = "agentId";
    static final String FIELD_AGENT_VERSION = "agentVersion";
    static final String FIELD_USER = "userId";
    static final String FIELD_ORIGIN = "origin";
    static final String FIELD_ENGAGED = "engaged";
    static final String FIELD_STARTED = "startedAt";
    static final String FIELD_ENDED = "endedAt";
    static final String FIELD_TURNS = "turns";
    static final String FIELD_COST = "costUsd";
    static final String FIELD_FAILURES = "failures";
    static final String FIELD_OUTCOME = "outcome";
    static final String FIELD_EVIDENCE = "evidence";
    static final String FIELD_PROVISIONAL = "provisional";
    static final String FIELD_DAY = "day";
    static final String FIELD_DUE = "dueAt";
    static final String FIELD_FIRST_OUTPUT = "firstOutputStep";
    static final String FIELD_LAST_ACTIONS = "lastActions";
    static final String FIELD_EVALUATED = "evaluatedAt";
    /**
     * The store-internal rating mark ({@link IHealthOutcomeStore#markDue}); absent
     * when none is pending.
     */
    static final String FIELD_RATING_MARK = "ratingMarkAt";
    /**
     * The store-internal revision ({@link IHealthOutcomeStore#upsert}); absent on a
     * document written before it existed, read as {@code 0}. The same field name
     * holds a pending mark's revision ({@link IHealthOutcomeStore.PendingMark}),
     * set anew by every save; absent (read as {@code null}) on one an older node
     * wrote.
     */
    static final String FIELD_REVISION = "revision";
    static final String FIELD_AT = "at";
    static final String FIELD_REFS = "refs";
    static final String REFS_INDEX = "idx_health_outcomes_refs";
    /** MongoDB {@code IndexOptionsConflict} and {@code IndexKeySpecsConflict}. */
    private static final int INDEX_OPTIONS_CONFLICT = 85;
    private static final int INDEX_NOT_FOUND = 27;
    private static final int INDEX_KEY_SPECS_CONFLICT = 86;
    static final String FIELD_AFTER = "afterId";
    static final String FIELD_REPLAY_AT = "replayAt";
    static final String FIELD_REPLAY_AFTER = "replayAfterId";

    private final MongoCollection<Document> outcomes;
    private final MongoCollection<Document> state;
    private final MongoCollection<Document> pending;

    @Inject
    public MongoHealthOutcomeStore(MongoDatabase database) {
        this(database.getCollection(COLLECTION), database.getCollection(STATE_COLLECTION), database.getCollection(PENDING_COLLECTION));
        // The replay reads pending rating marks oldest first.
        pending.createIndex(Indexes.ascending(FIELD_AT), new IndexOptions().name("idx_health_pending_marks_at").background(true));
        // Reports and drill-down read an agent's days; erasure finds rows by user;
        // evaluation reads a conversation's rows and the due ones; retention deletes
        // by day; the orphan sweep reads recently evaluated rows.
        outcomes.createIndex(Indexes.ascending(FIELD_AGENT, FIELD_DAY), new IndexOptions().name("idx_health_outcomes_agent_day").background(true));
        outcomes.createIndex(Indexes.ascending(FIELD_CONVERSATION, FIELD_SESSION),
                new IndexOptions().name("idx_health_outcomes_conversation").background(true));
        outcomes.createIndex(Indexes.ascending(FIELD_USER), new IndexOptions().name("idx_health_outcomes_user").background(true));
        outcomes.createIndex(Indexes.ascending(FIELD_DAY), new IndexOptions().name("idx_health_outcomes_day").background(true));
        outcomes.createIndex(Indexes.ascending(FIELD_DUE), new IndexOptions().name("idx_health_outcomes_due").sparse(true).background(true));
        outcomes.createIndex(Indexes.ascending(FIELD_EVALUATED), new IndexOptions().name("idx_health_outcomes_evaluated").background(true));
        // Outcome events are matched by reference (H5). Partial, not sparse: a
        // compound sparse index takes every row that has agentId, so only a filter
        // keeps the sessions without references (most of them) out of it.
        createRefsIndex();
    }

    /**
     * The reference index; one created with other options under the same name (a
     * sparse one, by a build before) is dropped and created again — Mongo refuses a
     * changed definition under an existing name.
     */
    private void createRefsIndex() {
        Bson keys = Indexes.ascending(FIELD_AGENT, FIELD_REFS);
        IndexOptions options = new IndexOptions().name(REFS_INDEX).partialFilterExpression(exists(FIELD_REFS)).background(true);
        try {
            outcomes.createIndex(keys, options);
        } catch (MongoCommandException e) {
            if (e.getErrorCode() != INDEX_OPTIONS_CONFLICT && e.getErrorCode() != INDEX_KEY_SPECS_CONFLICT) {
                throw e;
            }
            try {
                outcomes.dropIndex(REFS_INDEX);
            } catch (MongoCommandException dropped) {
                // IndexNotFound: another node converted the index first
                if (dropped.getErrorCode() != INDEX_NOT_FOUND) {
                    throw dropped;
                }
            }
            outcomes.createIndex(keys, options);
        }
    }

    /** For tests: collections without index creation. */
    MongoHealthOutcomeStore(MongoCollection<Document> outcomes, MongoCollection<Document> state, MongoCollection<Document> pending) {
        this.outcomes = outcomes;
        this.state = state;
        this.pending = pending;
    }

    static String id(String conversationId, int sessionNo) {
        return conversationId + "|" + sessionNo;
    }

    @Override
    public Map<Integer, HealthOutcomeRevision> revisions(String conversationId) {
        try {
            Map<Integer, HealthOutcomeRevision> found = new LinkedHashMap<>();
            for (Document d : committed().find(eq(FIELD_CONVERSATION, conversationId))
                    .projection(Projections.include(FIELD_SESSION, FIELD_REVISION, FIELD_RATING_MARK))) {
                found.put(intValue(d.get(FIELD_SESSION)),
                        new HealthOutcomeRevision(number(d.get(FIELD_REVISION)), instant(d.getDate(FIELD_RATING_MARK))));
            }
            return found;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not read the health outcome revisions of a conversation", e);
        }
    }

    /**
     * The observed sessions: one conditional update each, on its id, revision and
     * rating mark — never an upsert (a row deleted meanwhile stays deleted) — whose
     * own matched count tells whether it was written. (An evaluation observes the
     * sessions of one range, usually one.) The new sessions are inserted only when
     * the conversation is still as observed: not when an observed session lost (the
     * evaluation judged from an outdated view, and the boundaries it drew may no
     * longer hold), and not when a session the evaluation did not observe is stored
     * now — another evaluation drew the boundaries since. Inserts are ordered by
     * session number and stop at the first one a row stored meanwhile refuses (a
     * duplicate key): the rest are this evaluation's view of what follows a session
     * it no longer decides. After inserting, the sessions are read again: one that
     * appeared meanwhile, neither observed nor inserted here, means two evaluations
     * inserted from different views at once, and every session of the conversation
     * is made due, so the due pass judges them from what is stored and removes what
     * no longer fits. The sessions that lost are made due in a bulk write.
     */
    @Override
    public Set<Integer> upsert(Collection<HealthOutcome> rows, Map<Integer, HealthOutcomeRevision> observed) {
        if (rows == null || rows.isEmpty()) {
            return Set.of();
        }
        oneConversation(rows);
        String conversationId = rows.iterator().next().conversationId();
        Map<Integer, HealthOutcomeRevision> seen = observed == null ? Map.of() : observed;
        try {
            List<HealthOutcome> updates = new ArrayList<>();
            List<HealthOutcome> inserts = new ArrayList<>();
            for (HealthOutcome row : rows) {
                if (seen.get(row.sessionNo()) != null) {
                    updates.add(row);
                } else {
                    inserts.add(row);
                }
            }
            inserts.sort(Comparator.comparingInt(HealthOutcome::sessionNo));
            Set<Integer> lost = new TreeSet<>(updateObserved(updates, seen));
            if (!inserts.isEmpty()) {
                Instant evaluatedAt = earliestEvaluatedAt(rows);
                boolean updateLost = !lost.isEmpty();
                boolean unobserved = !updateLost && !seen.keySet().containsAll(revisions(conversationId).keySet());
                if (updateLost || unobserved) {
                    inserts.forEach(row -> lost.add(row.sessionNo()));
                    if (unobserved) {
                        // Another evaluation stored sessions this one did not see: judged again.
                        makeConversationDue(conversationId, evaluatedAt);
                    }
                } else {
                    Set<Integer> refused = insertNew(inserts);
                    lost.addAll(refused);
                    Set<Integer> expected = new HashSet<>(seen.keySet());
                    inserts.forEach(row -> expected.add(row.sessionNo()));
                    if (!expected.containsAll(revisions(conversationId).keySet())) {
                        makeConversationDue(conversationId, evaluatedAt);
                    }
                }
            }
            makeLostDue(rows, lost);
            return lost;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not store health outcomes", e);
        }
    }

    /** The earliest {@code evaluatedAt} of the rows (now, when none has one). */
    private static Instant earliestEvaluatedAt(Collection<HealthOutcome> rows) {
        return rows.stream().map(HealthOutcome::evaluatedAt).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElseGet(Instant::now);
    }

    /**
     * Makes every session of a conversation due at the earlier of its due time and
     * {@code at}, without touching its rating mark or revision.
     */
    private void makeConversationDue(String conversationId, Instant at) {
        outcomes.updateMany(eq(FIELD_CONVERSATION, conversationId),
                List.of(new Document("$set", new Document(FIELD_DUE, new Document("$min", List.of("$" + FIELD_DUE, date(at)))))));
    }

    /**
     * Replaces the observed sessions, one conditional update each; returns those
     * that lost.
     */
    private Set<Integer> updateObserved(List<HealthOutcome> rows, Map<Integer, HealthOutcomeRevision> observed) {
        Set<Integer> lost = new TreeSet<>();
        for (HealthOutcome row : rows) {
            Bson filter = and(eq("_id", id(row.conversationId(), row.sessionNo())), unchangedSince(observed.get(row.sessionNo())));
            if (outcomes.updateOne(filter, replacePipeline(row)).getMatchedCount() == 0) {
                lost.add(row.sessionNo());
            }
        }
        return lost;
    }

    /**
     * Makes the sessions that lost due at the earlier of their due time and their
     * {@code evaluatedAt}, in one bulk write.
     */
    private void makeLostDue(Collection<HealthOutcome> rows, Set<Integer> lost) {
        if (lost.isEmpty()) {
            return;
        }
        List<WriteModel<Document>> writes = new ArrayList<>(lost.size());
        for (HealthOutcome row : rows) {
            if (lost.contains(row.sessionNo())) {
                Date due = date(row.evaluatedAt() == null ? Instant.now() : row.evaluatedAt());
                // $min skips a missing due time: a row without one takes this one.
                writes.add(new UpdateOneModel<>(eq("_id", id(row.conversationId(), row.sessionNo())),
                        List.of(new Document("$set", new Document(FIELD_DUE, new Document("$min", List.of("$" + FIELD_DUE, due)))))));
            }
        }
        outcomes.bulkWrite(writes, new BulkWriteOptions().ordered(false));
    }

    /**
     * Inserts the new sessions in session order, each starting at a fresh revision
     * ({@link HealthOutcomeRevision#firstOfNewRow}); an ordered write stops at the
     * first one a row stored meanwhile refuses. Returns that one and every one
     * after it.
     */
    private Set<Integer> insertNew(List<HealthOutcome> rows) {
        if (rows.isEmpty()) {
            return Set.of();
        }
        List<WriteModel<Document>> writes = new ArrayList<>(rows.size());
        for (HealthOutcome row : rows) {
            Document d = toDocument(row);
            d.put("_id", id(row.conversationId(), row.sessionNo()));
            d.put(FIELD_REVISION, HealthOutcomeRevision.firstOfNewRow());
            writes.add(new InsertOneModel<>(d));
        }
        try {
            outcomes.bulkWrite(writes, new BulkWriteOptions().ordered(true));
            return Set.of();
        } catch (MongoBulkWriteException e) {
            if (e.getWriteConcernError() != null) {
                // Rows may not be acknowledged: not the same as a complete insert.
                throw e;
            }
            int first = rows.size();
            for (BulkWriteError error : e.getWriteErrors()) {
                if (ErrorCategory.fromErrorCode(error.getCode()) != ErrorCategory.DUPLICATE_KEY) {
                    throw e;
                }
                first = Math.min(first, error.getIndex());
            }
            Set<Integer> refused = new TreeSet<>();
            for (int i = first; i < rows.size(); i++) {
                refused.add(rows.get(i).sessionNo());
            }
            return refused;
        }
    }

    static void oneConversation(Collection<HealthOutcome> rows) {
        String conversationId = rows.iterator().next().conversationId();
        for (HealthOutcome row : rows) {
            if (!Objects.equals(conversationId, row.conversationId())) {
                throw new IllegalArgumentException("upsert takes the sessions of one conversation");
            }
        }
    }

    /**
     * The stored row still holds the observed revision ({@code 0} when it has none)
     * and rating mark (none when it has none).
     */
    static Bson unchangedSince(HealthOutcomeRevision seen) {
        Document revision = new Document("$eq", Arrays.asList(new Document("$ifNull", Arrays.asList("$" + FIELD_REVISION, 0L)), seen.number()));
        Document mark = new Document("$eq",
                Arrays.asList(new Document("$ifNull", Arrays.asList("$" + FIELD_RATING_MARK, null)), date(seen.ratingMarkAt())));
        return Filters.expr(new Document("$and", List.of(revision, mark)));
    }

    /**
     * Every value {@code $set} as a literal (an action named {@code "$x"} stays a
     * string); {@code dueAt} is the row's — removed, not nulled, when there is none
     * (the index is sparse) — the rating mark is removed (the evaluation observed
     * it) and the revision moves on. One {@code $set} stage: every expression reads
     * the stored document as it was before the update.
     */
    static List<Bson> replacePipeline(HealthOutcome row) {
        Document set = new Document();
        // Absent, not empty, when a session carries no reference: the index is sparse.
        set.put(FIELD_REFS, row.refs().isEmpty() ? "$$REMOVE" : new Document("$literal", row.refs()));
        toDocument(row).forEach((field, value) -> {
            if (!FIELD_DUE.equals(field) && !FIELD_REFS.equals(field)) {
                set.put(field, new Document("$literal", value));
            }
        });
        set.put(FIELD_DUE, row.dueAt() == null ? "$$REMOVE" : new Document("$literal", date(row.dueAt())));
        set.put(FIELD_RATING_MARK, "$$REMOVE");
        set.put(FIELD_REVISION, nextRevision());
        return List.of(new Document("$set", set));
    }

    /** The stored revision ({@code 0} when it has none) plus one. */
    private static Document nextRevision() {
        return new Document("$add", Arrays.asList(new Document("$ifNull", Arrays.asList("$" + FIELD_REVISION, 0L)), 1L));
    }

    /**
     * From what has committed ({@link #committed()}): what a rating mark targets
     * and what an evaluation starts from. A lagging secondary could answer with no
     * sessions — a rating then marks nothing and is not deferred either — or
     * without the session an evaluation just wrote.
     */
    @Override
    public List<HealthOutcome> findByConversation(String conversationId) {
        return find(committed(), eq(FIELD_CONVERSATION, conversationId), Sorts.ascending(FIELD_SESSION), 0, Integer.MAX_VALUE,
                "Could not read the health outcomes of a conversation");
    }

    @Override
    public long deleteSessions(String conversationId, Collection<Integer> sessionNos) {
        if (conversationId == null || sessionNos == null || sessionNos.isEmpty()) {
            return 0L;
        }
        try {
            List<String> ids = new LinkedHashSet<>(sessionNos).stream().map(n -> id(conversationId, n)).toList();
            return outcomes.deleteMany(in("_id", ids)).getDeletedCount();
        } catch (MongoException e) {
            throw new HealthStoreException("Could not delete health outcomes", e);
        }
    }

    @Override
    public long deleteObservedSessions(String conversationId, Collection<Integer> sessionNos, Map<Integer, HealthOutcomeRevision> observed) {
        if (conversationId == null || sessionNos == null || sessionNos.isEmpty() || observed == null || observed.isEmpty()) {
            return 0L;
        }
        List<WriteModel<Document>> deletes = new ArrayList<>();
        for (Integer sessionNo : new LinkedHashSet<>(sessionNos)) {
            HealthOutcomeRevision seen = sessionNo == null ? null : observed.get(sessionNo);
            if (seen != null) {
                deletes.add(new DeleteOneModel<>(and(eq("_id", id(conversationId, sessionNo)), unchangedSince(seen))));
            }
        }
        if (deletes.isEmpty()) {
            return 0L;
        }
        try {
            // One unordered bulk write: each delete is still conditional on its own row.
            return outcomes.bulkWrite(deletes, new BulkWriteOptions().ordered(false)).getDeletedCount();
        } catch (MongoException e) {
            throw new HealthStoreException("Could not delete health outcomes", e);
        }
    }

    @Override
    public List<HealthOutcome> findDue(Instant now, int limit) {
        return find(outcomes, lte(FIELD_DUE, Date.from(now)), Sorts.ascending(FIELD_DUE), 0, limit, "Could not read the due health outcomes");
    }

    @Override
    public long markDue(String conversationId, Collection<Integer> sessionNos, Instant at) {
        if (sessionNos != null && sessionNos.isEmpty()) {
            return 0L;
        }
        try {
            Date when = Date.from(at);
            // $min and $max skip a missing field: a session without a due time or a mark
            // takes this one. The mark only ever moves on, so an older mark stored after
            // a newer one leaves the newer one.
            // The revision moves on: an evaluation that observed the row before this mark
            // loses its write (IHealthOutcomeStore#upsert).
            List<Bson> update = List.of(new Document("$set", new Document(FIELD_DUE, new Document("$min", List.of("$" + FIELD_DUE, when)))
                    .append(FIELD_RATING_MARK, new Document("$max", List.of("$" + FIELD_RATING_MARK, when))).append(FIELD_REVISION, nextRevision())));
            return outcomes.updateMany(sessions(conversationId, sessionNos), update).getMatchedCount();
        } catch (MongoException e) {
            throw new HealthStoreException("Could not mark health outcomes due", e);
        }
    }

    @Override
    public long scheduleDue(String conversationId, Collection<Integer> sessionNos, Instant at) {
        if (sessionNos != null && sessionNos.isEmpty()) {
            return 0L;
        }
        try {
            return outcomes.updateMany(sessions(conversationId, sessionNos), Updates.set(FIELD_DUE, Date.from(at))).getMatchedCount();
        } catch (MongoException e) {
            throw new HealthStoreException("Could not schedule health outcomes", e);
        }
    }

    /** The named sessions of a conversation, or all of them for {@code null}. */
    private static Bson sessions(String conversationId, Collection<Integer> sessionNos) {
        List<Bson> filters = new ArrayList<>(List.of(eq(FIELD_CONVERSATION, conversationId)));
        if (sessionNos != null) {
            filters.add(in(FIELD_SESSION, sessionNos));
        }
        return and(filters);
    }

    /** The rows a count reads: one agent, its days, origins and version. */
    static Bson scope(HealthUsageQuery query) {
        List<Bson> filters = new ArrayList<>();
        filters.add(eq(FIELD_AGENT, query.agentId()));
        filters.add(gte(FIELD_DAY, query.from().toString()));
        filters.add(lte(FIELD_DAY, query.to().toString()));
        filters.add(in(FIELD_ORIGIN, query.origins()));
        if (query.version() != null) {
            filters.add(eq(FIELD_AGENT_VERSION, query.version()));
        }
        return and(filters);
    }

    @Override
    public List<HealthOutcomeCount> counts(HealthUsageQuery query, boolean perDay, String groupBy) {
        if (query.origins().isEmpty()) {
            return List.of();
        }
        Object group = switch (groupBy == null ? "none" : groupBy) {
            case "version" -> "$" + FIELD_AGENT_VERSION;
            case "origin" -> "$" + FIELD_ORIGIN;
            default -> null;
        };
        Document key = new Document("o", "$" + FIELD_OUTCOME).append("e", "$" + FIELD_EVIDENCE).append("en", "$" + FIELD_ENGAGED)
                .append("p", "$" + FIELD_PROVISIONAL).append("d", perDay ? "$" + FIELD_DAY : null).append("g", group);
        List<Document> pipeline = List.of(new Document("$match", scope(query)),
                new Document("$group", new Document("_id", key).append("sessions", new Document("$sum", 1)).append("turns",
                        new Document("$sum", "$" + FIELD_TURNS))));
        try {
            List<HealthOutcomeCount> counts = new ArrayList<>();
            for (Document d : outcomes.aggregate(pipeline).allowDiskUse(true)) {
                Document k = d.get("_id", Document.class);
                Object g = k.get("g");
                String day = k.getString("d");
                counts.add(new HealthOutcomeCount(day == null ? null : LocalDate.parse(day), g == null ? null : String.valueOf(g), k.getString("o"),
                        k.getString("e"), Boolean.TRUE.equals(k.get("en")), Boolean.TRUE.equals(k.get("p")), number(d.get("sessions")),
                        number(d.get("turns"))));
            }
            return counts;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not count the health outcomes of an agent", e);
        }
    }

    @Override
    public Map<String, List<HealthOutcomeCount>> countsForAgents(Collection<String> agentIds, LocalDate from, LocalDate to,
                                                                 Collection<String> origins) {
        if (agentIds == null || agentIds.isEmpty() || origins == null || origins.isEmpty()) {
            return Map.of();
        }
        Document key = new Document("a", "$" + FIELD_AGENT).append("g", "$" + FIELD_ORIGIN).append("o", "$" + FIELD_OUTCOME)
                .append("e", "$" + FIELD_EVIDENCE).append("en", "$" + FIELD_ENGAGED).append("p", "$" + FIELD_PROVISIONAL);
        List<Document> pipeline = List.of(
                new Document("$match", and(in(FIELD_AGENT, List.copyOf(agentIds)), gte(FIELD_DAY, from.toString()), lte(FIELD_DAY, to.toString()),
                        in(FIELD_ORIGIN, List.copyOf(origins)))),
                new Document("$group", new Document("_id", key).append("sessions", new Document("$sum", 1)).append("turns",
                        new Document("$sum", "$" + FIELD_TURNS))));
        try {
            Map<String, List<HealthOutcomeCount>> counts = new LinkedHashMap<>();
            for (Document d : outcomes.aggregate(pipeline).allowDiskUse(true)) {
                Document k = d.get("_id", Document.class);
                counts.computeIfAbsent(k.getString("a"), a -> new ArrayList<>())
                        .add(new HealthOutcomeCount(null, k.getString("g"), k.getString("o"), k.getString("e"), Boolean.TRUE.equals(k.get("en")),
                                Boolean.TRUE.equals(k.get("p")), number(d.get("sessions")), number(d.get("turns"))));
            }
            return counts;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not count the health outcomes of agents", e);
        }
    }

    @Override
    public List<HealthOutcome> sessions(HealthSessionQuery query) {
        if (query.origins().isEmpty() || query.versions().isEmpty()) {
            return List.of();
        }
        List<Bson> filters = new ArrayList<>();
        filters.add(eq(FIELD_AGENT, query.agentId()));
        filters.add(gte(FIELD_DAY, query.from().toString()));
        filters.add(lte(FIELD_DAY, query.to().toString()));
        filters.add(in(FIELD_AGENT_VERSION, query.versions()));
        filters.add(in(FIELD_ORIGIN, query.origins()));
        if (!query.outcomes().isEmpty()) {
            filters.add(in(FIELD_OUTCOME, query.outcomes()));
        }
        if (!query.evidence().isEmpty()) {
            filters.add(in(FIELD_EVIDENCE, query.evidence()));
        }
        return find(outcomes, and(filters), Sorts.orderBy(Sorts.descending(FIELD_ENDED), Sorts.ascending(FIELD_CONVERSATION, FIELD_SESSION)),
                Math.max(0, query.offset()), query.limit(), "Could not read the health sessions of an agent");
    }

    @Override
    public Map<String, Long> endingActions(HealthUsageQuery query) {
        if (query.origins().isEmpty()) {
            return Map.of();
        }
        List<Document> pipeline = List.of(
                new Document("$match", and(scope(query), eq(FIELD_ENGAGED, true), eq(FIELD_PROVISIONAL, false), ne(FIELD_OUTCOME, null))),
                new Document("$unwind", "$" + FIELD_LAST_ACTIONS),
                // An action listed twice on one turn still ends that session once.
                new Document("$group", new Document("_id", new Document("a", "$" + FIELD_LAST_ACTIONS).append("s", "$_id"))),
                new Document("$group", new Document("_id", "$_id.a").append("n", new Document("$sum", 1))));
        try {
            Map<String, Long> counts = new LinkedHashMap<>();
            for (Document d : outcomes.aggregate(pipeline).allowDiskUse(true)) {
                Object action = d.get("_id");
                if (action != null) {
                    counts.put(String.valueOf(action), number(d.get("n")));
                }
            }
            return counts;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not count the ending actions of an agent", e);
        }
    }

    @Override
    public Map<String, HealthPortfolioSessions> portfolioSessions(Collection<String> agentIds, LocalDate baselineFrom, LocalDate windowFrom,
                                                                  LocalDate to, Collection<String> interactive, Collection<String> origins) {
        if (agentIds == null || agentIds.isEmpty() || origins == null || origins.isEmpty()) {
            return Map.of();
        }
        Document inWindow = new Document("$gte", List.of("$" + FIELD_DAY, windowFrom.toString()));
        Document interactiveOrigin = new Document("$in", List.of("$" + FIELD_ORIGIN, List.copyOf(interactive == null ? List.of() : interactive)));
        List<Document> pipeline = List.of(
                new Document("$match", and(in(FIELD_AGENT, agentIds), gte(FIELD_DAY, baselineFrom.toString()), lte(FIELD_DAY, to.toString()),
                        in(FIELD_ORIGIN, origins))),
                new Document("$group", new Document("_id", "$" + FIELD_AGENT)
                        .append("iNow", sumIf(new Document("$and", List.of(inWindow, interactiveOrigin))))
                        .append("aNow", sumIf(inWindow))
                        .append("iBefore", sumIf(new Document("$and", List.of(new Document("$not", List.of(inWindow)), interactiveOrigin))))
                        .append("aBefore", sumIf(new Document("$not", List.of(inWindow))))));
        try {
            Map<String, HealthPortfolioSessions> sessions = new LinkedHashMap<>();
            for (Document d : outcomes.aggregate(pipeline).allowDiskUse(true)) {
                sessions.put(d.getString("_id"), new HealthPortfolioSessions(number(d.get("iNow")), number(d.get("aNow")), number(d.get("iBefore")),
                        number(d.get("aBefore"))));
            }
            return sessions;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not count the sessions of agents", e);
        }
    }

    private static Document sumIf(Document condition) {
        return new Document("$sum", new Document("$cond", List.of(condition, 1, 0)));
    }

    @Override
    public List<HealthOutcome> findByRefs(String agentId, Collection<String> refs, Instant startedBy, int limit) {
        if (agentId == null || refs == null || refs.isEmpty()) {
            return List.of();
        }
        List<Bson> pipeline = new ArrayList<>();
        // $exists matches the partial index's filter, so the planner can use it.
        pipeline.add(Aggregates.match(and(eq(FIELD_AGENT, agentId), exists(FIELD_REFS), in(FIELD_REFS, List.copyOf(refs)))));
        // Per conversation, its earliest carrying session: the one that set the
        // reference — before the cap, so recency can never cut it off.
        pipeline.add(Aggregates.sort(Sorts.ascending(FIELD_CONVERSATION, FIELD_SESSION)));
        pipeline.add(Aggregates.group("$" + FIELD_CONVERSATION, Accumulators.first("row", "$$ROOT")));
        pipeline.add(Aggregates.replaceRoot("$row"));
        if (startedBy != null) {
            pipeline.add(Aggregates.match(or(lte(FIELD_STARTED, date(startedBy)), eq(FIELD_STARTED, null))));
        }
        pipeline.add(Aggregates.sort(Sorts.descending(FIELD_STARTED, FIELD_CONVERSATION)));
        pipeline.add(Aggregates.limit(Math.max(1, limit)));
        try {
            List<HealthOutcome> found = new ArrayList<>();
            for (Document document : committed().aggregate(pipeline)) {
                found.add(fromDocument(document));
            }
            return found;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not read the health sessions of a reference", e);
        }
    }

    @Override
    public List<HealthOutcome> findByUserId(String userId, int limit) {
        return find(outcomes, eq(FIELD_USER, userId), Sorts.descending(FIELD_ENDED), 0, limit, "Could not read a user's health outcomes");
    }

    @Override
    public long deleteByUserId(String userId) {
        try {
            return outcomes.deleteMany(eq(FIELD_USER, userId)).getDeletedCount();
        } catch (MongoException e) {
            throw new HealthStoreException("Could not delete a user's health outcomes", e);
        }
    }

    @Override
    public long deleteByConversationId(String conversationId) {
        try {
            long deleted = outcomes.deleteMany(eq(FIELD_CONVERSATION, conversationId)).getDeletedCount();
            pending.deleteOne(eq("_id", conversationId));
            return deleted;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not delete a conversation's health outcomes", e);
        }
    }

    @Override
    public void savePendingMarks(Map<String, Instant> marks) {
        if (marks == null || marks.isEmpty()) {
            return;
        }
        List<WriteModel<Document>> writes = new ArrayList<>(marks.size());
        // $max keeps the later time of an entry another node kept for the same
        // conversation; the revision changes whatever the time.
        marks.forEach((conversationId, at) -> writes.add(new UpdateOneModel<>(eq("_id", conversationId),
                Updates.combine(Updates.max(FIELD_AT, Date.from(at)), Updates.set(FIELD_REVISION, UUID.randomUUID().toString())),
                new UpdateOptions().upsert(true))));
        try {
            pending.bulkWrite(writes, new BulkWriteOptions().ordered(false));
        } catch (MongoException e) {
            throw new HealthStoreException("Could not keep the pending health rating marks", e);
        }
    }

    /**
     * No lock serialises MongoDB's writers, so the trim never deletes on a count it
     * took long ago. Each round counts the marks afresh, selects the oldest of the
     * surplus — at most half of it, at most {@link #TRIM_BATCH}, and the last one
     * alone — and deletes each only while it is still the entry read: the same
     * revision and time ({@link #exactly}). The half it leaves is the margin: a
     * mark another writer removes between the count and the delete (a replay, a
     * conversation delete) shrinks the surplus the next round counts, instead of
     * costing one of the newest {@code max}. Only in the last round, with a surplus
     * of one, does no margin remain; a removal in that window still costs one mark.
     * A mark kept again after the selection is never removed (it has a new revision
     * or, kept by an older node, a later time) and waits for the next round's
     * count. Stops at {@link #TRIM_ROUNDS} rounds, when a round removes nothing, or
     * when {@code budget} has run out.
     * <p>
     * Trims, and the replay's removals ({@link #deletePendingMarks}), hold a
     * removal lease ({@value #REMOVAL_LEASE_ID} in the state collection, for at
     * most {@link #REMOVAL_LEASE}): two shutdowns trimming at once would each count
     * the same surplus and delete different marks, and a replay removing newer
     * marks between a round's count and its delete would leave fewer than
     * {@code max}. A trim waits for the lease within its budget (5 s at most) and
     * leaves the work to the next trim when it does not get it. What the lease does
     * not cover: a conversation delete (one mark, absorbed by the half margin but
     * in the last round), and a holder blocked past the lease's expiry, judged by
     * the clocks of the nodes involved.
     */
    @Override
    public long trimPendingMarks(int max, Duration budget) {
        long deadline = budget == null ? Long.MAX_VALUE : System.nanoTime() + Math.max(0, budget.toNanos());
        if (budget != null && System.nanoTime() - deadline >= 0) {
            return 0;
        }
        String lease;
        try {
            lease = awaitRemovalLease(deadline);
        } catch (MongoException e) {
            throw new HealthStoreException("Could not trim the pending health rating marks", e);
        }
        if (lease == null) {
            return 0;
        }
        try {
            return trimHoldingTheLease(max, budget, deadline);
        } finally {
            releaseRemovalLease(lease);
        }
    }

    /**
     * Pending-mark removals are serialised by this document in the state
     * collection.
     */
    static final String REMOVAL_LEASE_ID = "pendingmarks.removal";
    /** How long a removal lease holds before another node may take it over. */
    static final Duration REMOVAL_LEASE = Duration.ofSeconds(60);
    /** The longest a trim waits for the removal lease, whatever its budget. */
    static final Duration REMOVAL_LEASE_WAIT = Duration.ofSeconds(5);
    static final String FIELD_HOLDER = "holder";
    static final String FIELD_UNTIL = "until";

    /**
     * Takes the removal lease when it is free or expired.
     *
     * @return the holder token, or {@code null} when another holds it
     */
    String tryRemovalLease() {
        String holder = UUID.randomUUID().toString();
        Date now = new Date();
        try {
            state.updateOne(and(eq("_id", REMOVAL_LEASE_ID), Filters.or(Filters.exists(FIELD_UNTIL, false), lt(FIELD_UNTIL, now))),
                    Updates.combine(Updates.set(FIELD_HOLDER, holder), Updates.set(FIELD_UNTIL, new Date(now.getTime() + REMOVAL_LEASE.toMillis()))),
                    new UpdateOptions().upsert(true));
            return holder;
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                // Held: the filter did not match, and the upsert hit the existing id.
                return null;
            }
            throw e;
        }
    }

    /**
     * Waits for the removal lease until {@code deadline} (and at most
     * {@link #REMOVAL_LEASE_WAIT}).
     */
    private String awaitRemovalLease(long deadline) {
        long until = Math.min(deadline, System.nanoTime() + REMOVAL_LEASE_WAIT.toNanos());
        while (true) {
            String lease = tryRemovalLease();
            if (lease != null || System.nanoTime() - until >= 0) {
                return lease;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /** Releases the removal lease, if it is still this holder's. Never throws. */
    void releaseRemovalLease(String holder) {
        try {
            state.deleteOne(and(eq("_id", REMOVAL_LEASE_ID), eq(FIELD_HOLDER, holder)));
        } catch (MongoException e) {
            // It expires on its own.
        }
    }

    private long trimHoldingTheLease(int max, Duration budget, long deadline) {
        // The count and the selection read the primary: a lagging secondary would
        // count a surplus that is already gone, or select marks already removed.
        MongoCollection<Document> current = pending.withReadPreference(ReadPreference.primary());
        try {
            int keep = Math.max(0, max);
            long removed = 0;
            for (int round = 0; round < TRIM_ROUNDS; round++) {
                if (budget != null && System.nanoTime() - deadline >= 0) {
                    break;
                }
                long surplus = current.countDocuments() - keep;
                if (surplus <= 0) {
                    break;
                }
                int take = (int) Math.min(TRIM_BATCH, (surplus + 1) / 2);
                List<WriteModel<Document>> deletes = new ArrayList<>(take);
                for (Document d : current.find().projection(Projections.include("_id", FIELD_AT, FIELD_REVISION))
                        .sort(Sorts.ascending(FIELD_AT, "_id")).limit(take)) {
                    PendingMark mark = pendingMark(d);
                    if (mark != null) {
                        deletes.add(new DeleteOneModel<>(exactly(mark)));
                    }
                }
                afterTrimRead.run();
                if (deletes.isEmpty()) {
                    break;
                }
                long deleted = pending.bulkWrite(deletes, new BulkWriteOptions().ordered(false)).getDeletedCount();
                removed += deleted;
                if (deleted == 0) {
                    // Every one selected was removed or kept again meanwhile: the next trim
                    // counts them afresh.
                    break;
                }
            }
            return removed;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not trim the pending health rating marks", e);
        }
    }

    /**
     * Runs in every trim round between the read of the marks to delete and their
     * delete — where another writer's delete races the trim. Nothing outside tests.
     */
    private volatile Runnable afterTrimRead = () -> {
    };

    /** For tests: what runs between a trim round's read and its delete. */
    void afterTrimRead(Runnable hook) {
        this.afterTrimRead = hook;
    }

    /**
     * Matches the pending mark only while it is exactly the entry read: the same
     * revision ({@code null} also matching an absent one) and the same time.
     */
    static Bson exactly(PendingMark mark) {
        return and(eq("_id", mark.conversationId()), eq(FIELD_REVISION, mark.revision()), eq(FIELD_AT, Date.from(mark.at())));
    }

    @Override
    public List<PendingMark> pendingMarks(int limit) {
        try {
            List<PendingMark> found = new ArrayList<>();
            for (Document d : pending.find().sort(Sorts.ascending(FIELD_AT, "_id")).limit(Math.max(1, limit))) {
                PendingMark mark = pendingMark(d);
                if (mark != null) {
                    found.add(mark);
                }
            }
            return found;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not read the pending health rating marks", e);
        }
    }

    @Override
    public void deletePendingMarks(Collection<PendingMark> marks) {
        if (marks == null || marks.isEmpty()) {
            return;
        }
        List<WriteModel<Document>> writes = new ArrayList<>(marks.size());
        marks.forEach(mark -> writes.add(new DeleteOneModel<>(unchanged(mark))));
        try {
            // Under the removal lease, so a trim counting its surplus meanwhile does not
            // remove marks on a count this delete makes stale. While a trim holds it,
            // the replayed marks stay and are replayed again by the next pass — a replay
            // is idempotent.
            String lease = tryRemovalLease();
            if (lease == null) {
                LOGGER.debug("A trim of the pending health rating marks is running; the replayed marks are removed by a later pass");
                return;
            }
            try {
                pending.bulkWrite(writes, new BulkWriteOptions().ordered(false));
            } finally {
                releaseRemovalLease(lease);
            }
        } catch (MongoException e) {
            throw new HealthStoreException("Could not remove replayed health rating marks", e);
        }
    }

    /**
     * Matches the pending mark only while it is the entry that was read: the same
     * revision ({@code null} also matches an absent one — an older node's entry)
     * and a time not after the one read (an older node keeping it again raises the
     * time but leaves the revision).
     */
    static Bson unchanged(PendingMark mark) {
        return and(eq("_id", mark.conversationId()), eq(FIELD_REVISION, mark.revision()), lte(FIELD_AT, Date.from(mark.at())));
    }

    /** A pending mark read back, or {@code null} for a malformed document. */
    static PendingMark pendingMark(Document d) {
        Date at = d.getDate(FIELD_AT);
        Object id = d.get("_id");
        if (id == null || at == null) {
            return null;
        }
        Object revision = d.get(FIELD_REVISION);
        return new PendingMark(id.toString(), at.toInstant(), revision == null ? null : revision.toString());
    }

    @Override
    public long countByUserId(String userId) {
        return count(eq(FIELD_USER, userId), "Could not count a user's health outcomes");
    }

    @Override
    public long countByConversationId(String conversationId) {
        long sessions = count(eq(FIELD_CONVERSATION, conversationId), "Could not count a conversation's health outcomes");
        try {
            return sessions + pending.withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
                    .countDocuments(eq("_id", conversationId));
        } catch (MongoException e) {
            throw new HealthStoreException("Could not count a conversation's pending health rating mark", e);
        }
    }

    private long count(Bson filter, String failure) {
        try {
            return committed().countDocuments(filter);
        } catch (MongoException e) {
            throw new HealthStoreException(failure, e);
        }
    }

    /**
     * The collection read from the primary at majority read concern — what has
     * committed. For the reads whose answer decides what an erasure does: its
     * verification counts (a lagging secondary could answer "0 left" while a row is
     * still stored) and the orphan sweep's scan — and for a conversation's sessions
     * ({@link #findByConversation}). Named explicitly whatever the client default:
     * a lagging secondary must not answer these.
     */
    private MongoCollection<Document> committed() {
        return outcomes.withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY);
    }

    @Override
    public void forEachConversationEvaluatedSince(Instant since, int limit, Consumer<String> consumer) {
        List<Bson> pipeline = List.of(Aggregates.match(gte(FIELD_EVALUATED, Date.from(since))), Aggregates.group("$" + FIELD_CONVERSATION),
                Aggregates.limit(Math.max(1, limit)));
        try (MongoCursor<Document> cursor = committed().aggregate(pipeline).allowDiskUse(true).iterator()) {
            while (cursor.hasNext()) {
                Object conversationId = cursor.next().get("_id");
                if (conversationId != null) {
                    consumer.accept(conversationId.toString());
                }
            }
        } catch (MongoException e) {
            throw new HealthStoreException("Could not read the conversations of recent health outcomes", e);
        }
    }

    /**
     * Walks {@code idx_health_outcomes_conversation} in order and stops at the
     * {@code limit}-th distinct conversation: a conversation's sessions are
     * adjacent, so no grouping stage has to read past the page.
     */
    @Override
    public List<String> conversationsAfter(String afterConversationId, int limit) {
        int max = Math.max(1, limit);
        Bson filter = afterConversationId == null ? new Document() : gt(FIELD_CONVERSATION, afterConversationId);
        List<String> found = new ArrayList<>();
        try (MongoCursor<Document> cursor = committed().find(filter).projection(Projections.include(FIELD_CONVERSATION))
                .sort(Sorts.ascending(FIELD_CONVERSATION, FIELD_SESSION)).iterator()) {
            while (cursor.hasNext()) {
                String conversationId = cursor.next().getString(FIELD_CONVERSATION);
                if (conversationId == null || (!found.isEmpty() && conversationId.equals(found.get(found.size() - 1)))) {
                    continue;
                }
                if (found.size() >= max) {
                    break;
                }
                found.add(conversationId);
            }
            return found;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not read the conversations of stored health outcomes", e);
        }
    }

    @Override
    public Optional<String> orphanScanPosition() {
        try {
            Document d = state.find(eq("_id", ORPHAN_SCAN_ID)).first();
            return d == null ? Optional.empty() : Optional.ofNullable(d.getString(FIELD_AFTER));
        } catch (MongoException e) {
            throw new HealthStoreException("Could not read the health outcome orphan scan position", e);
        }
    }

    /**
     * A conditional replace on the expected position; from none stored, an upsert
     * on "no position" that loses to another node's insert with a duplicate key; a
     * reset, a conditional delete.
     */
    @Override
    public boolean advanceOrphanScanPosition(String expected, String next) {
        if (Objects.equals(expected, next)) {
            return false;
        }
        try {
            if (next == null) {
                return state.deleteOne(and(eq("_id", ORPHAN_SCAN_ID), eq(FIELD_AFTER, expected))).getDeletedCount() > 0;
            }
            // eq(field, null) also matches a document without the field: no position.
            Bson current = and(eq("_id", ORPHAN_SCAN_ID), eq(FIELD_AFTER, expected));
            Document position = new Document("_id", ORPHAN_SCAN_ID).append(FIELD_AT, new Date()).append(FIELD_AFTER, next);
            var result = state.replaceOne(current, position, new ReplaceOptions().upsert(expected == null));
            return result.getMatchedCount() > 0 || result.getUpsertedId() != null;
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                // Another node stored a position first.
                return false;
            }
            throw new HealthStoreException("Could not store the health outcome orphan scan position", e);
        } catch (MongoException e) {
            throw new HealthStoreException("Could not store the health outcome orphan scan position", e);
        }
    }

    @Override
    public long deleteOlderThan(LocalDate day) {
        try {
            return outcomes.deleteMany(lt(FIELD_DAY, day.toString())).getDeletedCount();
        } catch (MongoException e) {
            throw new HealthStoreException("Could not delete expired health outcomes", e);
        }
    }

    @Override
    public Optional<HealthFeedCursor> feedCursor() {
        try {
            Document d = state.find(eq("_id", WATERMARK_ID)).first();
            if (d == null || d.getDate(FIELD_AT) == null) {
                return Optional.empty();
            }
            // A document written before the cursor had the watermark alone.
            Date replayAt = d.getDate(FIELD_REPLAY_AT);
            return Optional.of(new HealthFeedCursor(d.getDate(FIELD_AT).toInstant(), d.getString(FIELD_AFTER),
                    replayAt == null ? null : replayAt.toInstant(), d.getString(FIELD_REPLAY_AFTER)));
        } catch (MongoException e) {
            throw new HealthStoreException("Could not read the health outcome feed cursor", e);
        }
    }

    /**
     * A conditional replace on every field of the expected cursor (a missing field
     * matches {@code null}); from none stored, an upsert on "no cursor" that loses
     * to another node's insert with a duplicate key.
     */
    @Override
    public boolean setFeedCursor(HealthFeedCursor expected, HealthFeedCursor cursor) {
        Bson current = expected == null
                ? and(eq("_id", WATERMARK_ID), eq(FIELD_AT, null))
                : and(eq("_id", WATERMARK_ID), eq(FIELD_AT, Date.from(expected.watermark())), eq(FIELD_AFTER, expected.afterId()),
                        eq(FIELD_REPLAY_AT, date(expected.replayAt())), eq(FIELD_REPLAY_AFTER, expected.replayAfterId()));
        try {
            // One document, replaced whole: both positions change together.
            Document d = new Document("_id", WATERMARK_ID).append(FIELD_AT, Date.from(cursor.watermark()));
            if (cursor.afterId() != null) {
                d.append(FIELD_AFTER, cursor.afterId());
            }
            if (cursor.replayAt() != null) {
                d.append(FIELD_REPLAY_AT, Date.from(cursor.replayAt()));
                if (cursor.replayAfterId() != null) {
                    d.append(FIELD_REPLAY_AFTER, cursor.replayAfterId());
                }
            }
            var result = state.replaceOne(current, d, new ReplaceOptions().upsert(expected == null));
            return result.getMatchedCount() > 0 || result.getUpsertedId() != null;
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                // Another pass stored a cursor first.
                return false;
            }
            throw new HealthStoreException("Could not store the health outcome feed cursor", e);
        } catch (MongoException e) {
            throw new HealthStoreException("Could not store the health outcome feed cursor", e);
        }
    }

    private static List<HealthOutcome> find(MongoCollection<Document> from, Bson filter, Bson sort, int skip, int limit, String failure) {
        try {
            List<HealthOutcome> found = new ArrayList<>();
            var cursor = from.find(filter).sort(sort).skip(skip);
            if (limit < Integer.MAX_VALUE) {
                cursor = cursor.limit(Math.max(1, limit));
            }
            for (Document document : cursor) {
                found.add(fromDocument(document));
            }
            return found;
        } catch (MongoException e) {
            throw new HealthStoreException(failure, e);
        }
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private static Date date(Instant instant) {
        return instant == null ? null : Date.from(instant);
    }

    private static Instant instant(Date date) {
        return date == null ? null : date.toInstant();
    }

    static Document toDocument(HealthOutcome o) {
        Document d = new Document();
        d.put(FIELD_CONVERSATION, o.conversationId());
        d.put(FIELD_SESSION, o.sessionNo());
        d.put(FIELD_AGENT, o.agentId());
        d.put(FIELD_AGENT_VERSION, o.agentVersion());
        d.put(FIELD_USER, o.userId());
        d.put(FIELD_ORIGIN, o.origin());
        d.put(FIELD_ENGAGED, o.engaged());
        d.put(FIELD_STARTED, date(o.startedAt()));
        d.put(FIELD_ENDED, date(o.endedAt()));
        d.put(FIELD_TURNS, o.turns());
        d.put(FIELD_COST, o.costUsd());
        d.put(FIELD_FAILURES, o.failures());
        d.put(FIELD_OUTCOME, o.outcome());
        d.put(FIELD_EVIDENCE, o.evidence());
        d.put(FIELD_PROVISIONAL, o.provisional());
        d.put(FIELD_DAY, o.day() == null ? null : o.day().toString());
        if (o.dueAt() != null) {
            d.put(FIELD_DUE, date(o.dueAt()));
        }
        d.put(FIELD_FIRST_OUTPUT, o.firstOutputStep());
        d.put(FIELD_LAST_ACTIONS, o.lastActions());
        d.put(FIELD_EVALUATED, date(o.evaluatedAt()));
        if (!o.refs().isEmpty()) {
            d.put(FIELD_REFS, o.refs());
        }
        return d;
    }

    static HealthOutcome fromDocument(Document d) {
        List<String> actions = new ArrayList<>();
        if (d.get(FIELD_LAST_ACTIONS) instanceof List<?> list) {
            for (Object action : list) {
                if (action != null) {
                    actions.add(String.valueOf(action));
                }
            }
        }
        String day = d.getString(FIELD_DAY);
        return new HealthOutcome(d.getString(FIELD_CONVERSATION), intValue(d.get(FIELD_SESSION)), d.getString(FIELD_AGENT),
                integer(d.get(FIELD_AGENT_VERSION)), d.getString(FIELD_USER), d.getString(FIELD_ORIGIN), Boolean.TRUE.equals(d.get(FIELD_ENGAGED)),
                instant(d.getDate(FIELD_STARTED)), instant(d.getDate(FIELD_ENDED)), intValue(d.get(FIELD_TURNS)),
                d.get(FIELD_COST) instanceof Number n ? n.doubleValue() : 0.0, intValue(d.get(FIELD_FAILURES)), d.getString(FIELD_OUTCOME),
                d.getString(FIELD_EVIDENCE), Boolean.TRUE.equals(d.get(FIELD_PROVISIONAL)), day == null ? null : LocalDate.parse(day),
                instant(d.getDate(FIELD_DUE)), integer(d.get(FIELD_FIRST_OUTPUT)), actions, instant(d.getDate(FIELD_EVALUATED)),
                strings(d.get(FIELD_REFS)));
    }

    private static List<String> strings(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object entry : list) {
                if (entry != null) {
                    out.add(String.valueOf(entry));
                }
            }
        }
        return out;
    }

    private static int intValue(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    private static Integer integer(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }
}
