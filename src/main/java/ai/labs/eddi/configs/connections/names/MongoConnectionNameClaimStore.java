/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import ai.labs.eddi.engine.org.OrgCollections;
import com.mongodb.ErrorCategory;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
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
import java.util.ArrayList;
import java.util.Arrays;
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
 * The provisional reliances are an array of {@code {connectionId, token}}
 * ({@value #FIELD_RELIANTS}), absent read as empty.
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
    static final String FIELD_RELIANTS = "reliants";
    static final String FIELD_ABANDONED = "abandonedConnectionId";
    private static final String RELIANT_CONNECTION = "connectionId";
    private static final String RELIANT_TOKEN = "token";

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

    /**
     * Every filter on this store's collection goes through
     * {@link OrgCollections#filter}: unchanged before the marker, limited to the
     * bound org after it (plan §8.3).
     */
    private static Bson scoped(Bson filter) {
        return OrgCollections.filter(filter);
    }

    /**
     * Every upsert this store issues sets the bound org on the document (plan
     * §8.1).
     */
    private static Bson stampedUpdate(Bson update) {
        return OrgCollections.stampUpdate(update);
    }

    @Override
    public boolean claim(String tenantId, String name, String token) {
        // An upsert whose filter includes the fresh token can never match an
        // existing claim, so it always inserts — and the unique index turns a second
        // claim on the same name into a duplicate-key error. An upsert rather than
        // insertOne only so that claimedAt can come from the server clock.
        try {
            claims.updateOne(scoped(Filters.and(key(tenantId, name), Filters.eq(FIELD_TOKEN, token))),
                    stampedUpdate(Updates.combine(Updates.setOnInsert(FIELD_CONNECTION_ID, null), Updates.currentDate(FIELD_CLAIMED_AT))),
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
        // From the primary at majority, whatever the client's default: an import
        // decides on this read whether a name is free, and a lagging secondary would
        // answer "no claim" for a create that already holds the name.
        Document document = claims.withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
                .find(scoped(key(tenantId, name)))
                .first();
        return Optional.ofNullable(document).map(MongoConnectionNameClaimStore::toClaim);
    }

    private static NameClaim toClaim(Document found) {
        List<Reliant> reliants = new ArrayList<>();
        Object stored = found.get(FIELD_RELIANTS);
        if (stored instanceof List<?> entries) {
            for (Object entry : entries) {
                if (entry instanceof Document reliant) {
                    reliants.add(new Reliant(reliant.getString(RELIANT_CONNECTION), reliant.getString(RELIANT_TOKEN)));
                }
            }
        }
        return new NameClaim(found.getString(FIELD_TENANT), found.getString(FIELD_NAME), found.getString(FIELD_TOKEN),
                found.getString(FIELD_CONNECTION_ID), found.getString(FIELD_RELIED_ON), found.getString(FIELD_WITHDRAWING), reliants,
                found.getString(FIELD_ABANDONED));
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
                Updates.currentDate(FIELD_CLAIMED_AT), Updates.unset(FIELD_RELIED_ON), Updates.unset(FIELD_WITHDRAWING),
                Updates.unset(FIELD_RELIANTS),
                Updates.unset(FIELD_ABANDONED));
        // matchedCount: matching the filter is what winning the compare-and-set means.
        return claims.updateOne(scoped(filter), update).getMatchedCount() == 1;
    }

    @Override
    public boolean recordConnection(String tenantId, String name, String token, String connectionId) {
        return claims
                .updateOne(scoped(Filters.and(key(tenantId, name), Filters.eq(FIELD_TOKEN, token))), Updates.set(FIELD_CONNECTION_ID, connectionId))
                .getMatchedCount() == 1;
    }

    @Override
    public boolean release(String tenantId, String name, String token) {
        return claims.deleteOne(scoped(Filters.and(key(tenantId, name), Filters.eq(FIELD_TOKEN, token)))).getDeletedCount() > 0;
    }

    @Override
    public boolean releaseConnection(String tenantId, String name, String connectionId) {
        return claims.deleteOne(scoped(Filters.and(key(tenantId, name), Filters.eq(FIELD_CONNECTION_ID, connectionId)))).getDeletedCount() > 0;
    }

    @Override
    public Reliance markReliedOn(String tenantId, String name, String connectionId, String relianceToken) {
        // One findOneAndUpdate with a pipeline update: the reliance is added only when
        // the claim holds this connection and is not withdrawing it, and the document
        // returned is the claim as that same write left it, so the answer cannot be
        // overtaken by a withdrawal between a write and a read. A missing field in
        // the $cond reads as unset; the else branch writes the field back as it was.
        // $setUnion: marking again under the same token adds nothing.
        Document holdsIt = new Document("$eq", List.of("$" + FIELD_CONNECTION_ID, new Document("$literal", connectionId)));
        Document notWithdrawing = new Document("$ne", List.of("$" + FIELD_WITHDRAWING, "$" + FIELD_CONNECTION_ID));
        Document added = new Document("$setUnion", List.of(reliants(),
                List.of(new Document("$literal", new Document(RELIANT_CONNECTION, connectionId).append(RELIANT_TOKEN, relianceToken)))));
        Document mark = new Document("$cond", List.of(new Document("$and", List.of(holdsIt, notWithdrawing)), added, "$" + FIELD_RELIANTS));
        Document after = claims.findOneAndUpdate(scoped(key(tenantId, name)), List.of(new Document("$set", new Document(FIELD_RELIANTS, mark))),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        return IConnectionNameClaimStore.relianceOf(after == null ? null : toClaim(after), connectionId);
    }

    @Override
    public boolean confirmReliance(String tenantId, String name, String connectionId, String relianceToken) {
        Document holdsIt = new Document("$eq", List.of("$" + FIELD_CONNECTION_ID, new Document("$literal", connectionId)));
        Document set = new Document(FIELD_RELIANTS, without(relianceToken)).append(FIELD_RELIED_ON,
                new Document("$cond", List.of(holdsIt, "$" + FIELD_CONNECTION_ID, "$" + FIELD_RELIED_ON)));
        Document after = claims.findOneAndUpdate(scoped(key(tenantId, name)), List.of(new Document("$set", set)),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        return after != null && toClaim(after).permanentlyReliedOn() && connectionId.equals(after.getString(FIELD_CONNECTION_ID));
    }

    @Override
    public boolean releaseReliance(String tenantId, String name, String connectionId, String relianceToken) {
        // Two stages of one update: the first removes the reliance, the second reads
        // what it left. Returned as it was before, so the hand-off is decided from the
        // same document the write started from (NameClaim#handsOffWithdrawal).
        Document holdsIt = new Document("$eq", List.of("$" + FIELD_CONNECTION_ID, new Document("$literal", connectionId)));
        Document abandoned = new Document("$eq", List.of("$" + FIELD_ABANDONED, "$" + FIELD_CONNECTION_ID));
        Document notWithdrawing = new Document("$ne", List.of("$" + FIELD_WITHDRAWING, "$" + FIELD_CONNECTION_ID));
        Document handOff = new Document("$and", List.of(holdsIt, abandoned, notWithdrawing, notReliedOn()));
        Document before = claims.findOneAndUpdate(scoped(key(tenantId, name)),
                List.of(new Document("$set", new Document(FIELD_RELIANTS, without(relianceToken))), new Document("$set",
                        new Document(FIELD_WITHDRAWING,
                                new Document("$cond", List.of(handOff, "$" + FIELD_CONNECTION_ID, "$" + FIELD_WITHDRAWING))))),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE));
        return before != null && toClaim(before).handsOffWithdrawal(connectionId, relianceToken);
    }

    @Override
    public Withdrawal withdraw(String tenantId, String name, String connectionId) {
        // One stage: both fields are computed from the claim as it was. Relied on: the
        // creator's give-up is recorded instead of the withdrawal.
        Bson filter = Filters.and(key(tenantId, name), Filters.eq(FIELD_CONNECTION_ID, connectionId), Filters.ne(FIELD_WITHDRAWING, connectionId));
        Document free = notReliedOn();
        Document set = new Document(FIELD_WITHDRAWING, new Document("$cond", List.of(free, "$" + FIELD_CONNECTION_ID, "$" + FIELD_WITHDRAWING)))
                .append(FIELD_ABANDONED, new Document("$cond", List.of(free, "$" + FIELD_ABANDONED, "$" + FIELD_CONNECTION_ID)));
        Document after = claims.findOneAndUpdate(scoped(filter), List.of(new Document("$set", set)),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (after == null) {
            return Withdrawal.REFUSED;
        }
        return toClaim(after).withdrawing() ? Withdrawal.WITHDRAWN : Withdrawal.LEFT_TO_RELIERS;
    }

    /** The stored provisional reliances, an absent field read as none. */
    private static Document reliants() {
        return new Document("$ifNull", Arrays.asList("$" + FIELD_RELIANTS, List.of()));
    }

    /** The provisional reliances without {@code token}'s. */
    private static Document without(String token) {
        return new Document("$filter", new Document("input", reliants()).append("cond",
                new Document("$ne", List.of("$$this." + RELIANT_TOKEN, new Document("$literal", token)))));
    }

    /**
     * Neither a permanent nor a provisional reliance on the connection the claim
     * holds.
     */
    private static Document notReliedOn() {
        Document permanent = new Document("$ne", List.of("$" + FIELD_RELIED_ON, "$" + FIELD_CONNECTION_ID));
        Document provisional = new Document("$eq", List.of(new Document("$size", new Document("$filter", new Document("input", reliants())
                .append("cond", new Document("$eq", List.of("$$this." + RELIANT_CONNECTION, "$" + FIELD_CONNECTION_ID))))), 0));
        return new Document("$and", List.of(permanent, provisional));
    }

    @Override
    public boolean cancelWithdrawal(String tenantId, String name, String connectionId) {
        Bson filter = Filters.and(key(tenantId, name), Filters.eq(FIELD_CONNECTION_ID, connectionId), Filters.eq(FIELD_WITHDRAWING, connectionId));
        return claims.updateOne(scoped(filter), Updates.unset(FIELD_WITHDRAWING)).getMatchedCount() == 1;
    }
}
