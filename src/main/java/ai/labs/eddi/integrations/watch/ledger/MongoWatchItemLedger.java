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
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * MongoDB implementation of {@link IWatchItemLedger}: collection
 * {@code watch_items}. Every state change is a conditional update of single
 * documents; text from a feed is only ever a value of a {@code $set}, never
 * part of an aggregation expression.
 * <p>
 * Claims of one integration are serialised by a short lease in
 * {@code watch_claim_locks}, as MongoDB has no multi-document claim: without it
 * two callers could split the group of a retried delivery between them.
 */
@ApplicationScoped
@DefaultBean
public class MongoWatchItemLedger implements IWatchItemLedger {

    static final String COLLECTION = "watch_items";
    static final String LOCKS = "watch_claim_locks";

    private static final int DUPLICATE_KEY_ERROR_CODE = 11000;
    /** A claimer that died frees the integration after this long. */
    private static final Duration LOCK_LEASE = Duration.ofSeconds(30);

    private static final String F_INTEGRATION = "integrationId";
    private static final String F_SOURCE = "sourceId";
    private static final String F_KEY = "itemKey";
    private static final String F_HASH = "contentHash";
    private static final String F_CHANGE = "change";
    private static final String F_STATE = "state";
    private static final String F_DELIVERY = "deliveryId";
    private static final String F_CLAIM = "claimToken";
    private static final String F_DEADLINE = "claimDeadline";
    private static final String F_REQUEUE = "requeue";
    private static final String F_ATTEMPTS = "attempts";
    private static final String F_NEXT = "nextAttemptAt";
    private static final String F_ERROR = "lastError";
    private static final String F_FIRST = "firstSeenAt";
    private static final String F_LAST = "lastSeenAt";

    private final MongoCollection<Document> rows;
    private final MongoCollection<Document> locks;

    @Inject
    public MongoWatchItemLedger(MongoDatabase database) {
        this.rows = database.getCollection(COLLECTION);
        this.locks = database.getCollection(LOCKS);
        rows.createIndex(Indexes.ascending(F_INTEGRATION, F_SOURCE, F_KEY), new IndexOptions().name("idx_watch_items_key").unique(true));
        rows.createIndex(Indexes.ascending(F_INTEGRATION, F_STATE, F_FIRST, F_SOURCE, F_KEY), new IndexOptions().name("idx_watch_items_state"));
        rows.createIndex(Indexes.ascending(F_INTEGRATION, F_CLAIM), new IndexOptions().name("idx_watch_items_claim"));
        rows.createIndex(Indexes.ascending(F_INTEGRATION, F_DELIVERY), new IndexOptions().name("idx_watch_items_delivery"));
        rows.createIndex(Indexes.compoundIndex(Indexes.ascending(F_INTEGRATION), Indexes.descending(F_FIRST, F_SOURCE, F_KEY)),
                new IndexOptions().name("idx_watch_items_recent"));
        rows.createIndex(Indexes.ascending(F_INTEGRATION, F_LAST), new IndexOptions().name("idx_watch_items_seen"));
        rows.createIndex(Indexes.ascending(F_STATE), new IndexOptions().name("idx_watch_items_pending"));
    }

    @Override
    public List<WatchItem> insertIfAbsent(List<WatchItem> items) {
        List<WatchItem> written = new ArrayList<>();
        for (WatchItem item : items) {
            try {
                rows.insertOne(toDocument(item));
                written.add(item);
            } catch (MongoWriteException e) {
                if (e.getError().getCode() != DUPLICATE_KEY_ERROR_CODE) {
                    throw e;
                }
            }
        }
        return written;
    }

    @Override
    public Map<String, WatchItem> findKnown(String integrationId, String sourceId, Collection<String> itemKeys) {
        Map<String, String> requested = new LinkedHashMap<>();
        itemKeys.forEach(key -> requested.put(IWatchItemLedger.itemKey(key), key));
        Map<String, WatchItem> found = new LinkedHashMap<>();
        if (requested.isEmpty()) {
            return found;
        }
        for (Document document : rows.find(Filters.and(source(integrationId, sourceId), Filters.in(F_KEY, requested.keySet())))) {
            found.put(requested.get(document.getString(F_KEY)), toItem(document));
        }
        return found;
    }

    @Override
    public MarkResult markChanged(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash, Payload payload,
                                  Instant now) {
        Bson row = Filters.and(source(integrationId, sourceId), Filters.eq(F_KEY, IWatchItemLedger.itemKey(itemKey)));
        Bson expected = Filters.and(row, Filters.eq(F_HASH, WatchText.cap(expectedHash, MAX_HASH)));
        List<Bson> content = new ArrayList<>(payloadUpdates(payload));
        content.add(Updates.set(F_HASH, WatchText.cap(newHash, MAX_HASH)));
        content.add(Updates.max(F_LAST, date(now)));
        // Each update is conditional on the state it expects; a row that moves between
        // them is caught by the next round.
        for (int round = 0; round < 3; round++) {
            List<Bson> claimed = new ArrayList<>(content);
            claimed.add(Updates.set(F_REQUEUE, true));
            if (rows.updateOne(Filters.and(expected, state(State.CLAIMED)), Updates.combine(claimed)).getMatchedCount() == 1) {
                return MarkResult.QUEUED_AFTER_DELIVERY;
            }
            if (rows.updateOne(Filters.and(expected, state(State.PENDING)), Updates.combine(content)).getMatchedCount() == 1) {
                return MarkResult.UPDATED;
            }
            // A failed item was never delivered, so it stays NEW.
            if (rows.updateOne(Filters.and(expected, state(State.FAILED)), Updates.combine(fresh(content, now))).getMatchedCount() == 1) {
                return MarkResult.UPDATED;
            }
            List<Bson> changed = new ArrayList<>(fresh(content, now));
            changed.add(Updates.set(F_CHANGE, Change.CHANGED.name()));
            if (rows.updateOne(Filters.and(expected, Filters.in(F_STATE, State.BASELINE.name(), State.FILTERED.name(), State.DELIVERED.name())),
                    Updates.combine(changed)).getMatchedCount() == 1) {
                return MarkResult.UPDATED;
            }
            if (rows.countDocuments(expected) == 0) {
                break;
            }
        }
        return rows.countDocuments(row) == 0 ? MarkResult.NOT_FOUND : MarkResult.STALE;
    }

    @Override
    public MarkResult acceptChange(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash, Payload payload,
                                   Instant now) {
        Bson row = Filters.and(source(integrationId, sourceId), Filters.eq(F_KEY, IWatchItemLedger.itemKey(itemKey)));
        Bson expected = Filters.and(row, Filters.eq(F_HASH, WatchText.cap(expectedHash, MAX_HASH)));
        List<Bson> content = new ArrayList<>(payloadUpdates(payload));
        content.add(Updates.set(F_HASH, WatchText.cap(newHash, MAX_HASH)));
        content.add(Updates.max(F_LAST, date(now)));
        List<Bson> stripped = new ArrayList<>(payloadUpdates(payload.stripped()));
        stripped.add(Updates.set(F_HASH, WatchText.cap(newHash, MAX_HASH)));
        stripped.add(Updates.max(F_LAST, date(now)));
        Bson never = Filters.in(F_STATE, State.BASELINE.name(), State.FILTERED.name());
        Bson other = Filters.nin(F_STATE, State.BASELINE.name(), State.FILTERED.name());
        // Two rounds: a row may move from one group to the other between the updates.
        for (int round = 0; round < 2; round++) {
            if (rows.updateOne(Filters.and(expected, never), Updates.combine(stripped)).getMatchedCount() == 1
                    || rows.updateOne(Filters.and(expected, other), Updates.combine(content)).getMatchedCount() == 1) {
                return MarkResult.UPDATED;
            }
            if (rows.countDocuments(expected) == 0) {
                break;
            }
        }
        return rows.countDocuments(row) == 0 ? MarkResult.NOT_FOUND : MarkResult.STALE;
    }

    @Override
    public MarkResult excludeChange(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash, Payload payload,
                                    Instant now) {
        Bson expected = Filters.and(source(integrationId, sourceId), Filters.eq(F_KEY, IWatchItemLedger.itemKey(itemKey)),
                Filters.eq(F_HASH, WatchText.cap(expectedHash, MAX_HASH)));
        List<Bson> filtered = new ArrayList<>(payloadUpdates(payload.stripped()));
        filtered.addAll(List.of(Updates.set(F_HASH, WatchText.cap(newHash, MAX_HASH)), Updates.max(F_LAST, date(now)),
                Updates.set(F_STATE, State.FILTERED.name()), Updates.set(F_DELIVERY, null), Updates.set(F_NEXT, null),
                Updates.set(F_ERROR, null)));
        if (rows.updateOne(Filters.and(expected, state(State.PENDING)), Updates.combine(filtered)).getMatchedCount() == 1) {
            return MarkResult.UPDATED;
        }
        // Claimed, or claimed a moment ago and pending again: left for the next read.
        if (rows.countDocuments(Filters.and(expected, Filters.in(F_STATE, State.CLAIMED.name(), State.PENDING.name()))) > 0) {
            return MarkResult.BUSY;
        }
        return acceptChange(integrationId, sourceId, itemKey, expectedHash, newHash, payload, now);
    }

    /** {@code updates} plus: pending, due now, as a delivery of its own. */
    private static List<Bson> fresh(List<Bson> updates, Instant now) {
        List<Bson> result = new ArrayList<>(updates);
        result.addAll(List.of(Updates.set(F_STATE, State.PENDING.name()), Updates.set(F_ATTEMPTS, 0), Updates.set(F_NEXT, date(now)),
                Updates.set(F_DELIVERY, null), Updates.set(F_CLAIM, null), Updates.set(F_DEADLINE, null), Updates.set(F_REQUEUE, false),
                Updates.set(F_ERROR, null)));
        return result;
    }

    @Override
    public long touch(String integrationId, String sourceId, Collection<String> itemKeys, Instant seenAt) {
        if (itemKeys.isEmpty()) {
            return 0;
        }
        List<String> keys = itemKeys.stream().map(IWatchItemLedger::itemKey).distinct().toList();
        return rows.updateMany(Filters.and(source(integrationId, sourceId), Filters.in(F_KEY, keys)), Updates.max(F_LAST, date(seenAt)))
                .getMatchedCount();
    }

    @Override
    public Optional<Delivery> claim(String integrationId, int maxItems, Instant now, Instant claimDeadline) {
        if (maxItems <= 0) {
            return Optional.empty();
        }
        String token = UUID.randomUUID().toString();
        if (!lock(integrationId, token)) {
            return Optional.empty();
        }
        boolean ungrouped = false;
        try {
            Bson due = Filters.and(integration(integrationId), state(State.PENDING), Filters.lte(F_NEXT, date(now)));
            Document head = rows.find(due).sort(oldestFirst()).first();
            if (head == null) {
                return Optional.empty();
            }
            String deliveryId = head.getString(F_DELIVERY);
            List<Bson> claim = List.of(Updates.set(F_STATE, State.CLAIMED.name()), Updates.set(F_CLAIM, token),
                    Updates.set(F_DEADLINE, date(claimDeadline)), Updates.set(F_REQUEUE, false));
            if (deliveryId != null) {
                rows.updateMany(Filters.and(integration(integrationId), Filters.eq(F_DELIVERY, deliveryId), state(State.PENDING)),
                        Updates.combine(claim));
            } else {
                ungrouped = true;
                deliveryId = UUID.randomUUID().toString();
                List<Bson> first = new ArrayList<>(claim);
                first.add(Updates.set(F_DELIVERY, deliveryId));
                var options = new FindOneAndUpdateOptions().sort(oldestFirst()).returnDocument(ReturnDocument.AFTER);
                Bson fresh = Filters.and(due, Filters.eq(F_DELIVERY, null));
                for (int i = 0; i < maxItems; i++) {
                    if (rows.findOneAndUpdate(fresh, Updates.combine(first), options) == null) {
                        break;
                    }
                }
            }
            List<WatchItem> items = new ArrayList<>();
            for (Document document : rows.find(Filters.and(integration(integrationId), Filters.eq(F_CLAIM, token))).sort(oldestFirst())) {
                items.add(toItem(document));
            }
            return items.isEmpty() ? Optional.empty() : Optional.of(new Delivery(deliveryId, token, items));
        } catch (RuntimeException e) {
            giveBack(integrationId, token, ungrouped, e);
            throw e;
        } finally {
            locks.deleteOne(Filters.and(Filters.eq("_id", integrationId), Filters.eq("owner", token)));
        }
    }

    /**
     * Undoes a claim that failed half way: rows it had already taken would
     * otherwise be delivered apart from the rest of their group.
     */
    private void giveBack(String integrationId, String token, boolean ungrouped, RuntimeException failure) {
        List<Bson> back = new ArrayList<>(
                List.of(Updates.set(F_STATE, State.PENDING.name()), Updates.set(F_CLAIM, null), Updates.set(F_DEADLINE, null)));
        if (ungrouped) {
            back.add(Updates.set(F_DELIVERY, null));
        }
        try {
            rows.updateMany(held(integrationId, token), Updates.combine(back));
        } catch (RuntimeException e) {
            // The claim deadline recovers them.
            failure.addSuppressed(e);
        }
    }

    private boolean lock(String integrationId, String owner) {
        // The lease is wall-clock time of its own, not the caller's "now".
        Instant wallClock = Instant.now();
        try {
            locks.updateOne(Filters.and(Filters.eq("_id", integrationId), Filters.lte("until", Date.from(wallClock))),
                    Updates.combine(Updates.set("owner", owner), Updates.set("until", Date.from(wallClock.plus(LOCK_LEASE)))),
                    new UpdateOptions().upsert(true));
            return true;
        } catch (MongoWriteException e) {
            if (e.getError().getCode() == DUPLICATE_KEY_ERROR_CODE) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public int complete(String integrationId, String claimToken, DeliveryResult result, Instant now) {
        return completeHeld(held(integrationId, claimToken), result, now);
    }

    @Override
    public int completeItem(String integrationId, String claimToken, String sourceId, String itemKey, DeliveryResult result, Instant now) {
        return completeHeld(heldItem(integrationId, claimToken, sourceId, itemKey), result, now);
    }

    private int completeHeld(Bson held, DeliveryResult result, Instant now) {
        List<Bson> ids = List.of(Updates.set("conversationId", result.conversationId()),
                Updates.set("groupConversationId", result.groupConversationId()), Updates.set("taskId", result.taskId()),
                Updates.set("groupId", result.groupId()));
        List<Bson> delivered = new ArrayList<>(ids);
        delivered.addAll(List.of(Updates.set(F_STATE, State.DELIVERED.name()), Updates.set(F_CLAIM, null), Updates.set(F_DEADLINE, null),
                Updates.set(F_ERROR, null)));
        // Plain rows first: a change that lands between the two updates marks a row
        // that is still claimed, which the second one then takes.
        long changed = rows.updateMany(Filters.and(held, Filters.ne(F_REQUEUE, true)), Updates.combine(delivered)).getModifiedCount();
        List<Bson> again = new ArrayList<>(fresh(ids, now));
        again.add(Updates.set(F_CHANGE, Change.CHANGED.name()));
        changed += rows.updateMany(Filters.and(held, Filters.eq(F_REQUEUE, true)), Updates.combine(again)).getModifiedCount();
        return (int) changed;
    }

    @Override
    public int release(String integrationId, String claimToken, Instant nextAttemptAt, String reason) {
        Bson held = held(integrationId, claimToken);
        List<Bson> back = backToPending(nextAttemptAt, reason);
        long changed = rows.updateMany(Filters.and(held, Filters.gt(F_ATTEMPTS, 0)), Updates.combine(back)).getModifiedCount();
        List<Bson> untried = new ArrayList<>(back);
        untried.add(Updates.set(F_DELIVERY, null));
        changed += rows.updateMany(held, Updates.combine(untried)).getModifiedCount();
        return (int) changed;
    }

    @Override
    public int reschedule(String integrationId, String claimToken, Instant nextAttemptAt, String lastError) {
        List<Bson> back = backToPending(nextAttemptAt, lastError);
        back.add(Updates.inc(F_ATTEMPTS, 1));
        return (int) rows.updateMany(held(integrationId, claimToken), Updates.combine(back)).getModifiedCount();
    }

    private static List<Bson> backToPending(Instant nextAttemptAt, String reason) {
        return new ArrayList<>(List.of(Updates.set(F_STATE, State.PENDING.name()), Updates.set(F_CLAIM, null), Updates.set(F_DEADLINE, null),
                Updates.set(F_REQUEUE, false), Updates.set(F_NEXT, date(nextAttemptAt)),
                Updates.set(F_ERROR, WatchText.cap(reason, MAX_ERROR))));
    }

    @Override
    public int fail(String integrationId, String claimToken, String lastError, Instant now) {
        return (int) failHeld(held(integrationId, claimToken), lastError, now);
    }

    @Override
    public int failItem(String integrationId, String claimToken, String sourceId, String itemKey, String lastError, Instant now) {
        return (int) failHeld(heldItem(integrationId, claimToken, sourceId, itemKey), lastError, now);
    }

    private long failHeld(Bson held, String lastError, Instant now) {
        long changed = rows.updateMany(Filters.and(held, Filters.ne(F_REQUEUE, true)),
                Updates.combine(Updates.set(F_STATE, State.FAILED.name()), Updates.set(F_CLAIM, null), Updates.set(F_DEADLINE, null),
                        Updates.set(F_ERROR, WatchText.cap(lastError, MAX_ERROR)), Updates.inc(F_ATTEMPTS, 1)))
                .getModifiedCount();
        changed += rows.updateMany(Filters.and(held, Filters.eq(F_REQUEUE, true)), Updates.combine(fresh(List.of(), now))).getModifiedCount();
        return changed;
    }

    @Override
    public int recoverExpired(String integrationId, Instant now, Instant nextAttemptAt, int maxAttempts) {
        Bson expired = Filters.and(integration(integrationId), state(State.CLAIMED), Filters.lte(F_DEADLINE, date(now)));
        long changed = failHeld(Filters.and(expired, Filters.gte(F_ATTEMPTS, maxAttempts - 1)), CLAIM_EXPIRED, now);
        List<Bson> back = backToPending(nextAttemptAt, CLAIM_EXPIRED);
        back.add(Updates.inc(F_ATTEMPTS, 1));
        changed += rows.updateMany(Filters.and(expired, Filters.lt(F_ATTEMPTS, maxAttempts - 1)), Updates.combine(back)).getModifiedCount();
        return (int) changed;
    }

    @Override
    public boolean redeliver(String integrationId, String sourceId, String itemKey, Instant now) {
        return rows.updateOne(
                Filters.and(source(integrationId, sourceId), Filters.eq(F_KEY, IWatchItemLedger.itemKey(itemKey)),
                        Filters.ne(F_STATE, State.CLAIMED.name())),
                Updates.combine(fresh(List.of(), now))).getMatchedCount() == 1;
    }

    @Override
    public int dropPending(String integrationId, String sourceId) {
        Bson pending = Filters.and(integration(integrationId), Filters.eq(F_SOURCE, sourceId), state(State.PENDING));
        return (int) rows.updateMany(pending,
                Updates.combine(Updates.set(F_STATE, State.BASELINE.name()), Updates.set("summary", null), Updates.set("updatedAt", null),
                        Updates.set("categories", null), Updates.set("language", null), Updates.set(F_DELIVERY, null), Updates.set(F_NEXT, null),
                        Updates.set(F_ERROR, null)))
                .getModifiedCount();
    }

    @Override
    public long countPending(String integrationId) {
        return rows.countDocuments(Filters.and(integration(integrationId), state(State.PENDING)));
    }

    @Override
    public long countPending() {
        return rows.countDocuments(state(State.PENDING));
    }

    @Override
    public int failOverflow(String integrationId, int cap) {
        Bson pending = Filters.and(integration(integrationId), state(State.PENDING));
        List<Object> ids = new ArrayList<>();
        for (Document document : rows.find(pending).sort(newestFirst()).skip(Math.max(0, cap)).projection(Projections.include("_id"))) {
            ids.add(document.get("_id"));
        }
        if (ids.isEmpty()) {
            return 0;
        }
        return (int) rows.updateMany(Filters.and(Filters.in("_id", ids), state(State.PENDING)),
                Updates.combine(Updates.set(F_STATE, State.FAILED.name()), Updates.set(F_ERROR, BACKLOG_OVERFLOW))).getModifiedCount();
    }

    @Override
    public ItemPage page(String integrationId, ItemQuery query) {
        List<Bson> filters = new ArrayList<>();
        filters.add(integration(integrationId));
        if (query.sourceId() != null) {
            filters.add(Filters.eq(F_SOURCE, query.sourceId()));
        }
        if (query.state() != null) {
            filters.add(state(query.state()));
        }
        Cursor after = query.after();
        if (after != null) {
            Date at = date(after.firstSeenAt());
            filters.add(Filters.or(Filters.lt(F_FIRST, at), Filters.and(Filters.eq(F_FIRST, at), Filters.lt(F_SOURCE, after.sourceId())),
                    Filters.and(Filters.eq(F_FIRST, at), Filters.eq(F_SOURCE, after.sourceId()), Filters.lt(F_KEY, after.itemKey()))));
        }
        List<WatchItem> readAhead = new ArrayList<>();
        for (Document document : rows.find(Filters.and(filters)).sort(newestFirst()).limit(query.limit() + 1)) {
            readAhead.add(toItem(document));
        }
        return ItemPage.of(readAhead, query.limit());
    }

    @Override
    public long deleteExpired(String integrationId, Instant cutoff, Map<String, Instant> lastListedBySource) {
        Instant limit = WatchText.millis(cutoff);
        Bson notClaimed = Filters.and(integration(integrationId), Filters.ne(F_STATE, State.CLAIMED.name()));
        long removed = rows.deleteMany(Filters.and(notClaimed, Filters.nin(F_SOURCE, lastListedBySource.keySet()),
                Filters.lt(F_LAST, date(limit)))).getDeletedCount();
        for (Map.Entry<String, Instant> source : lastListedBySource.entrySet()) {
            Instant listed = WatchText.millis(source.getValue());
            if (listed != null) {
                Instant before = listed.isBefore(limit) ? listed : limit;
                removed += rows.deleteMany(Filters.and(notClaimed, Filters.eq(F_SOURCE, source.getKey()), Filters.lt(F_LAST, date(before))))
                        .getDeletedCount();
            }
        }
        return removed;
    }

    @Override
    public void delete(String integrationId) {
        rows.deleteMany(integration(integrationId));
        locks.deleteOne(Filters.eq("_id", integrationId));
    }

    private static Bson integration(String integrationId) {
        return Filters.eq(F_INTEGRATION, integrationId);
    }

    private static Bson source(String integrationId, String sourceId) {
        return Filters.and(integration(integrationId), Filters.eq(F_SOURCE, sourceId));
    }

    private static Bson state(State state) {
        return Filters.eq(F_STATE, state.name());
    }

    private static Bson held(String integrationId, String claimToken) {
        return Filters.and(integration(integrationId), Filters.eq(F_CLAIM, claimToken), state(State.CLAIMED));
    }

    private static Bson heldItem(String integrationId, String claimToken, String sourceId, String itemKey) {
        return Filters.and(held(integrationId, claimToken), Filters.eq(F_SOURCE, sourceId),
                Filters.eq(F_KEY, IWatchItemLedger.itemKey(itemKey)));
    }

    private static Bson oldestFirst() {
        return Sorts.ascending(F_FIRST, F_SOURCE, F_KEY);
    }

    private static Bson newestFirst() {
        return Sorts.descending(F_FIRST, F_SOURCE, F_KEY);
    }

    private static List<Bson> payloadUpdates(Payload payload) {
        return List.of(Updates.set("title", payload.title()), Updates.set("url", payload.url()), Updates.set("summary", payload.summary()),
                Updates.set("publishedAt", date(payload.publishedAt())), Updates.set("updatedAt", date(payload.updatedAt())),
                Updates.set("categories", payload.categories()), Updates.set("language", payload.language()));
    }

    private static Document toDocument(WatchItem item) {
        Payload payload = item.payload();
        return new Document(F_INTEGRATION, item.integrationId()).append(F_SOURCE, item.sourceId()).append(F_KEY, item.itemKey())
                .append(F_HASH, item.contentHash()).append(F_CHANGE, item.change().name()).append("title", payload.title())
                .append("url", payload.url()).append("summary", payload.summary()).append("publishedAt", date(payload.publishedAt()))
                .append("updatedAt", date(payload.updatedAt())).append("categories", payload.categories())
                .append("language", payload.language()).append(F_STATE, item.state().name()).append(F_DELIVERY, item.deliveryId())
                .append(F_CLAIM, item.claimToken()).append(F_DEADLINE, date(item.claimDeadline()))
                .append("conversationId", item.conversationId()).append("groupConversationId", item.groupConversationId())
                .append("taskId", item.taskId()).append("groupId", item.groupId()).append(F_ATTEMPTS, item.attempts())
                .append(F_NEXT, date(item.nextAttemptAt()))
                .append(F_ERROR, item.lastError()).append(F_FIRST, date(item.firstSeenAt())).append(F_LAST, date(item.lastSeenAt()));
    }

    private static WatchItem toItem(Document document) {
        Payload payload = new Payload(document.getString("title"), document.getString("url"), document.getString("summary"),
                instant(document.getDate("publishedAt")), instant(document.getDate("updatedAt")),
                document.getList("categories", String.class), document.getString("language"));
        return new WatchItem(document.getString(F_INTEGRATION), document.getString(F_SOURCE), document.getString(F_KEY),
                document.getString(F_HASH), Change.valueOf(document.getString(F_CHANGE)), payload, State.valueOf(document.getString(F_STATE)),
                document.getString(F_DELIVERY), document.getString(F_CLAIM), instant(document.getDate(F_DEADLINE)),
                document.getString("conversationId"), document.getString("groupConversationId"), document.getString("taskId"),
                document.getString("groupId"),
                document.getInteger(F_ATTEMPTS, 0), instant(document.getDate(F_NEXT)), document.getString(F_ERROR),
                instant(document.getDate(F_FIRST)), instant(document.getDate(F_LAST)));
    }

    private static Date date(Instant instant) {
        return instant == null ? null : Date.from(WatchText.millis(instant));
    }

    private static Instant instant(Date date) {
        return date == null ? null : date.toInstant();
    }
}
