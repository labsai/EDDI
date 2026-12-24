/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import ai.labs.eddi.engine.org.OrgCollections;
import com.mongodb.MongoException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;

/** MongoDB {@link IDelegationAllowanceStore}: one document per delegation. */
@ApplicationScoped
@DefaultBean
public class MongoDelegationAllowanceStore implements IDelegationAllowanceStore {

    private static final Logger LOGGER = Logger.getLogger(MongoDelegationAllowanceStore.class);

    static final String COLLECTION = "delegation_allowances";
    private static final String F_PARENT = "parentId";
    private static final String F_CALLER = "callerConversationId";
    private static final String F_CALLEE = "calleeConversationId";
    private static final String F_CHARGED = "chargedUsd";
    private static final String F_CALLEE_SPENT = "calleeSpentUsd";
    private static final String F_SETTLED = "settledUsd";

    private final MongoCollection<Document> rows;
    private volatile boolean indexesReady;

    @Inject
    public MongoDelegationAllowanceStore(MongoDatabase database) {
        this.rows = database.getCollection(COLLECTION);
    }

    /** Created with the first row; without them the lookups scan. */
    private void ensureIndexes() {
        if (indexesReady) {
            return;
        }
        try {
            for (String field : List.of(F_CALLER, F_CALLEE, F_PARENT)) {
                rows.createIndex(Indexes.ascending(field), new IndexOptions().name("idx_delegation_allowances_" + field));
            }
            indexesReady = true;
        } catch (MongoException e) {
            LOGGER.debugf("Could not create the %s indexes; retried with the next row: %s", COLLECTION, sanitize(e.getMessage()));
        }
    }

    /** Limits a filter to the bound org. */
    private static Bson scoped(Bson filter) {
        return OrgCollections.filter(filter);
    }

    private static <T> T with(String failure, Supplier<T> work) {
        try {
            return work.get();
        } catch (MongoException e) {
            throw new DelegationStoreException(failure, e);
        }
    }

    @Override
    public void add(DelegationAllowance allowance) {
        with("Could not store a delegation's allowance", () -> rows.insertOne(OrgCollections.stamp(new Document("_id", allowance.id())
                .append(F_PARENT, allowance.parentId()).append(F_CALLER, allowance.callerConversationId())
                .append("callerStep", allowance.callerStep()).append(F_CALLEE, allowance.calleeConversationId())
                .append("allowanceUsd", allowance.allowanceUsd()).append(F_CHARGED, allowance.chargedUsd())
                .append("anyTurn", allowance.anyTurn()).append(F_CALLEE_SPENT, allowance.calleeSpentUsd()).append(F_SETTLED, allowance.settledUsd())
                .append("expiresAt", allowance.expiresAt().toEpochMilli()))));
        ensureIndexes();
    }

    @Override
    public Optional<DelegationAllowance> find(String id) {
        return find("_id", id).stream().findFirst();
    }

    @Override
    public void attach(String id, String calleeConversationId) {
        updateOpen(id, Updates.set(F_CALLEE, calleeConversationId));
    }

    @Override
    public void letGo(String id, boolean anyTurn, Instant expiresAt) {
        updateOpen(id, Updates.combine(Updates.set("anyTurn", anyTurn), Updates.set("expiresAt", expiresAt.toEpochMilli())));
    }

    @Override
    public void finish(String id, double calleeSpentUsd) {
        update(and(eq("_id", id), eq(F_SETTLED, null), eq(F_CALLEE_SPENT, null)), Updates.set(F_CALLEE_SPENT, calleeSpentUsd));
    }

    @Override
    public void forgetCallee(String id) {
        update(eq("_id", id), Updates.set(F_CALLEE, null));
    }

    @Override
    public void forgetCaller(String id, double chargedUsd) {
        update(eq("_id", id), Updates.combine(Updates.set(F_CALLER, null), Updates.set(F_CHARGED, chargedUsd)));
    }

    @Override
    public void settle(String id, double settledUsd) {
        updateOpen(id, Updates.combine(Updates.set(F_SETTLED, settledUsd), Updates.set(F_CALLEE, null)));
    }

    private void updateOpen(String id, Bson update) {
        update(and(eq("_id", id), eq(F_SETTLED, null)), update);
    }

    private void update(Bson which, Bson update) {
        with("Could not change a delegation's allowance", () -> rows.updateOne(scoped(which), update));
    }

    @Override
    public void delete(String id) {
        with("Could not delete a delegation's allowance", () -> rows.deleteOne(scoped(eq("_id", id))));
    }

    @Override
    public List<DelegationAllowance> findByCaller(String conversationId) {
        return find(F_CALLER, conversationId);
    }

    @Override
    public List<DelegationAllowance> findByCallee(String conversationId) {
        return find(F_CALLEE, conversationId);
    }

    @Override
    public List<DelegationAllowance> findByParent(String id) {
        return find(F_PARENT, id);
    }

    private List<DelegationAllowance> find(String field, String value) {
        return with("Could not read delegation allowances", () -> rows.find(scoped(eq(field, value))).map(MongoDelegationAllowanceStore::toAllowance)
                .into(new ArrayList<>()));
    }

    private static DelegationAllowance toAllowance(Document row) {
        return new DelegationAllowance(row.getString("_id"), row.getString(F_PARENT), row.getString(F_CALLER), row.getInteger("callerStep", 0),
                row.getString(F_CALLEE), row.get("allowanceUsd", Number.class).doubleValue(), row.get(F_CHARGED, Number.class).doubleValue(),
                row.getBoolean("anyTurn", false), amount(row, F_CALLEE_SPENT), amount(row, F_SETTLED),
                Instant.ofEpochMilli(row.get("expiresAt", Number.class).longValue()));
    }

    private static Double amount(Document row, String field) {
        return row.get(field) instanceof Number usd ? usd.doubleValue() : null;
    }
}
