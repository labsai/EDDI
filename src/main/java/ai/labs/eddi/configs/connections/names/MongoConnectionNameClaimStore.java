/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * MongoDB implementation of {@link IConnectionNameClaimStore}.
 * <p>
 * The unique compound index on {@code (tenantId, name)} is the whole guarantee;
 * every method below is a single conditional write against it.
 * <p>
 * Timestamps come from the <b>server</b> clock ({@code $currentDate},
 * {@code $$NOW}), so replicas with skewed clocks agree on when a claim went
 * stale. {@code $$NOW} needs MongoDB 4.2 or later; EDDI supports 6.0+.
 * <p>
 * The reliance and withdrawal marks are fields a claim written before they
 * existed does not have. An absent field reads as unset — every filter on them
 * is {@code $ne}, never an equality on a default — so no migration is needed.
 */
@ApplicationScoped
@DefaultBean
public class MongoConnectionNameClaimStore implements IConnectionNameClaimStore {

    static final String COLLECTION = "connection_name_claims";

    private static final String FIELD_TENANT = "tenantId";
    private static final String FIELD_NAME = "name";
    private static final String FIELD_TOKEN = "token";
    private static final String FIELD_CONNECTION_ID = "connectionId";
    private static final String FIELD_CLAIMED_AT = "claimedAt";
    static final String FIELD_RELIED_ON = "reliedOnConnectionId";
    static final String FIELD_WITHDRAWING = "withdrawingConnectionId";

    private final MongoCollection<Document> claims;

    @Inject
    public MongoConnectionNameClaimStore(MongoDatabase database) {
        this.claims = database.getCollection(COLLECTION);
        this.claims.createIndex(Indexes.compoundIndex(Indexes.ascending(FIELD_TENANT), Indexes.ascending(FIELD_NAME)),
                new IndexOptions().name("idx_connection_name_claim_tenant_name").unique(true).background(true));
    }

    private static Bson key(String tenantId, String name) {
        return Filters.and(Filters.eq(FIELD_TENANT, tenantId), Filters.eq(FIELD_NAME, name));
    }

    @Override
    public boolean claim(String tenantId, String name, String token) {
        // An upsert whose filter includes the fresh token can never match an
        // existing claim, so it always inserts — and the unique index turns a second
        // claim on the same name into a duplicate-key error. An upsert rather than
        // insertOne only so that claimedAt can come from the server clock.
        try {
            claims.updateOne(Filters.and(key(tenantId, name), Filters.eq(FIELD_TOKEN, token)),
                    Updates.combine(Updates.setOnInsert(FIELD_CONNECTION_ID, null), Updates.currentDate(FIELD_CLAIMED_AT)),
                    new UpdateOptions().upsert(true));
            return true;
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public Optional<NameClaim> find(String tenantId, String name) {
        Document document = claims.find(key(tenantId, name)).first();
        return Optional.ofNullable(document).map(MongoConnectionNameClaimStore::toClaim);
    }

    private static NameClaim toClaim(Document found) {
        return new NameClaim(found.getString(FIELD_TENANT), found.getString(FIELD_NAME), found.getString(FIELD_TOKEN),
                found.getString(FIELD_CONNECTION_ID), found.getString(FIELD_RELIED_ON), found.getString(FIELD_WITHDRAWING));
    }

    @Override
    public boolean takeOver(NameClaim expected, String newToken, Duration staleAfter) {
        Bson holder;
        if (expected.connectionId() == null) {
            // Stale by the server's clock: claimedAt < $$NOW - staleAfter.
            Bson olderThanBound = Filters.expr(
                    new Document("$lt", List.of("$" + FIELD_CLAIMED_AT, new Document("$subtract", List.of("$$NOW", staleAfter.toMillis())))));
            holder = Filters.and(Filters.eq(FIELD_CONNECTION_ID, null), olderThanBound);
        } else {
            holder = Filters.eq(FIELD_CONNECTION_ID, expected.connectionId());
        }
        Bson filter = Filters.and(key(expected.tenantId(), expected.name()), Filters.eq(FIELD_TOKEN, expected.token()), holder);
        Bson update = Updates.combine(Updates.set(FIELD_TOKEN, newToken), Updates.set(FIELD_CONNECTION_ID, null),
                Updates.currentDate(FIELD_CLAIMED_AT), Updates.unset(FIELD_RELIED_ON), Updates.unset(FIELD_WITHDRAWING));
        // matchedCount: matching the filter is what winning the compare-and-set means.
        return claims.updateOne(filter, update).getMatchedCount() == 1;
    }

    @Override
    public boolean recordConnection(String tenantId, String name, String token, String connectionId) {
        return claims.updateOne(Filters.and(key(tenantId, name), Filters.eq(FIELD_TOKEN, token)), Updates.set(FIELD_CONNECTION_ID, connectionId))
                .getMatchedCount() == 1;
    }

    @Override
    public boolean release(String tenantId, String name, String token) {
        return claims.deleteOne(Filters.and(key(tenantId, name), Filters.eq(FIELD_TOKEN, token))).getDeletedCount() > 0;
    }

    @Override
    public boolean releaseConnection(String tenantId, String name, String connectionId) {
        return claims.deleteOne(Filters.and(key(tenantId, name), Filters.eq(FIELD_CONNECTION_ID, connectionId))).getDeletedCount() > 0;
    }

    @Override
    public Reliance markReliedOn(String tenantId, String name, String connectionId) {
        // One findOneAndUpdate with a pipeline update: the mark is set only when the
        // claim holds this connection and is not withdrawing it, and the document
        // returned is the claim as that same write left it, so the answer cannot be
        // overtaken by a withdrawal between a write and a read. A missing field in
        // the $cond reads as unset; the else branch writes the field back as it was.
        Document holdsIt = new Document("$eq", List.of("$" + FIELD_CONNECTION_ID, new Document("$literal", connectionId)));
        Document notWithdrawing = new Document("$ne", List.of("$" + FIELD_WITHDRAWING, "$" + FIELD_CONNECTION_ID));
        Document mark = new Document("$cond",
                List.of(new Document("$and", List.of(holdsIt, notWithdrawing)), "$" + FIELD_CONNECTION_ID, "$" + FIELD_RELIED_ON));
        Document after = claims.findOneAndUpdate(key(tenantId, name), List.of(new Document("$set", new Document(FIELD_RELIED_ON, mark))),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        return IConnectionNameClaimStore.relianceOf(after == null ? null : toClaim(after), connectionId);
    }

    @Override
    public boolean withdraw(String tenantId, String name, String connectionId) {
        Bson filter = Filters.and(key(tenantId, name), Filters.eq(FIELD_CONNECTION_ID, connectionId), Filters.ne(FIELD_RELIED_ON, connectionId),
                Filters.ne(FIELD_WITHDRAWING, connectionId));
        return claims.updateOne(filter, Updates.set(FIELD_WITHDRAWING, connectionId)).getMatchedCount() == 1;
    }

    @Override
    public boolean cancelWithdrawal(String tenantId, String name, String connectionId) {
        Bson filter = Filters.and(key(tenantId, name), Filters.eq(FIELD_CONNECTION_ID, connectionId), Filters.eq(FIELD_WITHDRAWING, connectionId));
        return claims.updateOne(filter, Updates.unset(FIELD_WITHDRAWING)).getMatchedCount() == 1;
    }
}
