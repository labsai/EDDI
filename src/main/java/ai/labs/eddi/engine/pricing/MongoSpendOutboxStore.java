/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.lte;

/** MongoDB {@link ISpendOutboxStore}: one document per charge. */
@ApplicationScoped
@DefaultBean
public class MongoSpendOutboxStore implements ISpendOutboxStore {

    private static final Logger LOGGER = Logger.getLogger(MongoSpendOutboxStore.class);

    static final String COLLECTION = "spend_outbox";

    private final MongoCollection<Document> charges;
    private volatile boolean indexesReady;

    @Inject
    public MongoSpendOutboxStore(MongoDatabase database) {
        this.charges = database.getCollection(COLLECTION);
    }

    /** Created with the first row; without them the lookups scan. */
    private void ensureIndexes() {
        if (indexesReady) {
            return;
        }
        try {
            charges.createIndex(Indexes.ascending("incurredAt"), new IndexOptions().name("idx_spend_outbox_incurred"));
            charges.createIndex(Indexes.ascending("userId"), new IndexOptions().name("idx_spend_outbox_user"));
            indexesReady = true;
        } catch (MongoException e) {
            LOGGER.debugf("Could not create the %s indexes; retried with the next row: %s", COLLECTION, sanitize(e.getMessage()));
        }
    }

    @Override
    public void add(SpendCharge charge) {
        Document fields = new Document("target", charge.target().name()).append("subject", charge.subject()).append("epochDay", charge.epochDay())
                .append("incurredAt", charge.incurredAt().toEpochMilli()).append("dueAt", 0L).append("usd", charge.usd())
                .append("retentionDays", charge.retentionDays()).append("kind", charge.kind() != null ? charge.kind().name() : null)
                .append("userId", charge.userId()).append("groupId", charge.groupId()).append("groupConversationId", charge.groupConversationId())
                .append("detail", charge.detail()).append("unpricedCalls", charge.unpricedCalls()).append("inputTokens", charge.inputTokens())
                .append("outputTokens", charge.outputTokens());
        try {
            charges.updateOne(eq("_id", charge.id()), new Document("$setOnInsert", fields), new UpdateOptions().upsert(true));
        } catch (MongoException e) {
            throw new SpendOutboxException("Could not store a spend charge", e);
        }
        ensureIndexes();
    }

    @Override
    public Optional<SpendCharge> claimNext(Instant now, Instant leaseUntil) {
        try {
            return Optional.ofNullable(charges.findOneAndUpdate(lte("dueAt", now.toEpochMilli()), Updates.set("dueAt", leaseUntil.toEpochMilli()),
                    new FindOneAndUpdateOptions().sort(Sorts.ascending("incurredAt", "_id")))).map(MongoSpendOutboxStore::toCharge);
        } catch (MongoException e) {
            throw new SpendOutboxException("Could not claim a spend charge", e);
        }
    }

    @Override
    public boolean settle(String id) {
        try {
            return charges.deleteOne(eq("_id", id)).getDeletedCount() > 0;
        } catch (MongoException e) {
            throw new SpendOutboxException("Could not remove a posted spend charge", e);
        }
    }

    @Override
    public List<SpendCharge> findByUser(String userId, int max) {
        if (userId == null || max <= 0) {
            return List.of();
        }
        try {
            List<SpendCharge> found = new ArrayList<>();
            // Primary and majority: an erasure verifies with this read.
            for (Document document : charges.withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
                    .find(eq("userId", userId)).sort(Sorts.ascending("incurredAt", "_id")).limit(max)) {
                found.add(toCharge(document));
            }
            return found;
        } catch (MongoException e) {
            throw new SpendOutboxException("Could not read spend charges", e);
        }
    }

    @Override
    public long eraseUser(String userId) {
        if (userId == null) {
            return 0L;
        }
        try {
            long deleted = charges.deleteMany(and(eq("userId", userId), eq("target", SpendCharge.Target.USER_DAY.name()))).getDeletedCount();
            // Only the tenants': a daily charge stored since the delete keeps its user, so
            // the erasure's verification still finds it.
            return deleted + charges.updateMany(and(eq("userId", userId), eq("target", SpendCharge.Target.TENANT_MONTH.name())),
                    Updates.set("userId", null)).getModifiedCount();
        } catch (MongoException e) {
            throw new SpendOutboxException("Could not erase spend charges", e);
        }
    }

    @Override
    public void eraseCharge(String id) {
        try {
            charges.deleteOne(and(eq("_id", id), eq("target", SpendCharge.Target.USER_DAY.name())));
            charges.updateOne(and(eq("_id", id), eq("target", SpendCharge.Target.TENANT_MONTH.name())), Updates.set("userId", null));
        } catch (MongoException e) {
            throw new SpendOutboxException("Could not erase a spend charge", e);
        }
    }

    private static SpendCharge toCharge(Document d) {
        String kind = d.getString("kind");
        return new SpendCharge(d.getString("_id"), SpendCharge.Target.valueOf(d.getString("target")), d.getString("subject"), number(d, "epochDay"),
                Instant.ofEpochMilli(number(d, "incurredAt")), d.get("usd", Number.class).doubleValue(), (int) number(d, "retentionDays"),
                kind != null ? SpendEvent.Kind.valueOf(kind) : null, d.getString("userId"), d.getString("groupId"),
                d.getString("groupConversationId"), d.getString("detail"), (int) number(d, "unpricedCalls"), number(d, "inputTokens"),
                number(d, "outputTokens"));
    }

    private static long number(Document document, String field) {
        return document.get(field) instanceof Number n ? n.longValue() : 0L;
    }
}
