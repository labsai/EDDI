/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * MongoDB implementation of {@link IWatchStateStore}: collections
 * {@code watch_source_state}, {@code watch_usage} ({@code _id} the integration
 * id), {@code watch_costs} and {@code watch_notices} ({@code _id}
 * {@code <integrationId>|<noticeKey>}).
 */
@ApplicationScoped
@DefaultBean
public class MongoWatchStateStore implements IWatchStateStore {

    static final String SOURCES = "watch_source_state";
    static final String USAGE = "watch_usage";
    static final String NOTICES = "watch_notices";
    static final String COSTS = "watch_costs";

    private static final int DUPLICATE_KEY_ERROR_CODE = 11000;

    private final MongoCollection<Document> sources;
    private final MongoCollection<Document> usage;
    private final MongoCollection<Document> notices;
    private final MongoCollection<Document> costs;

    @Inject
    public MongoWatchStateStore(MongoDatabase database) {
        this.sources = database.getCollection(SOURCES);
        this.usage = database.getCollection(USAGE);
        this.notices = database.getCollection(NOTICES);
        this.costs = database.getCollection(COSTS);
        costs.createIndex(Indexes.ascending("integrationId", "refId"), new IndexOptions().name("idx_watch_costs_ref").unique(true));
        costs.createIndex(Indexes.ascending("integrationId", "closed", "checkedAt"), new IndexOptions().name("idx_watch_costs_open"));
        costs.createIndex(Indexes.ascending("startedAt"), new IndexOptions().name("idx_watch_costs_started"));
        sources.createIndex(Indexes.ascending("integrationId", "sourceId"), new IndexOptions().name("idx_watch_source_state").unique(true));
        notices.createIndex(Indexes.ascending("integrationId"), new IndexOptions().name("idx_watch_notices_integration"));
    }

    @Override
    public Optional<SourceState> readSource(String integrationId, String sourceId) {
        return Optional.ofNullable(sources.find(source(integrationId, sourceId)).first()).map(MongoWatchStateStore::toState);
    }

    @Override
    public List<SourceState> listSources(String integrationId) {
        List<SourceState> result = new ArrayList<>();
        for (Document document : sources.find(Filters.eq("integrationId", integrationId)).sort(Sorts.ascending("sourceId"))) {
            result.add(toState(document));
        }
        return result;
    }

    @Override
    public void deleteSource(String integrationId, String sourceId) {
        sources.deleteOne(source(integrationId, sourceId));
    }

    @Override
    public void saveSource(SourceState state) {
        Document document = new Document("integrationId", state.integrationId()).append("sourceId", state.sourceId())
                .append("sourceUrl", state.sourceUrl()).append("etag", state.etag()).append("lastModified", state.lastModified())
                .append("baselinedAt", date(state.baselinedAt())).append("lastListedAt", date(state.lastListedAt()))
                .append("lastPolledAt", date(state.lastPolledAt())).append("failures", state.failures())
                .append("backoffUntil", date(state.backoffUntil())).append("lastError", state.lastError()).append("stopped", state.stopped())
                .append("possibleGapAt", date(state.possibleGapAt())).append("tdmReservation", state.tdmReservation())
                .append("newAddress", state.newAddress());
        sources.replaceOne(source(state.integrationId(), state.sourceId()), document, new ReplaceOptions().upsert(true));
    }

    @Override
    public Optional<DailyUsage> readUsage(String integrationId) {
        Document document = usage.find(Filters.eq("_id", integrationId)).first();
        if (document == null || document.getString("budgetDay") == null) {
            return Optional.empty();
        }
        return Optional.of(new DailyUsage(LocalDate.parse(document.getString("budgetDay")), (int) number(document.get("deliveries"))));
    }

    /** Creates the usage row, or resets it when {@code day} is newer. */
    private void rollOver(String integrationId, LocalDate day) {
        // One pipeline update, so the roll-over is one atomic document write. Every
        // expression reads the document as it was before.
        String dayText = day.toString();
        Document newer = new Document("$gt", List.of(dayText, new Document("$ifNull", List.of("$budgetDay", ""))));
        List<Bson> pipeline = List.of(new Document("$set",
                new Document("budgetDay", new Document("$cond", List.of(newer, dayText, "$budgetDay"))).append("deliveries",
                        new Document("$cond", List.of(newer, 0, new Document("$ifNull", List.of("$deliveries", 0)))))));
        usage.updateOne(Filters.eq("_id", integrationId), pipeline, new UpdateOptions().upsert(true));
    }

    @Override
    public boolean tryReserveDelivery(String integrationId, LocalDate day, int dailyCap) {
        if (dailyCap <= 0) {
            return false;
        }
        rollOver(integrationId, day);
        var result = usage.updateOne(
                Filters.and(Filters.eq("_id", integrationId), Filters.eq("budgetDay", day.toString()), Filters.lt("deliveries", dailyCap)),
                Updates.inc("deliveries", 1));
        return result.getModifiedCount() == 1;
    }

    @Override
    public void releaseDelivery(String integrationId, LocalDate day) {
        usage.updateOne(Filters.and(Filters.eq("_id", integrationId), Filters.eq("budgetDay", day.toString()), Filters.gt("deliveries", 0)),
                Updates.inc("deliveries", -1));
    }

    @Override
    public void trackCost(String integrationId, String refId, CostKind kind, Instant startedAt) {
        costs.updateOne(cost(integrationId, refId),
                Updates.combine(Updates.setOnInsert("kind", kind.name()), Updates.setOnInsert("startedAt", date(WatchText.millis(startedAt))),
                        Updates.setOnInsert("countedUsd", 0.0), Updates.setOnInsert("day", null), Updates.setOnInsert("dayUsd", 0.0),
                        Updates.setOnInsert("checkedAt", null), Updates.setOnInsert("closed", false)),
                new UpdateOptions().upsert(true));
    }

    @Override
    public Optional<TrackedCost> readCost(String integrationId, String refId) {
        return Optional.ofNullable(costs.find(cost(integrationId, refId)).first()).map(MongoWatchStateStore::toCost);
    }

    @Override
    public List<TrackedCost> openCosts(String integrationId, int limit) {
        List<TrackedCost> result = new ArrayList<>();
        // A missing or null checkedAt sorts before every date.
        for (Document document : costs.find(Filters.and(Filters.eq("integrationId", integrationId), Filters.eq("closed", false)))
                .sort(Sorts.ascending("checkedAt", "refId")).limit(limit)) {
            result.add(toCost(document));
        }
        return result;
    }

    @Override
    public boolean bookCost(String integrationId, String refId, double countedUsd, double totalUsd, LocalDate day) {
        String dayText = day.toString();
        double delta = totalUsd - countedUsd;
        Document newer = new Document("$gt", List.of(dayText, new Document("$ifNull", List.of("$day", ""))));
        List<Bson> pipeline = List.of(new Document("$set",
                new Document("countedUsd", totalUsd).append("day", new Document("$cond", List.of(newer, dayText, "$day"))).append("dayUsd",
                        new Document("$cond", List.of(newer, delta, new Document("$add", List.of("$dayUsd", delta)))))));
        return costs.updateOne(Filters.and(cost(integrationId, refId), Filters.eq("countedUsd", countedUsd)), pipeline)
                .getModifiedCount() == 1;
    }

    @Override
    public void markCostChecked(String integrationId, String refId, Instant now, boolean closed) {
        costs.updateOne(cost(integrationId, refId),
                Updates.combine(Updates.set("checkedAt", date(WatchText.millis(now))), Updates.set("closed", closed)));
    }

    @Override
    public double spentOn(String integrationId, LocalDate day) {
        double total = 0.0;
        for (Document document : costs.find(Filters.and(Filters.eq("integrationId", integrationId), Filters.eq("day", day.toString())))) {
            total += number(document.get("dayUsd"));
        }
        return total;
    }

    @Override
    public void deleteClosedCosts(String integrationId, LocalDate today) {
        costs.deleteMany(Filters.and(Filters.eq("integrationId", integrationId), Filters.eq("closed", true),
                Filters.or(Filters.eq("day", null), Filters.lt("day", today.toString()))));
    }

    @Override
    public void purgeCosts(Instant startedBefore, LocalDate today) {
        costs.deleteMany(Filters.and(Filters.lt("startedAt", date(startedBefore)),
                Filters.or(Filters.eq("day", null), Filters.lt("day", today.toString()))));
    }

    @Override
    public boolean claimNotice(String integrationId, String noticeKey, Instant now) {
        try {
            notices.insertOne(new Document("_id", integrationId + "|" + noticeKey).append("integrationId", integrationId).append("createdAt",
                    date(WatchText.millis(now))));
            return true;
        } catch (MongoWriteException e) {
            if (e.getError().getCode() == DUPLICATE_KEY_ERROR_CODE) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public void delete(String integrationId) {
        sources.deleteMany(Filters.eq("integrationId", integrationId));
        usage.deleteOne(Filters.eq("_id", integrationId));
        notices.deleteMany(Filters.eq("integrationId", integrationId));
        costs.deleteMany(Filters.eq("integrationId", integrationId));
    }

    private static Bson source(String integrationId, String sourceId) {
        return Filters.and(Filters.eq("integrationId", integrationId), Filters.eq("sourceId", sourceId));
    }

    private static Bson cost(String integrationId, String refId) {
        return Filters.and(Filters.eq("integrationId", integrationId), Filters.eq("refId", refId));
    }

    private static TrackedCost toCost(Document document) {
        String day = document.getString("day");
        return new TrackedCost(document.getString("integrationId"), document.getString("refId"), CostKind.valueOf(document.getString("kind")),
                instant(document.getDate("startedAt")), number(document.get("countedUsd")), day == null ? null : LocalDate.parse(day),
                number(document.get("dayUsd")), instant(document.getDate("checkedAt")), Boolean.TRUE.equals(document.getBoolean("closed")));
    }

    private static SourceState toState(Document document) {
        return new SourceState(document.getString("integrationId"), document.getString("sourceId"), document.getString("sourceUrl"),
                document.getString("etag"), document.getString("lastModified"), instant(document.getDate("baselinedAt")),
                instant(document.getDate("lastListedAt")), instant(document.getDate("lastPolledAt")), (int) number(document.get("failures")),
                instant(document.getDate("backoffUntil")), document.getString("lastError"), Boolean.TRUE.equals(document.getBoolean("stopped")),
                instant(document.getDate("possibleGapAt")), document.getString("tdmReservation"),
                Boolean.TRUE.equals(document.getBoolean("newAddress")));
    }

    private static double number(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0.0;
    }

    private static Date date(Instant instant) {
        return instant == null ? null : Date.from(instant);
    }

    private static Instant instant(Date date) {
        return date == null ? null : date.toInstant();
    }
}
