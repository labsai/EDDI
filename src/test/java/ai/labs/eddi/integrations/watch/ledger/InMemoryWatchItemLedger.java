/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/** {@link IWatchItemLedger} in memory, for tests. */
public class InMemoryWatchItemLedger implements IWatchItemLedger {

    private record Key(String integrationId, String sourceId, String itemKey) {
    }

    /** Byte-wise, as both databases compare keys. */
    private static final Comparator<String> BYTES = (a, b) -> Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8),
            b.getBytes(StandardCharsets.UTF_8));
    private static final Comparator<WatchItem> OLDEST = Comparator.comparing(WatchItem::firstSeenAt)
            .thenComparing(WatchItem::sourceId, BYTES).thenComparing(WatchItem::itemKey, BYTES);

    private final Map<Key, WatchItem> rows = new LinkedHashMap<>();
    /** Claimed rows that changed and are delivered again. */
    private final Set<Key> requeue = new HashSet<>();

    public synchronized void clear() {
        rows.clear();
        requeue.clear();
    }

    private static Key key(WatchItem item) {
        return new Key(item.integrationId(), item.sourceId(), item.itemKey());
    }

    private static Key key(String integrationId, String sourceId, String itemKey) {
        return new Key(integrationId, sourceId, IWatchItemLedger.itemKey(itemKey));
    }

    private static Instant millis(Instant instant) {
        return WatchText.millis(instant);
    }

    private static WatchItem with(WatchItem r, State state, Change change, String deliveryId, String claimToken, Instant deadline,
                                  int attempts, Instant next, String error) {
        return new WatchItem(r.integrationId(), r.sourceId(), r.itemKey(), r.contentHash(), change, r.payload(), state, deliveryId, claimToken,
                deadline, r.conversationId(), r.groupConversationId(), r.taskId(), r.groupId(), attempts, next, error, r.firstSeenAt(),
                r.lastSeenAt());
    }

    private static WatchItem fresh(WatchItem r, Change change, Instant now) {
        return with(r, State.PENDING, change, null, null, null, 0, now, null);
    }

    private static WatchItem seen(WatchItem r, Instant at) {
        return new WatchItem(r.integrationId(), r.sourceId(), r.itemKey(), r.contentHash(), r.change(), r.payload(), r.state(), r.deliveryId(),
                r.claimToken(), r.claimDeadline(), r.conversationId(), r.groupConversationId(), r.taskId(), r.groupId(), r.attempts(),
                r.nextAttemptAt(),
                r.lastError(), r.firstSeenAt(), at.isAfter(r.lastSeenAt()) ? at : r.lastSeenAt());
    }

    private List<WatchItem> select(Predicate<WatchItem> filter, Comparator<WatchItem> order) {
        return rows.values().stream().filter(filter).sorted(order).toList();
    }

    private int change(Predicate<WatchItem> filter, UnaryOperator<WatchItem> update) {
        List<WatchItem> matching = select(filter, OLDEST);
        matching.forEach(item -> rows.put(key(item), update.apply(item)));
        return matching.size();
    }

    private static Predicate<WatchItem> held(String integrationId, String claimToken) {
        return r -> r.integrationId().equals(integrationId) && r.state() == State.CLAIMED && Objects.equals(r.claimToken(), claimToken);
    }

    private static Predicate<WatchItem> pendingOf(String integrationId) {
        return r -> r.integrationId().equals(integrationId) && r.state() == State.PENDING;
    }

    @Override
    public synchronized List<WatchItem> insertIfAbsent(List<WatchItem> items) {
        return items.stream().filter(item -> rows.putIfAbsent(key(item), item) == null).toList();
    }

    @Override
    public synchronized Map<String, WatchItem> findKnown(String integrationId, String sourceId, Collection<String> itemKeys) {
        Map<String, WatchItem> found = new LinkedHashMap<>();
        for (String requested : itemKeys) {
            WatchItem item = rows.get(key(integrationId, sourceId, requested));
            if (item != null) {
                found.put(requested, item);
            }
        }
        return found;
    }

    @Override
    public synchronized MarkResult markChanged(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash,
                                               Payload payload, Instant now) {
        Key key = key(integrationId, sourceId, itemKey);
        WatchItem r = rows.get(key);
        if (r == null) {
            return MarkResult.NOT_FOUND;
        }
        if (!Objects.equals(r.contentHash(), expectedHash)) {
            return MarkResult.STALE;
        }
        WatchItem changed = seen(new WatchItem(r.integrationId(), r.sourceId(), r.itemKey(), newHash, r.change(), payload, r.state(),
                r.deliveryId(), r.claimToken(), r.claimDeadline(), r.conversationId(), r.groupConversationId(), r.taskId(), r.groupId(), r.attempts(),
                r.nextAttemptAt(), r.lastError(), r.firstSeenAt(), r.lastSeenAt()), millis(now));
        switch (r.state()) {
            case CLAIMED -> {
                requeue.add(key);
                rows.put(key, changed);
                return MarkResult.QUEUED_AFTER_DELIVERY;
            }
            case PENDING -> rows.put(key, changed);
            case FAILED -> rows.put(key, fresh(changed, r.change(), now));
            default -> rows.put(key, fresh(changed, Change.CHANGED, now));
        }
        return MarkResult.UPDATED;
    }

    @Override
    public synchronized MarkResult acceptChange(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash,
                                                Payload payload, Instant now) {
        Key key = key(integrationId, sourceId, itemKey);
        WatchItem r = rows.get(key);
        if (r == null) {
            return MarkResult.NOT_FOUND;
        }
        if (!Objects.equals(r.contentHash(), expectedHash)) {
            return MarkResult.STALE;
        }
        Payload kept = r.state() == State.BASELINE || r.state() == State.FILTERED ? payload.stripped() : payload;
        rows.put(key, seen(new WatchItem(r.integrationId(), r.sourceId(), r.itemKey(), newHash, r.change(), kept, r.state(), r.deliveryId(),
                r.claimToken(), r.claimDeadline(), r.conversationId(), r.groupConversationId(), r.taskId(), r.groupId(), r.attempts(),
                r.nextAttemptAt(),
                r.lastError(), r.firstSeenAt(), r.lastSeenAt()), millis(now)));
        return MarkResult.UPDATED;
    }

    @Override
    public synchronized MarkResult excludeChange(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash,
                                                 Payload payload, Instant now) {
        Key key = key(integrationId, sourceId, itemKey);
        WatchItem r = rows.get(key);
        if (r != null && Objects.equals(r.contentHash(), expectedHash)) {
            if (r.state() == State.CLAIMED) {
                return MarkResult.BUSY;
            }
            if (r.state() == State.PENDING) {
                rows.put(key, seen(new WatchItem(r.integrationId(), r.sourceId(), r.itemKey(), newHash, r.change(), payload.stripped(),
                        State.FILTERED, null, null, null, r.conversationId(), r.groupConversationId(), r.taskId(), r.groupId(), r.attempts(), null,
                        null,
                        r.firstSeenAt(), r.lastSeenAt()), millis(now)));
                return MarkResult.UPDATED;
            }
        }
        return acceptChange(integrationId, sourceId, itemKey, expectedHash, newHash, payload, now);
    }

    @Override
    public synchronized int dropPending(String integrationId, String sourceId) {
        return change(pendingOf(integrationId).and(r -> r.sourceId().equals(sourceId)),
                r -> new WatchItem(r.integrationId(), r.sourceId(), r.itemKey(), r.contentHash(), r.change(), r.payload().stripped(),
                        State.BASELINE, null, null, null, r.conversationId(), r.groupConversationId(), r.taskId(), r.groupId(), r.attempts(),
                        null, null, r.firstSeenAt(), r.lastSeenAt()));
    }

    @Override
    public synchronized long touch(String integrationId, String sourceId, Collection<String> itemKeys, Instant seenAt) {
        long found = 0;
        for (Key key : itemKeys.stream().map(k -> key(integrationId, sourceId, k)).distinct().toList()) {
            if (rows.computeIfPresent(key, (k, item) -> seen(item, millis(seenAt))) != null) {
                found++;
            }
        }
        return found;
    }

    @Override
    public synchronized Optional<Delivery> claim(String integrationId, int maxItems, Instant now, Instant claimDeadline) {
        Predicate<WatchItem> due = pendingOf(integrationId).and(r -> !r.nextAttemptAt().isAfter(millis(now)));
        List<WatchItem> candidates = select(due, OLDEST);
        if (maxItems <= 0 || candidates.isEmpty()) {
            return Optional.empty();
        }
        String retried = candidates.get(0).deliveryId();
        List<WatchItem> chosen = retried != null
                ? select(pendingOf(integrationId).and(r -> retried.equals(r.deliveryId())), OLDEST)
                : candidates.stream().filter(r -> r.deliveryId() == null).limit(maxItems).toList();
        String deliveryId = retried != null ? retried : UUID.randomUUID().toString();
        String token = UUID.randomUUID().toString();
        List<WatchItem> claimed = new ArrayList<>();
        for (WatchItem r : chosen) {
            WatchItem row = with(r, State.CLAIMED, r.change(), deliveryId, token, claimDeadline, r.attempts(), r.nextAttemptAt(), r.lastError());
            rows.put(key(r), row);
            requeue.remove(key(r));
            claimed.add(row);
        }
        return Optional.of(new Delivery(deliveryId, token, claimed));
    }

    @Override
    public synchronized int complete(String integrationId, String claimToken, DeliveryResult result, Instant now) {
        return completeHeld(held(integrationId, claimToken), result, now);
    }

    @Override
    public synchronized int completeItem(String integrationId, String claimToken, String sourceId, String itemKey, DeliveryResult result,
                                         Instant now) {
        return completeHeld(
                held(integrationId, claimToken).and(r -> r.sourceId().equals(sourceId) && r.itemKey().equals(IWatchItemLedger.itemKey(itemKey))),
                result, now);
    }

    private int completeHeld(Predicate<WatchItem> held, DeliveryResult result, Instant now) {
        return change(held, r -> {
            WatchItem withResult = new WatchItem(r.integrationId(), r.sourceId(), r.itemKey(), r.contentHash(), r.change(), r.payload(),
                    r.state(), r.deliveryId(), r.claimToken(), r.claimDeadline(), result.conversationId(), result.groupConversationId(),
                    result.taskId(), result.groupId(), r.attempts(), r.nextAttemptAt(), r.lastError(), r.firstSeenAt(), r.lastSeenAt());
            return requeue.remove(key(r))
                    ? fresh(withResult, Change.CHANGED, now)
                    : with(withResult, State.DELIVERED, r.change(), r.deliveryId(), null, null, r.attempts(), r.nextAttemptAt(), null);
        });
    }

    private WatchItem backToPending(WatchItem r, String deliveryId, int attempts, Instant next, String error) {
        requeue.remove(key(r));
        return with(r, State.PENDING, r.change(), deliveryId, null, null, attempts, next, error);
    }

    @Override
    public synchronized int release(String integrationId, String claimToken, Instant nextAttemptAt, String reason) {
        return change(held(integrationId, claimToken),
                r -> backToPending(r, r.attempts() > 0 ? r.deliveryId() : null, r.attempts(), nextAttemptAt, reason));
    }

    @Override
    public synchronized int reschedule(String integrationId, String claimToken, Instant nextAttemptAt, String lastError) {
        return change(held(integrationId, claimToken),
                r -> backToPending(r, r.deliveryId(), r.attempts() + 1, nextAttemptAt, lastError));
    }

    private WatchItem failed(WatchItem r, String error, Instant now) {
        return requeue.remove(key(r))
                ? fresh(r, r.change(), now)
                : with(r, State.FAILED, r.change(), r.deliveryId(), null, null, r.attempts() + 1, r.nextAttemptAt(), error);
    }

    @Override
    public synchronized int fail(String integrationId, String claimToken, String lastError, Instant now) {
        return change(held(integrationId, claimToken), r -> failed(r, lastError, now));
    }

    @Override
    public synchronized int failItem(String integrationId, String claimToken, String sourceId, String itemKey, String lastError, Instant now) {
        return change(
                held(integrationId, claimToken).and(r -> r.sourceId().equals(sourceId) && r.itemKey().equals(IWatchItemLedger.itemKey(itemKey))),
                r -> failed(r, lastError, now));
    }

    @Override
    public synchronized int recoverExpired(String integrationId, Instant now, Instant nextAttemptAt, int maxAttempts) {
        return change(r -> r.integrationId().equals(integrationId) && r.state() == State.CLAIMED && !r.claimDeadline().isAfter(millis(now)),
                r -> r.attempts() + 1 >= maxAttempts
                        ? failed(r, CLAIM_EXPIRED, now)
                        : backToPending(r, r.deliveryId(), r.attempts() + 1, nextAttemptAt, CLAIM_EXPIRED));
    }

    @Override
    public synchronized boolean redeliver(String integrationId, String sourceId, String itemKey, Instant now) {
        Key key = key(integrationId, sourceId, itemKey);
        WatchItem r = rows.get(key);
        if (r == null || r.state() == State.CLAIMED) {
            return false;
        }
        rows.put(key, fresh(r, r.change(), now));
        return true;
    }

    @Override
    public synchronized long countPending(String integrationId) {
        return rows.values().stream().filter(pendingOf(integrationId)).count();
    }

    @Override
    public synchronized long countPending() {
        return rows.values().stream().filter(r -> r.state() == State.PENDING).count();
    }

    @Override
    public synchronized int failOverflow(String integrationId, int cap) {
        List<WatchItem> beyond = select(pendingOf(integrationId), OLDEST.reversed()).stream().skip(Math.max(0, cap)).toList();
        beyond.forEach(r -> rows.put(key(r), with(r, State.FAILED, r.change(), r.deliveryId(), null, null, r.attempts(), r.nextAttemptAt(),
                BACKLOG_OVERFLOW)));
        return beyond.size();
    }

    @Override
    public synchronized ItemPage page(String integrationId, ItemQuery query) {
        Cursor after = query.after();
        List<WatchItem> matching = select(r -> r.integrationId().equals(integrationId)
                && (query.sourceId() == null || r.sourceId().equals(query.sourceId()))
                && (query.state() == null || r.state() == query.state()), OLDEST.reversed());
        if (after != null) {
            matching = matching.stream().filter(r -> {
                int order = r.firstSeenAt().compareTo(after.firstSeenAt());
                if (order == 0) {
                    order = BYTES.compare(r.sourceId(), after.sourceId());
                }
                if (order == 0) {
                    order = BYTES.compare(r.itemKey(), after.itemKey());
                }
                return order < 0;
            }).toList();
        }
        return ItemPage.of(matching.stream().limit(query.limit() + 1L).toList(), query.limit());
    }

    @Override
    public synchronized long deleteExpired(String integrationId, Instant cutoff, Map<String, Instant> lastListedBySource) {
        Instant limit = millis(cutoff);
        List<Key> expired = rows.values().stream().filter(r -> {
            if (!r.integrationId().equals(integrationId) || r.state() == State.CLAIMED || !r.lastSeenAt().isBefore(limit)) {
                return false;
            }
            if (!lastListedBySource.containsKey(r.sourceId())) {
                return true;
            }
            Instant listed = millis(lastListedBySource.get(r.sourceId()));
            return listed != null && r.lastSeenAt().isBefore(listed);
        }).map(InMemoryWatchItemLedger::key).toList();
        expired.forEach(rows::remove);
        return expired.size();
    }

    @Override
    public synchronized void delete(String integrationId) {
        rows.keySet().removeIf(key -> key.integrationId().equals(integrationId));
        requeue.removeIf(key -> key.integrationId().equals(integrationId));
    }
}
