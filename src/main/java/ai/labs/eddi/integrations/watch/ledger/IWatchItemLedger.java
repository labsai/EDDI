/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The item ledger of the source watches: one row per item of a source, unique
 * on {@code (integrationId, sourceId, itemKey)}, with what became of it.
 * MongoDB and PostgreSQL twins, selected by {@code eddi.datastore.type}. No
 * user id is stored.
 * <p>
 * <b>States.</b> {@code BASELINE} and {@code FILTERED} are never delivered;
 * {@code PENDING -> CLAIMED -> DELIVERED}, or back to {@code PENDING} for a
 * retry, or {@code FAILED}.
 * <p>
 * <b>Deliveries.</b> {@link #claim} turns due rows into one delivery: they
 * share a {@code deliveryId} and a {@code claimToken}, and every later
 * operation on the claim moves them together. A row that has been attempted
 * keeps its {@code deliveryId} across {@link #reschedule} and
 * {@link #recoverExpired}, so the next claim re-claims exactly that group
 * (never mixed with fresh items) and a target can recognise the retry.
 * {@link #release} of a delivery that was never attempted forgets the id.
 * <p>
 * <b>Changes while claimed.</b> {@link #markChanged} on a claimed row keeps the
 * claim and remembers that the row must be delivered again: when the claim ends
 * with {@link #complete} or {@link #fail} the row goes back to {@code PENDING}
 * as a fresh delivery instead of {@code DELIVERED}/{@code FAILED}. The next
 * {@link #claim} clears the mark, because it hands out the new content.
 * <p>
 * All instants are kept to millisecond precision. Long text is cut and an
 * {@code itemKey} longer than {@link #MAX_ITEM_KEY} is replaced by its digest
 * ({@link #itemKey}); every method that takes a key applies the same rule.
 */
public interface IWatchItemLedger {

    int MAX_ITEM_KEY = 512;
    int MAX_TITLE = 1000;
    int MAX_URL = 2048;
    int MAX_SUMMARY = 1000;
    int MAX_LANGUAGE = 35;
    int MAX_CATEGORIES = 20;
    int MAX_CATEGORY = 200;
    int MAX_HASH = 128;
    int MAX_ERROR = 512;
    int MAX_PAGE = 200;

    /** {@code lastError} of a row whose claim ran out. */
    String CLAIM_EXPIRED = "claim_expired";
    /** {@code lastError} of a row dropped by the pending cap. */
    String BACKLOG_OVERFLOW = "backlog_overflow";

    /** {@code raw}, or {@code sha256:<hex>} when it is too long to index. */
    static String itemKey(String raw) {
        Objects.requireNonNull(raw, "itemKey");
        if (raw.length() <= MAX_ITEM_KEY) {
            return raw;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** How the item reached the ledger. */
    enum Change {
        NEW, CHANGED
    }

    /** Where an item is in its life. */
    enum State {
        BASELINE, FILTERED, PENDING, CLAIMED, DELIVERED, FAILED
    }

    /**
     * What is needed to deliver an item later. {@code publishedAt} and
     * {@code updatedAt} are the feed's own dates.
     */
    record Payload(String title, String url, String summary, Instant publishedAt, Instant updatedAt, List<String> categories, String language) {

        public Payload {
            title = WatchText.cap(title, MAX_TITLE);
            url = WatchText.cap(url, MAX_URL);
            summary = WatchText.cap(summary, MAX_SUMMARY);
            language = WatchText.cap(language, MAX_LANGUAGE);
            publishedAt = WatchText.millis(publishedAt);
            updatedAt = WatchText.millis(updatedAt);
            categories = categories == null
                    ? List.of()
                    : categories.stream().filter(Objects::nonNull).limit(MAX_CATEGORIES).map(c -> WatchText.cap(c, MAX_CATEGORY)).toList();
        }

        /** Only what an item that is never delivered keeps. */
        Payload stripped() {
            return new Payload(title, url, null, publishedAt, null, null, null);
        }
    }

    /**
     * One row.
     *
     * @param deliveryId
     *            the delivery the row is, or last was, part of
     * @param claimToken
     *            the current claim, or null
     * @param conversationId
     *            what the last delivery started, as are
     *            {@code groupConversationId}, {@code taskId} and {@code groupId}
     *            (the agent team that ran the discussion)
     * @param attempts
     *            attempts that ended without success
     * @param nextAttemptAt
     *            a pending row is not claimed before this instant
     * @param firstSeenAt
     *            immutable; the order of claims and pages
     * @param lastSeenAt
     *            when a read of the source last listed the item
     */
    record WatchItem(String integrationId, String sourceId, String itemKey, String contentHash, Change change, Payload payload, State state,
            String deliveryId, String claimToken, Instant claimDeadline, String conversationId, String groupConversationId, String taskId,
            String groupId, int attempts, Instant nextAttemptAt, String lastError, Instant firstSeenAt, Instant lastSeenAt) {

        public WatchItem {
            Objects.requireNonNull(integrationId, "integrationId");
            Objects.requireNonNull(sourceId, "sourceId");
            itemKey = IWatchItemLedger.itemKey(itemKey);
            Objects.requireNonNull(change, "change");
            Objects.requireNonNull(payload, "payload");
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(firstSeenAt, "firstSeenAt");
            Objects.requireNonNull(lastSeenAt, "lastSeenAt");
            contentHash = WatchText.cap(contentHash, MAX_HASH);
            lastError = WatchText.cap(lastError, MAX_ERROR);
            claimDeadline = WatchText.millis(claimDeadline);
            nextAttemptAt = WatchText.millis(nextAttemptAt);
            firstSeenAt = WatchText.millis(firstSeenAt);
            lastSeenAt = WatchText.millis(lastSeenAt);
        }

        /**
         * A newly seen item. {@code state} is {@code BASELINE}, {@code FILTERED} or
         * {@code PENDING}; the first two keep only title, url and publication date.
         */
        public static WatchItem seen(String integrationId, String sourceId, String itemKey, String contentHash, Payload payload, State state,
                                     Instant now) {
            if (state != State.BASELINE && state != State.FILTERED && state != State.PENDING) {
                throw new IllegalArgumentException("A new item cannot be " + state);
            }
            return new WatchItem(integrationId, sourceId, itemKey, contentHash, Change.NEW,
                    state == State.PENDING ? payload : payload.stripped(), state, null, null, null, null, null, null, null, 0,
                    state == State.PENDING ? now : null, null, now, now);
        }
    }

    /** One claimed delivery; {@code items} are oldest first. */
    record Delivery(String deliveryId, String claimToken, List<WatchItem> items) {
    }

    /** What a delivery started; any may be null. */
    record DeliveryResult(String conversationId, String groupConversationId, String taskId, String groupId) {

        /** A result that names no agent team: an agent turn or a filed task. */
        public DeliveryResult(String conversationId, String groupConversationId, String taskId) {
            this(conversationId, groupConversationId, taskId, null);
        }
    }

    /** The outcome of {@link #markChanged}. */
    enum MarkResult {
        /** The row has the new content and waits to be delivered. */
        UPDATED,
        /**
         * The row is claimed: the new content is recorded and it is delivered again
         * after the running delivery ends.
         */
        QUEUED_AFTER_DELIVERY,
        /** The stored hash is not the expected one; nothing changed. */
        STALE, NOT_FOUND,
        /** The row is claimed: it was left as it is, to be looked at again. */
        BUSY
    }

    /** A position in {@link #page}; opaque to clients. */
    record Cursor(Instant firstSeenAt, String sourceId, String itemKey) {

        public static Cursor after(WatchItem item) {
            return new Cursor(item.firstSeenAt(), item.sourceId(), item.itemKey());
        }

        public String encode() {
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString((firstSeenAt + "|" + sourceId + "|" + itemKey).getBytes(StandardCharsets.UTF_8));
        }

        /**
         * @throws IllegalArgumentException
         *             when {@code value} is not a cursor this ledger issued
         */
        public static Cursor decode(String value) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\\|", 3);
                if (parts.length != 3) {
                    throw new IllegalArgumentException("malformed cursor");
                }
                return new Cursor(Instant.parse(parts[0]), parts[1], parts[2]);
            } catch (IllegalArgumentException | DateTimeParseException e) {
                throw new IllegalArgumentException("malformed cursor", e);
            }
        }
    }

    /**
     * A filter over one integration's rows; {@code sourceId}, {@code state} and
     * {@code after} may be null. {@code limit} is clamped to 1..{@link #MAX_PAGE}.
     */
    record ItemQuery(String sourceId, State state, int limit, Cursor after) {

        public ItemQuery {
            limit = Math.max(1, Math.min(limit, MAX_PAGE));
        }
    }

    /** One page, newest first; {@code nextCursor} is null on the last. */
    record ItemPage(List<WatchItem> items, String nextCursor) {

        /** From up to {@code limit + 1} rows read in order. */
        static ItemPage of(List<WatchItem> readAhead, int limit) {
            if (readAhead.size() <= limit) {
                return new ItemPage(List.copyOf(readAhead), null);
            }
            List<WatchItem> page = List.copyOf(readAhead.subList(0, limit));
            return new ItemPage(page, Cursor.after(page.get(limit - 1)).encode());
        }
    }

    /**
     * Writes the items that have no row yet.
     *
     * @return the items written, in the order given; a key that exists (or occurs
     *         twice in {@code items}) is left as it is
     */
    List<WatchItem> insertIfAbsent(List<WatchItem> items);

    /** The known items among {@code itemKeys}, keyed by the requested key. */
    Map<String, WatchItem> findKnown(String integrationId, String sourceId, Collection<String> itemKeys);

    /**
     * Records new content, only if the stored hash is still {@code expectedHash}. A
     * pending row keeps its delivery and attempts; a {@code BASELINE},
     * {@code FILTERED}, {@code DELIVERED} or {@code FAILED} row becomes
     * {@code PENDING} and due at {@code now}; a claimed row keeps its claim (see
     * the class comment). The row's {@link Change} becomes {@code CHANGED} once it
     * was not (and is no longer about to be) delivered as new.
     */
    MarkResult markChanged(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash, Payload payload, Instant now);

    /**
     * Records new content without queueing anything, only if the stored hash is
     * still {@code expectedHash}: for a change that must not be delivered. State,
     * delivery and attempts stay; a {@code BASELINE} or {@code FILTERED} row keeps
     * only what such a row may keep.
     *
     * @return {@code UPDATED}, {@code STALE} or {@code NOT_FOUND}
     */
    MarkResult acceptChange(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash, Payload payload,
                            Instant now);

    /**
     * {@link #acceptChange} for content the watch's filter refuses: a pending row
     * leaves the queue as {@code FILTERED}, so that the refused content is never
     * delivered. A claimed row is not touched, hash included: its delivery goes on
     * with the content it was claimed with, and the next read finds the change
     * again.
     *
     * @return {@code UPDATED}, {@code BUSY}, {@code STALE} or {@code NOT_FOUND}
     */
    MarkResult excludeChange(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash, Payload payload,
                             Instant now);

    /**
     * Moves {@code lastSeenAt} of the known keys forward to {@code seenAt} (never
     * back). Use the same instant the source's {@code lastListedAt} gets, or a
     * later one.
     *
     * @return the rows found
     */
    long touch(String integrationId, String sourceId, Collection<String> itemKeys, Instant seenAt);

    /**
     * Claims one delivery. When the oldest due pending row belongs to an earlier
     * delivery, that whole group (however large) is claimed again under its id;
     * otherwise up to {@code maxItems} due rows without one, oldest first. Two
     * callers never share a row; a caller that loses the race for an integration
     * may get nothing.
     */
    Optional<Delivery> claim(String integrationId, int maxItems, Instant now, Instant claimDeadline);

    /**
     * Ends a claim successfully. Like the next three methods it affects only rows
     * the token still holds, so a claim that was recovered changes nothing.
     *
     * @return the rows affected
     */
    int complete(String integrationId, String claimToken, DeliveryResult result, Instant now);

    /**
     * {@link #complete} for one item of a claim; the rest of the claim is
     * untouched.
     *
     * @return the rows affected
     */
    int completeItem(String integrationId, String claimToken, String sourceId, String itemKey, DeliveryResult result, Instant now);

    /**
     * Gives a claim back without counting an attempt (the target is paused):
     * pending again from {@code nextAttemptAt}.
     */
    int release(String integrationId, String claimToken, Instant nextAttemptAt, String reason);

    /** A failed attempt that is retried from {@code nextAttemptAt}. */
    int reschedule(String integrationId, String claimToken, Instant nextAttemptAt, String lastError);

    /** A failed attempt that is final. */
    int fail(String integrationId, String claimToken, String lastError, Instant now);

    /**
     * {@link #fail} for one item of a claim; the rest of the claim is untouched.
     *
     * @return the rows affected
     */
    int failItem(String integrationId, String claimToken, String sourceId, String itemKey, String lastError, Instant now);

    /**
     * Frees claims whose deadline is at or before {@code now}. Each counts an
     * attempt; a row that reaches {@code maxAttempts} fails, the others are pending
     * again from {@code nextAttemptAt} and keep their {@code deliveryId}.
     *
     * @return the rows freed
     */
    int recoverExpired(String integrationId, Instant now, Instant nextAttemptAt, int maxAttempts);

    /**
     * Makes one item pending again as a fresh delivery, due at {@code due},
     * whatever its state — except claimed, which is refused.
     */
    boolean redeliver(String integrationId, String sourceId, String itemKey, Instant due);

    /**
     * Takes every pending row of one source out of the queue, because the source
     * has a new address: the row becomes {@code BASELINE} with the reduced content
     * such a row keeps, and leaves its delivery. Claimed rows are being delivered
     * and are left; one that becomes pending again later stays queued.
     *
     * @return the rows taken out
     */
    int dropPending(String integrationId, String sourceId);

    long countPending(String integrationId);

    /** Pending rows of every integration (the gauge). */
    long countPending();

    /**
     * Fails the oldest pending rows beyond {@code cap} ({@link #BACKLOG_OVERFLOW}).
     * Claimed rows are neither counted nor touched.
     *
     * @return the rows failed
     */
    int failOverflow(String integrationId, int cap);

    /** Rows of one integration, newest first by {@code firstSeenAt}. */
    ItemPage page(String integrationId, ItemQuery query);

    /**
     * Retention. A row of a source in {@code lastListedBySource} goes only when its
     * {@code lastSeenAt} is before {@code cutoff} <em>and</em> before that source's
     * last successful full read, so an item still listed behind a run of
     * {@code 304}s stays; a source mapped to null was never listed and keeps its
     * rows. A source absent from the map is no longer configured and expires by
     * {@code cutoff} alone — so pass every configured source. Claimed rows stay.
     *
     * @return the rows removed
     */
    long deleteExpired(String integrationId, Instant cutoff, Map<String, Instant> lastListedBySource);

    /** Removes every row of the integration (it was deleted). */
    void delete(String integrationId);
}
