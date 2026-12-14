/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import ai.labs.eddi.engine.health.HealthDailyCodec;
import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.IHealthDailyStore;
import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.gte;
import static com.mongodb.client.model.Filters.in;
import static com.mongodb.client.model.Filters.lt;
import static com.mongodb.client.model.Filters.lte;
import static com.mongodb.client.model.Filters.ne;

/**
 * MongoDB implementation of {@link IHealthDailyStore}: collection
 * {@code healthdaily}, <b>one document per agent-day</b> — {@code _id}
 * {@code <agentId>|<day>}, {@code agentId}, {@code day} (an ISO
 * {@code yyyy-MM-dd} string, as in {@code healthturns}), the day's
 * {@code generation} ({@link #claimDay}) and its {@code rows}, each the key
 * fields {@code agentVersion} and {@code origin} beside a {@code counters}
 * sub-document ({@link HealthDailyCodec}).
 * <p>
 * One document, because MongoDB updates one document atomically and nothing
 * more without a transaction: {@link #replaceDay} is a single {@code updateOne}
 * filtered on the claimed generation, so a superseded rollup can neither
 * overwrite a newer day nor leave a row of its own behind, and a reader never
 * sees the day half replaced. An agent-day holds a row per (version, origin), a
 * few at most.
 * <p>
 * <b>Earlier shape.</b> Builds of {@code main} between #1388 and this layout
 * stored one document per row ({@code _id}
 * {@code <agentId>|<version>|<origin>|<day>}, the counters at the top level, no
 * {@code rows}). Such a document cannot collide with an agent-day {@code _id};
 * every read here takes it as a day without rows (the {@code $unwind} of
 * {@link #firstDayByVersion} drops it), so its day reads as empty until it is
 * rolled up again, and {@link #deleteOlderThan} removes it with its day. The
 * upgrade steps are in {@code docs/agent-health.md}.
 */
@ApplicationScoped
@DefaultBean
public class MongoHealthDailyStore implements IHealthDailyStore {

    static final String COLLECTION = "healthdaily";
    static final String FIELD_AGENT = "agentId";
    static final String FIELD_DAY = "day";
    static final String FIELD_GENERATION = "generation";
    static final String FIELD_ROWS = "rows";
    static final String FIELD_VERSION = "agentVersion";
    static final String FIELD_ORIGIN = "origin";
    static final String FIELD_COUNTERS = "counters";

    private final MongoCollection<Document> daily;

    @Inject
    public MongoHealthDailyStore(MongoDatabase database) {
        this(database.getCollection(COLLECTION));
        daily.createIndex(Indexes.ascending(FIELD_AGENT, FIELD_DAY), new IndexOptions().name("idx_health_daily_agent_day").background(true));
        daily.createIndex(Indexes.ascending(FIELD_DAY), new IndexOptions().name("idx_health_daily_day").background(true));
    }

    /** For tests: a collection without index creation. */
    MongoHealthDailyStore(MongoCollection<Document> daily) {
        this.daily = daily;
    }

    static String id(String agentId, LocalDate day) {
        return agentId + "|" + day;
    }

    /**
     * The claim as an update pipeline: the day's generation plus one, or
     * {@code first} when the day has none yet (a new document, or one retention
     * deleted and the claim recreates). {@code $inc} would start a recreated day at
     * 1 again, equal to a generation a stalled rollup may still hold. The ids are
     * {@code $literal}s so that no value is read as a field path.
     */
    static List<Bson> claimUpdate(String agentId, LocalDate day, long first) {
        String generation = "$" + FIELD_GENERATION;
        Document next = new Document("$cond",
                List.of(new Document("$eq", List.of(new Document("$type", generation), "missing")), first,
                        new Document("$add", List.of(generation, 1L))));
        return List.of(new Document("$set",
                new Document(FIELD_GENERATION, next).append(FIELD_AGENT, new Document("$literal", agentId)).append(FIELD_DAY,
                        new Document("$literal", day.toString()))));
    }

    @Override
    public long claimDay(String agentId, LocalDate day) {
        List<Bson> update = claimUpdate(agentId, day, IHealthDailyStore.newGeneration());
        FindOneAndUpdateOptions options = new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER);
        try {
            Document claimed;
            try {
                claimed = daily.findOneAndUpdate(eq("_id", id(agentId, day)), update, options);
            } catch (MongoException e) {
                if (ErrorCategory.fromErrorCode(e.getCode()) != ErrorCategory.DUPLICATE_KEY) {
                    throw e;
                }
                // Two rollups inserted the day at once: the retry finds it and advances it.
                claimed = daily.findOneAndUpdate(eq("_id", id(agentId, day)), update, options);
            }
            if (claimed == null || !(claimed.get(FIELD_GENERATION) instanceof Number generation)) {
                throw new HealthStoreException("Could not claim an agent's day for the health rollup", null);
            }
            return generation.longValue();
        } catch (MongoException e) {
            throw new HealthStoreException("Could not claim an agent's day for the health rollup", e);
        }
    }

    @Override
    public boolean replaceDay(String agentId, LocalDate day, long generation, List<HealthTurnAggregate> rows) {
        try {
            List<Document> stored = new ArrayList<>(rows.size());
            for (HealthTurnAggregate row : rows) {
                stored.add(new Document(FIELD_VERSION, row.agentVersion()).append(FIELD_ORIGIN, row.origin())
                        .append(FIELD_COUNTERS, new Document(HealthDailyCodec.counters(row))));
            }
            // One document, one update: it applies only while this rollup's claim is the
            // day's latest, and replaces every row of the day at once.
            return daily.updateOne(and(eq("_id", id(agentId, day)), eq(FIELD_GENERATION, generation)), Updates.set(FIELD_ROWS, stored))
                    .getMatchedCount() > 0;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not store the daily health rows of an agent's day", e);
        }
    }

    @Override
    public List<HealthTurnAggregate> find(String agentId, LocalDate from, LocalDate to) {
        return read(and(eq(FIELD_AGENT, agentId), gte(FIELD_DAY, from.toString()), lte(FIELD_DAY, to.toString())));
    }

    @Override
    public List<HealthTurnAggregate> findForAgents(Collection<String> agentIds, LocalDate from, LocalDate to) {
        if (agentIds == null || agentIds.isEmpty()) {
            return List.of();
        }
        return read(and(in(FIELD_AGENT, agentIds), gte(FIELD_DAY, from.toString()), lte(FIELD_DAY, to.toString())));
    }

    private List<HealthTurnAggregate> read(Bson filter) {
        try {
            List<HealthTurnAggregate> rows = new ArrayList<>();
            for (Document d : daily.find(filter)) {
                String agentId = d.getString(FIELD_AGENT);
                LocalDate day = LocalDate.parse(d.getString(FIELD_DAY));
                for (Document row : d.getList(FIELD_ROWS, Document.class, List.of())) {
                    Object version = row.get(FIELD_VERSION);
                    rows.add(HealthDailyCodec.fromCounters(agentId, version instanceof Number n ? n.intValue() : null, row.getString(FIELD_ORIGIN),
                            day, row.get(FIELD_COUNTERS, Document.class)));
                }
            }
            return rows;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not read daily health rows", e);
        }
    }

    @Override
    public Map<Integer, LocalDate> firstDayByVersion(String agentId, Collection<String> origins) {
        if (origins == null || origins.isEmpty()) {
            return Map.of();
        }
        try {
            Map<Integer, LocalDate> first = new TreeMap<>();
            String version = FIELD_ROWS + "." + FIELD_VERSION;
            List<Document> pipeline = List.of(new Document("$match", eq(FIELD_AGENT, agentId)), new Document("$unwind", "$" + FIELD_ROWS),
                    new Document("$match", and(ne(version, null), in(FIELD_ROWS + "." + FIELD_ORIGIN, origins))),
                    new Document("$group", new Document("_id", "$" + version).append("first", new Document("$min", "$" + FIELD_DAY))));
            for (Document d : daily.aggregate(pipeline)) {
                if (d.get("_id") instanceof Number v && d.getString("first") != null) {
                    first.put(v.intValue(), LocalDate.parse(d.getString("first")));
                }
            }
            return first;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not read the first day of each agent version", e);
        }
    }

    @Override
    public long deleteOlderThan(LocalDate day) {
        try {
            Bson expired = lt(FIELD_DAY, day.toString());
            Document rowCount = new Document("$size", new Document("$ifNull", List.of("$" + FIELD_ROWS, List.of())));
            List<Document> pipeline = List.of(new Document("$match", expired),
                    new Document("$group", new Document("_id", null).append("rows", new Document("$sum", rowCount))));
            long rows = 0;
            for (Document d : daily.aggregate(pipeline)) {
                rows = d.get("rows") instanceof Number n ? n.longValue() : 0;
            }
            daily.deleteMany(expired);
            return rows;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not delete expired daily health rows", e);
        }
    }
}
