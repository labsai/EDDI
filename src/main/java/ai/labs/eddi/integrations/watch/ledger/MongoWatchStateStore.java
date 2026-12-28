/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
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
 * id) and {@code watch_notices} ({@code _id}
 * {@code <integrationId>|<noticeKey>}).
 */
@ApplicationScoped
@DefaultBean
public class MongoWatchStateStore implements IWatchStateStore {

    static final String SOURCES = "watch_source_state";
    static final String USAGE = "watch_usage";
    static final String NOTICES = "watch_notices";

    private static final int DUPLICATE_KEY_ERROR_CODE = 11000;

    private final MongoCollection<Document> sources;
    private final MongoCollection<Document> usage;
    private final MongoCollection<Document> notices;

    @Inject
    public MongoWatchStateStore(MongoDatabase database) {
        this.sources = database.getCollection(SOURCES);
        this.usage = database.getCollection(USAGE);
        this.notices = database.getCollection(NOTICES);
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
                .append("possibleGapAt", date(state.possibleGapAt())).append("tdmReservation", state.tdmReservation());
        sources.replaceOne(source(state.integrationId(), state.sourceId()), document, new ReplaceOptions().upsert(true));
    }

    @Override
    public Optional<DailyUsage> readUsage(String integrationId) {
        Document document = usage.find(Filters.eq("_id", integrationId)).first();
        if (document == null || document.getString("budgetDay") == null) {
            return Optional.empty();
        }
        return Optional.of(new DailyUsage(LocalDate.parse(document.getString("budgetDay")), number(document.get("spentUsd")),
                (int) number(document.get("deliveries"))));
    }

    @Override
    public double addSpend(String integrationId, LocalDate day, double amountUsd) {
        // One pipeline update, so the day roll-over and the addition are one atomic
        // document write. Every expression reads the document as it was before.
        String dayText = day.toString();
        Document newer = new Document("$gt", List.of(dayText, new Document("$ifNull", List.of("$budgetDay", ""))));
        Document same = new Document("$eq", List.of("$budgetDay", dayText));
        Document added = new Document("$add", List.of(new Document("$ifNull", List.of("$spentUsd", 0.0)), amountUsd));
        List<Bson> pipeline = List.of(new Document("$set",
                new Document("budgetDay", new Document("$cond", List.of(newer, dayText, "$budgetDay")))
                        .append("spentUsd",
                                new Document("$cond", List.of(newer, amountUsd, new Document("$cond", List.of(same, added, "$spentUsd")))))
                        .append("deliveries", new Document("$cond", List.of(newer, 0, new Document("$ifNull", List.of("$deliveries", 0)))))));
        Document after = usage.findOneAndUpdate(Filters.eq("_id", integrationId), pipeline,
                new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
        return after == null ? amountUsd : number(after.get("spentUsd"));
    }

    @Override
    public boolean tryReserveDelivery(String integrationId, LocalDate day, int dailyCap) {
        if (dailyCap <= 0) {
            return false;
        }
        addSpend(integrationId, day, 0.0); // creates the row and rolls the day over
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
    }

    private static Bson source(String integrationId, String sourceId) {
        return Filters.and(Filters.eq("integrationId", integrationId), Filters.eq("sourceId", sourceId));
    }

    private static SourceState toState(Document document) {
        return new SourceState(document.getString("integrationId"), document.getString("sourceId"), document.getString("sourceUrl"),
                document.getString("etag"), document.getString("lastModified"), instant(document.getDate("baselinedAt")),
                instant(document.getDate("lastListedAt")), instant(document.getDate("lastPolledAt")), (int) number(document.get("failures")),
                instant(document.getDate("backoffUntil")), document.getString("lastError"), Boolean.TRUE.equals(document.getBoolean("stopped")),
                instant(document.getDate("possibleGapAt")), document.getString("tdmReservation"));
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
