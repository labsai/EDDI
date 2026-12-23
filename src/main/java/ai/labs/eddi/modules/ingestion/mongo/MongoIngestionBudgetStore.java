/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.mongo;

import ai.labs.eddi.modules.ingestion.IIngestionBudgetStore;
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

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.lte;

/**
 * MongoDB implementation of {@link IIngestionBudgetStore}: one document per
 * budget window in {@code rag_ingestion_budgets}, keyed by the budget key.
 *
 * <p>
 * {@link #reserve} is a single {@code findOneAndUpdate} whose filter carries
 * {@code spent <= limit - amount}: the server evaluates the filter and applies
 * the increment under the document's lock, so reservers on any node cannot
 * overshoot. When the document exists but the amount does not fit, the filter
 * misses and the upsert collides with the existing {@code _id}; that
 * duplicate-key error is the refusal. It is also what the loser of two
 * reservers creating a window's first document at once gets although there may
 * be room, so the duplicate-key branch asks once more without the upsert, which
 * settles both cases.
 *
 * <p>
 * A TTL index on {@code expiresAt} removes windows that are over. The window is
 * part of the key, so nothing relies on it for correctness.
 */
@ApplicationScoped
@DefaultBean
public class MongoIngestionBudgetStore implements IIngestionBudgetStore {

    static final String COLLECTION = "rag_ingestion_budgets";

    private static final String FIELD_ID = "_id";
    private static final String FIELD_SPENT = "spent";
    private static final String FIELD_EXPIRES = "expiresAt";

    private final MongoCollection<Document> budgets;

    @Inject
    public MongoIngestionBudgetStore(MongoDatabase database) {
        this.budgets = database.getCollection(COLLECTION);
        this.budgets.createIndex(Indexes.ascending(FIELD_EXPIRES),
                new IndexOptions().name("idx_rag_ingestion_budget_ttl").expireAfter(0L, TimeUnit.SECONDS));
    }

    @Override
    public boolean reserve(String budgetKey, long amount, long limit, Instant expiresAt) {
        if (amount <= 0) {
            return true;
        }
        if (amount > limit) {
            return false;
        }
        Bson fits = and(eq(FIELD_ID, budgetKey), lte(FIELD_SPENT, limit - amount));
        Document after;
        try {
            after = budgets.findOneAndUpdate(fits,
                    Updates.combine(Updates.inc(FIELD_SPENT, amount), Updates.max(FIELD_EXPIRES, Date.from(expiresAt))),
                    new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
        } catch (MongoException e) {
            if (ErrorCategory.fromErrorCode(e.getCode()) != ErrorCategory.DUPLICATE_KEY) {
                throw e;
            }
            // The document exists: either the amount does not fit, or another reserver
            // created it between this filter and this insert. Asked again, without the
            // upsert, the filter decides.
            after = budgets.findOneAndUpdate(fits,
                    Updates.combine(Updates.inc(FIELD_SPENT, amount), Updates.max(FIELD_EXPIRES, Date.from(expiresAt))),
                    new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        }
        return after != null;
    }

    @Override
    public void release(String budgetKey, long amount) {
        if (amount <= 0) {
            return;
        }
        // A pipeline update, so the result is clamped against the stored value: a
        // release never takes the counter below zero.
        List<Bson> update = List.of(new Document("$set", new Document(FIELD_SPENT,
                new Document("$max", List.of(0L, new Document("$subtract", List.of("$" + FIELD_SPENT, amount)))))));
        budgets.updateOne(eq(FIELD_ID, budgetKey), update);
    }

    @Override
    public long spent(String budgetKey) {
        Document found = budgets.find(eq(FIELD_ID, budgetKey)).first();
        if (found == null) {
            return 0L;
        }
        Object spent = found.get(FIELD_SPENT);
        return spent instanceof Number number ? number.longValue() : 0L;
    }
}
