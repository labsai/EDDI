/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import com.mongodb.client.model.Projections;
import java.util.HashSet;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.InsertManyOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * MongoDB implementation of {@link IEmailMessageLedger}.
 * <p>
 * Two unique indexes carry the exactly-once rules — {@code idempotencyKey}, and
 * {@code (integrationId, direction, messageId)} — so {@link #insertIfAbsent} is
 * a plain insert that loses on a duplicate key. A claim is one
 * {@code findOneAndUpdate} per row whose filter requires the row to be pending
 * and due: the first sweeper's update moves {@code nextAttemptAt} past
 * {@code now}, so the second one's filter no longer matches. A TTL index on
 * {@code expiresAt} backs up the explicit retention sweep.
 * <p>
 * Reply recipients live in {@value #RECIPIENTS_COLLECTION}, one document per
 * {@code (row, address)} (that pair is its {@code _id}), with the same TTL.
 *
 * The indexes that arrived after ledgers already held rows
 * ({@link #LATE_INDEXES}) are built off the constructor, on a virtual thread,
 * like the PostgreSQL ledger's late indexes: the ledger is usable at once, and
 * a slow or failing build never delays or prevents its initialisation. Until
 * such an index exists the query it serves scans the integration's rows; the
 * results are the same.
 */
@ApplicationScoped
@DefaultBean
public class MongoEmailMessageLedger implements IEmailMessageLedger {

    static final String COLLECTION = "email_message_ledger";

    private static final int DUPLICATE_KEY_ERROR_CODE = 11000;

    static final String F_ID = "_id";
    static final String F_INTEGRATION = "integrationId";
    static final String F_KIND = "kind";
    static final String F_DIRECTION = "direction";
    static final String F_MESSAGE_ID = "messageId";
    static final String F_CONVERSATION = "conversationId";
    static final String F_SOURCE = "sourceRef";
    static final String F_IDEMPOTENCY = "idempotencyKey";
    static final String F_RECIPIENT = "recipient";
    static final String F_STATE = "state";
    static final String F_ATTEMPTS = "attempts";
    static final String F_NEXT = "nextAttemptAt";
    static final String F_CLAIM = "claimToken";
    static final String F_PROVIDER = "providerId";
    static final String F_ERROR = "lastError";
    static final String F_CREATED = "createdAt";
    static final String F_UPDATED = "updatedAt";
    static final String F_EXPIRES = "expiresAt";
    static final String F_THREAD = "threadKey";
    static final String F_APPROVAL = "approvalState";
    static final String F_CONTENT_HASH = "contentHash";
    /** OUT rows: whether the message left S/MIME-signed; absent when not known. */
    static final String F_SIGNED = "signed";
    /** Inbound rows held for review: the authentication verdict when held. */
    static final String F_AUTH_VERDICT = "authVerdict";
    /** Inbound rows held for review: where the review stands. */
    static final String F_REVIEW = "review";
    /** Inbound rows held for review: when they were held. */
    static final String F_HELD_AT = "heldAt";
    /** SENDOUT rows: the authenticated sender who asked for the send. */
    static final String F_REQUESTER = "requester";

    /** Inbound rows: when the mail's turn was last submitted. */
    static final String F_SUBMITTED = "submittedAt";
    /** Inbound rows keyed otherwise: the Message-ID the mail names. */
    static final String F_CLAIMED_ID = "claimedMessageId";
    /** Inbound rows: what the mail log says besides the outcome. */
    static final String F_NOTICE = "notice";

    private static final Logger LOGGER = Logger.getLogger(MongoEmailMessageLedger.class);

    /** Delays before the retries of a late index build that failed. */
    static final long[] RETRY_DELAYS_MILLIS = {30_000L, 120_000L, 600_000L};

    /**
     * Indexes added after ledgers already held rows, built in the background (see
     * the class comment): the per-thread reply cap, the mail log and the held-mail
     * queue.
     */
    static final List<LateIndex> LATE_INDEXES = List.of(
            new LateIndex(Indexes.compoundIndex(Indexes.ascending(F_INTEGRATION), Indexes.ascending(F_THREAD), Indexes.ascending(F_KIND),
                    Indexes.ascending(F_CREATED)), "idx_email_ledger_thread"),
            new LateIndex(Indexes.compoundIndex(Indexes.ascending(F_INTEGRATION), Indexes.descending(F_CREATED), Indexes.descending(F_ID)),
                    "idx_email_ledger_integration_created"),
            new LateIndex(Indexes.compoundIndex(Indexes.ascending(F_APPROVAL), Indexes.ascending(F_NEXT)), "idx_email_ledger_approval", true),
            // Held mail (v3 phase C3): the held queue and the daily caps, by hold time
            new LateIndex(Indexes.compoundIndex(Indexes.ascending(F_INTEGRATION), Indexes.ascending(F_STATE), Indexes.ascending(F_CREATED)),
                    "idx_email_ledger_held"),
            new LateIndex(Indexes.compoundIndex(Indexes.ascending(F_INTEGRATION), Indexes.ascending(F_HELD_AT)), "idx_email_ledger_held_at", true),
            // Send-out (v3 phase C6): rows found by their requester for export and erasure
            new LateIndex(Indexes.ascending(F_REQUESTER), "idx_email_ledger_requester", true),
            // The integration-wide daily turn limit
            new LateIndex(Indexes.compoundIndex(Indexes.ascending(F_INTEGRATION), Indexes.ascending(F_SUBMITTED)), "idx_email_ledger_submitted"),
            // Rows found by the Message-ID their mail names
            new LateIndex(Indexes.ascending(F_CLAIMED_ID, F_INTEGRATION), "idx_email_ledger_claimed_id"));

    /**
     * @param sparse
     *            whether the index skips rows without the field (the approval
     *            index: most rows never carry an approval hold)
     */
    record LateIndex(Bson keys, String name, boolean sparse) {
        LateIndex(Bson keys, String name) {
            this(keys, name, false);
        }
    }

    /** Waits between retries; a test swaps it to retry at once. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    static final String RECIPIENTS_COLLECTION = "email_reply_recipients";
    static final String R_ROW = "rowId";
    static final String R_ADDRESS = "address";
    static final String R_ROLE = "role";
    static final String R_POSITION = "position";
    /** A report nothing proves says that this address failed: its status code. */
    static final String R_PENDING = "pendingBounce";

    private final MongoCollection<Document> rows;
    private final MongoCollection<Document> recipients;

    @Inject
    public MongoEmailMessageLedger(MongoDatabase database) {
        this(database, task -> Thread.ofVirtual().name("mongo-email-ledger-index-build").start(task));
    }

    /**
     * @param indexBuildLauncher
     *            where the late index build runs: a virtual thread in production; a
     *            test passes one that never runs it, or one that runs it inline.
     */
    MongoEmailMessageLedger(MongoDatabase database, Consumer<Runnable> indexBuildLauncher) {
        this.rows = database.getCollection(COLLECTION);
        rows.createIndex(Indexes.ascending(F_IDEMPOTENCY), new IndexOptions().name("idx_email_ledger_idempotency").unique(true));
        rows.createIndex(Indexes.compoundIndex(Indexes.ascending(F_INTEGRATION), Indexes.ascending(F_DIRECTION), Indexes.ascending(F_MESSAGE_ID)),
                new IndexOptions().name("idx_email_ledger_message").unique(true));
        rows.createIndex(Indexes.compoundIndex(Indexes.ascending(F_STATE), Indexes.ascending(F_NEXT)),
                new IndexOptions().name("idx_email_ledger_due"));
        rows.createIndex(Indexes.ascending(F_RECIPIENT), new IndexOptions().name("idx_email_ledger_recipient"));
        rows.createIndex(Indexes.compoundIndex(Indexes.ascending(F_RECIPIENT), Indexes.ascending(F_KIND), Indexes.ascending(F_CREATED)),
                new IndexOptions().name("idx_email_ledger_rate"));
        rows.createIndex(Indexes.ascending(F_MESSAGE_ID), new IndexOptions().name("idx_email_ledger_message_id"));
        rows.createIndex(Indexes.compoundIndex(Indexes.ascending(F_INTEGRATION), Indexes.ascending(F_RECIPIENT), Indexes.ascending(F_KIND),
                Indexes.ascending(F_CREATED)), new IndexOptions().name("idx_email_ledger_inbound_sender"));
        rows.createIndex(Indexes.compoundIndex(Indexes.ascending(F_CONVERSATION), Indexes.ascending(F_KIND), Indexes.ascending(F_CREATED)),
                new IndexOptions().name("idx_email_ledger_conversation"));
        rows.createIndex(Indexes.ascending(F_EXPIRES), new IndexOptions().name("idx_email_ledger_ttl").expireAfter(0L, TimeUnit.SECONDS));
        this.recipients = database.getCollection(RECIPIENTS_COLLECTION);
        recipients.createIndex(Indexes.ascending(R_ROW), new IndexOptions().name("idx_email_reply_recipients_row"));
        recipients.createIndex(Indexes.compoundIndex(Indexes.ascending(F_CONVERSATION), Indexes.ascending(R_ADDRESS)),
                new IndexOptions().name("idx_email_reply_recipients_conversation"));
        recipients.createIndex(Indexes.ascending(R_ADDRESS), new IndexOptions().name("idx_email_reply_recipients_address"));
        recipients.createIndex(Indexes.ascending(F_EXPIRES),
                new IndexOptions().name("idx_email_reply_recipients_ttl").expireAfter(0L, TimeUnit.SECONDS));
        MongoCollection<Document> collection = rows;
        try {
            indexBuildLauncher.accept(() -> buildLateIndexesWithRetries(collection, Thread::sleep));
        } catch (RuntimeException e) {
            // The ledger works without them; the next restart tries again.
            LOGGER.warnf(
                    "Could not start the email ledger's late index build (%s); thread reply caps and the mail log scan an integration's rows until it runs",
                    e.toString());
        }
    }

    /** Builds every {@link #LATE_INDEXES} entry once, without the retries. */
    static void buildLateIndexes(MongoCollection<Document> rows) {
        for (LateIndex index : LATE_INDEXES) {
            rows.createIndex(index.keys(), new IndexOptions().name(index.name()).sparse(index.sparse()));
        }
    }

    /**
     * Builds every {@link #LATE_INDEXES} entry, retrying with back-off; logs and
     * gives up after the last retry (the next restart tries again). Never throws.
     */
    static void buildLateIndexesWithRetries(MongoCollection<Document> rows, Sleeper sleeper) {
        for (int attempt = 0;; attempt++) {
            try {
                buildLateIndexes(rows);
                return;
            } catch (RuntimeException e) {
                if (attempt >= RETRY_DELAYS_MILLIS.length) {
                    LOGGER.warnf("Could not build the email ledger indexes %s (%s). Thread reply caps and the mail log scan an integration's rows "
                            + "until then; the next restart retries.", LATE_INDEXES.stream().map(LateIndex::name).toList(), e.getMessage());
                    return;
                }
                LOGGER.infof("Email ledger index build failed (%s); retrying in %d s", e.getMessage(), RETRY_DELAYS_MILLIS[attempt] / 1000);
                try {
                    sleeper.sleep(RETRY_DELAYS_MILLIS[attempt]);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    @Override
    public boolean insertIfAbsent(LedgerEntry entry) {
        try {
            rows.insertOne(toDocument(entry));
            return true;
        } catch (MongoWriteException e) {
            if (e.getError().getCode() == DUPLICATE_KEY_ERROR_CODE) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public Optional<LedgerEntry> findById(String id) {
        return Optional.ofNullable(rows.find(Filters.eq(F_ID, id)).first()).map(MongoEmailMessageLedger::toEntry);
    }

    @Override
    public Optional<LedgerEntry> findByIdempotencyKey(String idempotencyKey) {
        return Optional.ofNullable(rows.find(Filters.eq(F_IDEMPOTENCY, idempotencyKey)).first()).map(MongoEmailMessageLedger::toEntry);
    }

    @Override
    public List<LedgerEntry> claimDue(Kind kind, Instant now, Instant leaseUntil, int limit) {
        List<LedgerEntry> claimed = new ArrayList<>();
        Bson due = Filters.and(Filters.eq(F_STATE, State.PENDING.name()), Filters.eq(F_KIND, kind.name()), Filters.lte(F_NEXT, Date.from(now)));
        var options = new FindOneAndUpdateOptions().sort(Sorts.ascending(F_NEXT)).returnDocument(ReturnDocument.AFTER);
        for (int i = 0; i < limit; i++) {
            Bson claim = Updates.combine(Updates.set(F_CLAIM, UUID.randomUUID().toString()), Updates.set(F_NEXT, Date.from(leaseUntil)),
                    Updates.inc(F_ATTEMPTS, 1), Updates.set(F_UPDATED, Date.from(now)));
            Document document = rows.findOneAndUpdate(due, claim, options);
            if (document == null) {
                break;
            }
            claimed.add(toEntry(document));
        }
        return claimed;
    }

    @Override
    public boolean complete(String id, String claimToken, State terminal, String providerId, String lastError, Instant now) {
        return complete(id, claimToken, terminal, providerId, lastError, null, now);
    }

    @Override
    public boolean complete(String id, String claimToken, State terminal, String providerId, String lastError, Boolean signed, Instant now) {
        if (!terminal.isTerminal()) {
            throw new IllegalArgumentException("complete() needs a terminal state, not " + terminal);
        }
        List<Bson> updates = new ArrayList<>(List.of(Updates.set(F_STATE, terminal.name()),
                Updates.set(F_PROVIDER, IEmailMessageLedger.cap(providerId, MAX_PROVIDER_ID)),
                Updates.set(F_ERROR, IEmailMessageLedger.cap(lastError, MAX_LAST_ERROR)), Updates.set(F_CLAIM, null),
                Updates.set(F_UPDATED, Date.from(now))));
        if (signed != null) {
            updates.add(Updates.set(F_SIGNED, signed));
        }
        var result = rows.updateOne(claimed(id, claimToken), Updates.combine(updates));
        return result.getModifiedCount() == 1;
    }

    @Override
    public boolean beginSend(String id, String claimToken, Instant leaseUntil, String note, Instant now) {
        var result = rows.updateOne(claimed(id, claimToken), Updates.combine(Updates.set(F_NEXT, Date.from(leaseUntil)),
                Updates.set(F_ERROR, IEmailMessageLedger.cap(note, MAX_LAST_ERROR)), Updates.set(F_UPDATED, Date.from(now))));
        return result.getMatchedCount() == 1;
    }

    @Override
    public boolean hold(String id, String claimToken, Instant nextAttemptAt, String reason, Instant now) {
        var result = rows.updateOne(claimed(id, claimToken), Updates.combine(Updates.set(F_NEXT, Date.from(nextAttemptAt)),
                Updates.set(F_ERROR, IEmailMessageLedger.cap(reason, MAX_LAST_ERROR)), Updates.set(F_CLAIM, null), Updates.inc(F_ATTEMPTS, -1),
                Updates.set(F_UPDATED, Date.from(now))));
        return result.getModifiedCount() == 1;
    }

    @Override
    public boolean reschedule(String id, String claimToken, Instant nextAttemptAt, String lastError, Instant now) {
        var result = rows.updateOne(claimed(id, claimToken), Updates.combine(Updates.set(F_NEXT, Date.from(nextAttemptAt)),
                Updates.set(F_ERROR, IEmailMessageLedger.cap(lastError, MAX_LAST_ERROR)), Updates.set(F_CLAIM, null),
                Updates.set(F_UPDATED, Date.from(now))));
        return result.getModifiedCount() == 1;
    }

    private static Bson claimed(String id, String claimToken) {
        return Filters.and(Filters.eq(F_ID, id), Filters.eq(F_STATE, State.PENDING.name()), Filters.eq(F_CLAIM, claimToken));
    }

    @Override
    public long countCreatedSince(String recipient, Kind kind, Instant since) {
        return rows.countDocuments(Filters.and(Filters.eq(F_RECIPIENT, recipient), Filters.eq(F_KIND, kind.name()),
                Filters.gte(F_CREATED, Date.from(since)), Filters.ne(F_STATE, State.SUPPRESSED.name())));
    }

    @Override
    public long countPending() {
        return rows.countDocuments(Filters.eq(F_STATE, State.PENDING.name()));
    }

    @Override
    public long deleteExpired(Instant now) {
        recipients.deleteMany(Filters.lte(F_EXPIRES, Date.from(now)));
        return rows.deleteMany(Filters.lte(F_EXPIRES, Date.from(now))).getDeletedCount();
    }

    @Override
    public Optional<LedgerEntry> findByMessage(String integrationId, Direction direction, String messageId) {
        return Optional.ofNullable(rows.find(Filters.and(Filters.eq(F_INTEGRATION, integrationId), Filters.eq(F_DIRECTION, direction.name()),
                Filters.eq(F_MESSAGE_ID, messageId))).first()).map(MongoEmailMessageLedger::toEntry);
    }

    @Override
    public List<LedgerEntry> findByClaimedMessageId(String integrationId, String messageId, int limit) {
        List<LedgerEntry> result = new ArrayList<>();
        for (Document document : rows.find(Filters.and(Filters.eq(F_CLAIMED_ID, messageId), Filters.eq(F_INTEGRATION, integrationId),
                Filters.eq(F_DIRECTION, Direction.IN.name()))).sort(Sorts.descending(F_CREATED, F_ID)).limit(limit)) {
            result.add(toEntry(document));
        }
        return result;
    }

    @Override
    public boolean hasAcceptedMail(String integrationId, String messageId) {
        return rows
                .find(Filters.and(Filters.eq(F_CLAIMED_ID, messageId), Filters.eq(F_INTEGRATION, integrationId),
                        Filters.eq(F_DIRECTION, Direction.IN.name()),
                        Filters.or(Filters.in(F_STATE, State.DONE.name(), State.TURN_SUBMITTED.name()), Filters.eq(F_ERROR, REASON_NOT_ADDRESSED))))
                .projection(Projections.include(F_ID)).first() != null;
    }

    @Override
    public boolean rekeyMessage(String id, String messageId, Instant now) {
        try {
            // eq(field, null) also matches a document without the field.
            return rows.updateOne(
                    Filters.and(Filters.eq(F_ID, id), Filters.eq(F_STATE, State.RECEIVED.name()), Filters.eq(F_DIRECTION, Direction.IN.name()),
                            Filters.eq(F_REVIEW, null), Filters.eq(F_APPROVAL, null)),
                    Updates.combine(Updates.set(F_MESSAGE_ID, messageId), Updates.set(F_UPDATED, Date.from(now)))).getMatchedCount() == 1;
        } catch (MongoWriteException e) {
            if (e.getError().getCode() == DUPLICATE_KEY_ERROR_CODE) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public void setNotice(String id, String notice, Instant now) {
        rows.updateOne(Filters.eq(F_ID, id),
                Updates.combine(Updates.set(F_NOTICE, IEmailMessageLedger.cap(notice, MAX_NOTICE)), Updates.set(F_UPDATED, Date.from(now))));
    }

    @Override
    public Optional<LedgerEntry> findOutboundByMessageId(String messageId) {
        return Optional.ofNullable(rows.find(Filters.and(Filters.eq(F_MESSAGE_ID, messageId), Filters.eq(F_DIRECTION, Direction.OUT.name()))).first())
                .map(MongoEmailMessageLedger::toEntry);
    }

    @Override
    public boolean transition(String id, State from, State to, String conversationId, Instant nextAttemptAt, String lastError, boolean countAttempt,
                              Instant now) {
        List<Bson> updates = new ArrayList<>();
        updates.add(Updates.set(F_STATE, to.name()));
        updates.add(Updates.set(F_NEXT, date(nextAttemptAt)));
        updates.add(Updates.set(F_ERROR, lastError));
        updates.add(Updates.set(F_UPDATED, Date.from(now)));
        if (conversationId != null) {
            updates.add(Updates.set(F_CONVERSATION, conversationId));
        }
        if (countAttempt) {
            updates.add(Updates.inc(F_ATTEMPTS, 1));
        }
        if (to == State.TURN_SUBMITTED && from != State.TURN_SUBMITTED) {
            updates.add(Updates.set(F_SUBMITTED, Date.from(now)));
        }
        return rows.updateOne(Filters.and(Filters.eq(F_ID, id), Filters.eq(F_STATE, from.name())), Updates.combine(updates))
                .getModifiedCount() == 1;
    }

    @Override
    public List<LedgerEntry> findDue(Kind kind, State state, Instant now, int limit) {
        List<LedgerEntry> result = new ArrayList<>();
        for (Document document : rows.find(Filters.and(Filters.eq(F_STATE, state.name()), Filters.eq(F_KIND, kind.name()),
                Filters.lte(F_NEXT, Date.from(now)))).sort(Sorts.ascending(F_NEXT)).limit(limit)) {
            result.add(toEntry(document));
        }
        return result;
    }

    @Override
    public List<LedgerEntry> findDueResubmissions(String integrationId, Instant now, int limit) {
        List<LedgerEntry> result = new ArrayList<>();
        for (Document document : rows.find(Filters.and(Filters.eq(F_INTEGRATION, integrationId), Filters.eq(F_STATE, State.RECEIVED.name()),
                Filters.eq(F_KIND, Kind.TRIGGER.name()),
                Filters.or(Filters.ne(F_CONVERSATION, null), Filters.regex(F_REVIEW, "^" + Pattern.quote(EmailReviewState.RELEASED))),
                Filters.lte(F_NEXT, Date.from(now))))
                .sort(Sorts.ascending(F_NEXT)).limit(limit)) {
            result.add(toEntry(document));
        }
        return result;
    }

    @Override
    public boolean postponeSearch(LedgerEntry row, Instant now) {
        return rows.updateOne(
                Filters.and(Filters.eq(F_ID, row.id()), Filters.eq(F_STATE, State.RECEIVED.name()), Filters.eq(F_NEXT, date(row.nextAttemptAt()))),
                Updates.combine(Updates.set(F_NEXT, date(IEmailMessageLedger.nextSearch(row, now))), Updates.set(F_UPDATED, Date.from(now))))
                .getModifiedCount() == 1;
    }

    @Override
    public boolean transitionReview(String id, State from, State to, String review, String authVerdict, String contentHash, Instant nextAttemptAt,
                                    String lastError, Instant expiresAt, Instant now) {
        List<Bson> updates = new ArrayList<>();
        updates.add(Updates.set(F_STATE, to.name()));
        updates.add(Updates.set(F_REVIEW, IEmailMessageLedger.cap(review, MAX_REVIEW)));
        updates.add(Updates.set(F_NEXT, date(nextAttemptAt)));
        updates.add(Updates.set(F_ERROR, IEmailMessageLedger.cap(lastError, MAX_LAST_ERROR)));
        updates.add(Updates.set(F_UPDATED, Date.from(now)));
        if (authVerdict != null) {
            updates.add(Updates.set(F_AUTH_VERDICT, IEmailMessageLedger.cap(authVerdict, MAX_AUTH_VERDICT)));
        }
        if (contentHash != null) {
            updates.add(Updates.set(F_CONTENT_HASH, contentHash));
        }
        if (to == State.HELD) {
            updates.add(Updates.set(F_HELD_AT, Date.from(now)));
        }
        if (expiresAt != null) {
            updates.add(Updates.max(F_EXPIRES, Date.from(expiresAt)));
        }
        return rows.updateOne(Filters.and(Filters.eq(F_ID, id), Filters.eq(F_STATE, from.name())), Updates.combine(updates))
                .getModifiedCount() == 1;
    }

    @Override
    public List<LedgerEntry> findHeld(String integrationId, int limit) {
        List<LedgerEntry> result = new ArrayList<>();
        for (Document document : rows.find(Filters.and(Filters.eq(F_INTEGRATION, integrationId), Filters.eq(F_STATE, State.HELD.name()),
                Filters.eq(F_KIND, Kind.TRIGGER.name()))).sort(Sorts.ascending(F_CREATED, F_ID)).limit(limit)) {
            result.add(toEntry(document));
        }
        return result;
    }

    @Override
    public long countHeldSince(String integrationId, String senderDomain, Boolean aligned, Instant since) {
        List<Bson> filters = new ArrayList<>(List.of(Filters.eq(F_INTEGRATION, integrationId), Filters.eq(F_KIND, Kind.TRIGGER.name()),
                Filters.gte(F_HELD_AT, Date.from(since))));
        if (Boolean.TRUE.equals(aligned)) {
            filters.add(Filters.eq(F_AUTH_VERDICT, EmailReviewState.ALIGNED_PASS));
            if (senderDomain != null) {
                filters.add(Filters.regex(F_RECIPIENT, "@" + Pattern.quote(senderDomain) + "$"));
            }
        } else if (Boolean.FALSE.equals(aligned)) {
            filters.add(Filters.ne(F_AUTH_VERDICT, EmailReviewState.ALIGNED_PASS));
        }
        return rows.countDocuments(Filters.and(filters));
    }

    @Override
    public boolean transitionApproval(String id, String from, String to, String contentHash, Instant now) {
        List<Bson> updates = new ArrayList<>();
        updates.add(Updates.set(F_APPROVAL, IEmailMessageLedger.cap(to, MAX_APPROVAL_STATE)));
        updates.add(Updates.set(F_UPDATED, Date.from(now)));
        if (contentHash != null) {
            updates.add(Updates.set(F_CONTENT_HASH, contentHash));
        }
        // eq(field, null) also matches a document written before the field existed.
        return rows.updateOne(Filters.and(Filters.eq(F_ID, id), Filters.eq(F_APPROVAL, from)), Updates.combine(updates))
                .getModifiedCount() == 1;
    }

    @Override
    public List<LedgerEntry> findByApprovalState(String approvalState, Instant now, int limit) {
        List<LedgerEntry> result = new ArrayList<>();
        // A row with no nextAttemptAt (closed by the stranded sweep while held) is due.
        for (Document document : rows.find(Filters.and(Filters.eq(F_APPROVAL, approvalState), Filters.eq(F_KIND, Kind.TRIGGER.name()),
                Filters.or(Filters.eq(F_NEXT, null), Filters.lte(F_NEXT, Date.from(now))))).sort(Sorts.ascending(F_NEXT)).limit(limit)) {
            result.add(toEntry(document));
        }
        return result;
    }

    @Override
    public long countInboundTurns(String integrationId, String sender, Instant since) {
        List<Bson> filters = new ArrayList<>(List.of(Filters.eq(F_INTEGRATION, integrationId), Filters.eq(F_KIND, Kind.TRIGGER.name()),
                Filters.or(Filters.gte(F_SUBMITTED, Date.from(since)),
                        Filters.and(Filters.eq(F_SUBMITTED, null), Filters.gte(F_CREATED, Date.from(since)))),
                Filters.in(F_STATE, State.TURN_SUBMITTED.name(), State.DONE.name())));
        if (sender != null) {
            filters.add(Filters.eq(F_RECIPIENT, sender));
        }
        return rows.countDocuments(Filters.and(filters));
    }

    @Override
    public Optional<LedgerEntry> findInboundTurn(String conversationId, boolean latest) {
        Bson filter = Filters.and(Filters.eq(F_CONVERSATION, conversationId), Filters.eq(F_KIND, Kind.TRIGGER.name()),
                Filters.eq(F_DIRECTION, Direction.IN.name()), Filters.in(F_STATE, State.TURN_SUBMITTED.name(), State.DONE.name()));
        Bson order = latest ? Sorts.descending(F_CREATED, F_ID) : Sorts.ascending(F_CREATED, F_ID);
        return Optional.ofNullable(rows.find(filter).sort(order).first()).map(MongoEmailMessageLedger::toEntry);
    }

    @Override
    public boolean hasSentReply(String conversationId, String recipient) {
        return rows.find(sentRepliesTo(conversationId, recipient)).first() != null;
    }

    @Override
    public long countSentReplies(String conversationId) {
        return rows.countDocuments(sentReplies(conversationId));
    }

    @Override
    public long countSentRepliesTo(String conversationId, String recipient) {
        return rows.countDocuments(sentRepliesTo(conversationId, recipient));
    }

    @Override
    public Set<String> turnMailIds(String conversationId) {
        Set<String> ids = new LinkedHashSet<>();
        for (Document found : rows.find(Filters.and(Filters.eq(F_CONVERSATION, conversationId), Filters.eq(F_KIND, Kind.TRIGGER.name()),
                Filters.eq(F_DIRECTION, Direction.IN.name()), Filters.in(F_STATE, State.TURN_SUBMITTED.name(), State.DONE.name())))
                .projection(new Document(F_ID, 1))) {
            ids.add(found.getString(F_ID));
        }
        return ids;
    }

    @Override
    public Set<String> answeredMailIdsSentTo(String conversationId, String recipient) {
        Set<String> ids = new LinkedHashSet<>();
        for (Document found : rows.find(sentRepliesTo(conversationId, recipient)).projection(new Document(F_SOURCE, 1))) {
            ids.add(IEmailMessageLedger.inboundIdOf(found.getString(F_SOURCE)));
        }
        return ids;
    }

    private static Bson sentReplies(String conversationId) {
        return Filters.and(Filters.eq(F_CONVERSATION, conversationId), Filters.eq(F_KIND, Kind.REPLY.name()),
                Filters.eq(F_DIRECTION, Direction.OUT.name()), Filters.eq(F_STATE, State.SENT.name()),
                // A pause notice is a status notice, not the content a continuation exposes.
                Filters.not(Filters.regex(F_SOURCE, "^[^|]*\\|pause\\|")));
    }

    /**
     * The SENT replies of a conversation to {@code recipient}: its {@code To}, or a
     * {@code Cc} the child store holds. Every copy entry of that address in that
     * conversation is read — one per reply it was copied on, so bounded by the
     * conversation's replies — and none is left out of the count.
     */
    private Bson sentRepliesTo(String conversationId, String recipient) {
        List<String> rowIds = new ArrayList<>();
        for (Document copied : recipients.find(Filters.and(Filters.eq(F_CONVERSATION, conversationId), Filters.eq(R_ADDRESS, recipient),
                Filters.eq(R_ROLE, RecipientRole.CC.name()))).projection(new Document(R_ROW, 1))) {
            rowIds.add(copied.getString(R_ROW));
        }
        Bson to = Filters.eq(F_RECIPIENT, recipient);
        return Filters.and(sentReplies(conversationId), rowIds.isEmpty() ? to : Filters.or(to, Filters.in(F_ID, rowIds)));
    }

    @Override
    public void addReplyRecipients(List<ReplyRecipient> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        List<Document> documents = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            ReplyRecipient entry = entries.get(i);
            documents.add(new Document(F_ID, entry.rowId() + "\n" + entry.address()).append(R_ROW, entry.rowId())
                    .append(F_INTEGRATION, entry.integrationId()).append(F_CONVERSATION, entry.conversationId()).append(R_ADDRESS, entry.address())
                    .append(R_ROLE, entry.role().name()).append(R_POSITION, i).append(F_CREATED, Date.from(entry.createdAt()))
                    .append(F_EXPIRES, Date.from(entry.expiresAt())));
        }
        try {
            recipients.insertMany(documents, new InsertManyOptions().ordered(false));
        } catch (MongoBulkWriteException e) {
            // A recipient already recorded (a retried enqueue) is kept once; anything
            // else is a real failure.
            // (an unacknowledged write is one too: the caller schedules delivery next).
            if (e.getWriteConcernError() != null || e.getWriteErrors().stream().anyMatch(error -> error.getCode() != DUPLICATE_KEY_ERROR_CODE)) {
                throw e;
            }
        }
    }

    @Override
    public List<ReplyRecipient> findReplyRecipients(String rowId) {
        List<Document> found = new ArrayList<>();
        recipients.find(Filters.eq(R_ROW, rowId)).into(found);
        found.sort(Comparator.comparing((Document d) -> RecipientRole.CC.name().equals(d.getString(R_ROLE)))
                .thenComparing(d -> d.getInteger(R_POSITION, 0)));
        return found.stream().map(MongoEmailMessageLedger::toRecipient).toList();
    }

    @Override
    public long removeReplyRecipients(String rowId, Collection<String> addresses) {
        if (addresses == null || addresses.isEmpty()) {
            return 0;
        }
        return recipients.deleteMany(Filters.and(Filters.eq(R_ROW, rowId), Filters.in(R_ADDRESS, addresses))).getDeletedCount();
    }

    @Override
    public long markReplyRecipientBounced(String rowId, String address) {
        return recipients
                .updateOne(Filters.and(Filters.eq(R_ROW, rowId), Filters.eq(R_ADDRESS, address), Filters.eq(R_ROLE, RecipientRole.CC.name())),
                        Updates.set(R_ROLE, RecipientRole.BOUNCED.name()))
                .getModifiedCount();
    }

    @Override
    public boolean notePendingBounce(String rowId, String address, String status) {
        return recipients.updateOne(Filters.and(Filters.eq(R_ROW, rowId), Filters.eq(R_ADDRESS, address), Filters.eq(R_PENDING, null)),
                Updates.set(R_PENDING, IEmailMessageLedger.cap(status, MAX_PENDING_BOUNCE))).getModifiedCount() == 1;
    }

    @Override
    public boolean clearPendingBounce(String rowId, String address) {
        return recipients.updateOne(Filters.and(Filters.eq(R_ROW, rowId), Filters.eq(R_ADDRESS, address), Filters.ne(R_PENDING, null)),
                Updates.unset(R_PENDING)).getModifiedCount() == 1;
    }

    @Override
    public List<ReplyRecipient> findPendingBounces(Collection<String> rowIds) {
        if (rowIds == null || rowIds.isEmpty()) {
            return List.of();
        }
        List<ReplyRecipient> result = new ArrayList<>();
        for (Document document : recipients.find(Filters.and(Filters.in(R_ROW, rowIds), Filters.ne(R_PENDING, null)))
                .sort(Sorts.ascending(R_ROW, R_POSITION))) {
            result.add(toRecipient(document));
        }
        return result;
    }

    @Override
    public List<ReplyRecipient> findReplyRecipientsByAddress(String address) {
        List<ReplyRecipient> result = new ArrayList<>();
        for (Document document : recipients.find(Filters.eq(R_ADDRESS, address))) {
            result.add(toRecipient(document));
        }
        return result;
    }

    private static ReplyRecipient toRecipient(Document document) {
        return new ReplyRecipient(document.getString(R_ROW), document.getString(F_INTEGRATION), document.getString(F_CONVERSATION),
                document.getString(R_ADDRESS), RecipientRole.valueOf(document.getString(R_ROLE)), instant(document.getDate(F_CREATED)),
                instant(document.getDate(F_EXPIRES)), document.getString(R_PENDING));
    }

    @Override
    public boolean hasSentOut(String integrationId, String recipient) {
        return rows.find(Filters.and(Filters.eq(F_INTEGRATION, integrationId), Filters.eq(F_KIND, Kind.SENDOUT.name()),
                Filters.eq(F_DIRECTION, Direction.OUT.name()), Filters.eq(F_STATE, State.SENT.name()), Filters.eq(F_RECIPIENT, recipient)))
                .first() != null;
    }

    @Override
    public long countByConversationSince(String conversationId, Kind kind, Instant since) {
        return rows.countDocuments(Filters.and(Filters.eq(F_CONVERSATION, conversationId), Filters.eq(F_KIND, kind.name()),
                Filters.gte(F_CREATED, Date.from(since)), Filters.ne(F_STATE, State.SUPPRESSED.name())));
    }

    @Override
    public long countByThreadSince(String integrationId, String threadKey, Kind kind, Instant since) {
        if (threadKey == null) {
            return 0;
        }
        return rows.countDocuments(Filters.and(Filters.eq(F_INTEGRATION, integrationId), Filters.eq(F_THREAD, threadKey),
                Filters.eq(F_KIND, kind.name()), Filters.gte(F_CREATED, Date.from(since)), Filters.ne(F_STATE, State.SUPPRESSED.name())));
    }

    @Override
    public List<LedgerEntry> findByRecipient(String recipient) {
        List<LedgerEntry> result = new ArrayList<>();
        for (Document document : rows.find(Filters.or(Filters.eq(F_RECIPIENT, recipient), Filters.eq(F_REQUESTER, recipient)))) {
            result.add(toEntry(document));
        }
        return result;
    }

    @Override
    public boolean hasErasedSendOut(String integrationId, String callDigest) {
        return rows.find(Filters.and(Filters.eq(F_INTEGRATION, integrationId), Filters.eq(F_THREAD, "sendout"),
                Filters.regex(F_IDEMPOTENCY, "^" + Pattern.quote(ERASED_SENDOUT_KEY + callDigest + ":")))).first() != null;
    }

    @Override
    public Set<String> sendOutRunsOtherThan(String integrationId, String mailRowId, String run, String recipient) {
        String mail = Pattern.quote(IEmailMessageLedger.sendOutMail(mailRowId));
        Set<String> runs = new HashSet<>();
        for (Document row : rows.find(Filters.and(Filters.eq(F_INTEGRATION, integrationId), Filters.eq(F_THREAD, "sendout"),
                Filters.eq(F_KIND, Kind.SENDOUT.name()), Filters.regex(F_SOURCE, mail),
                Filters.not(Filters.regex(F_SOURCE, mail + Pattern.quote(run) + "$")), Filters.ne(F_STATE, State.SUPPRESSED.name()),
                Filters.or(Filters.eq(F_RECIPIENT, recipient), Filters.eq(F_RECIPIENT, null)))).projection(Projections.include(F_SOURCE))) {
            runs.add(IEmailMessageLedger.sendOutRunOf(row.getString(F_SOURCE)));
        }
        return runs;
    }

    @Override
    public boolean noteSendOutUnconfirmed(String id, String note, Instant now) {
        return rows.updateOne(
                Filters.and(Filters.eq(F_ID, id), Filters.eq(F_KIND, Kind.SENDOUT.name()), Filters.eq(F_STATE, State.PENDING.name()),
                        Filters.ne(F_NEXT, null)),
                Updates.combine(Updates.set(F_NEXT, null), Updates.set(F_ERROR, note), Updates.set(F_UPDATED, Date.from(now))))
                .getModifiedCount() == 1;
    }

    @Override
    public long deleteByRecipient(String recipient) {
        Bson named = Filters.or(Filters.eq(F_RECIPIENT, recipient), Filters.eq(F_REQUESTER, recipient));
        Bson sendOut = Filters.eq(F_KIND, Kind.SENDOUT.name());
        // Send-out rows are stripped, never removed: see the interface.
        long stripped = 0;
        for (Document row : rows.find(Filters.and(named, sendOut))) {
            String id = row.getString(F_ID);
            // A pipeline update: the category is cut from the error stored at the moment
            // of the write, so a completion after the read above is not overwritten.
            Document category = new Document("$cond", Arrays.asList(new Document("$eq", List.of(new Document("$type", "$" + F_ERROR), "string")),
                    new Document("$arrayElemAt", List.of(new Document("$split", List.of("$" + F_ERROR, ":")), 0)), null));
            Document strip = new Document(F_RECIPIENT, null).append(F_REQUESTER, null).append(F_PROVIDER, null).append(F_ERROR, category)
                    .append(F_CLAIM, new Document("$literal", ERASED_CLAIM))
                    .append(F_IDEMPOTENCY, new Document("$literal", IEmailMessageLedger.erasedSendOutKey(row.getString(F_IDEMPOTENCY), id)));
            stripped += rows.updateOne(Filters.and(named, Filters.eq(F_ID, id)), List.of(new Document("$set", strip))).getModifiedCount();
        }
        Bson removable = Filters.and(named, Filters.ne(F_KIND, Kind.SENDOUT.name()));
        List<String> rowIds = new ArrayList<>();
        for (Document document : rows.find(removable).projection(new Document(F_ID, 1))) {
            rowIds.add(document.getString(F_ID));
        }
        if (!rowIds.isEmpty()) {
            recipients.deleteMany(Filters.in(R_ROW, rowIds));
        }
        recipients.deleteMany(Filters.eq(R_ADDRESS, recipient));
        return stripped + rows.deleteMany(removable).getDeletedCount();
    }

    @Override
    public LedgerPage findByIntegration(String integrationId, LedgerQuery query) {
        List<Bson> filters = new ArrayList<>();
        filters.add(Filters.eq(F_INTEGRATION, integrationId));
        if (query.direction() != null) {
            filters.add(Filters.eq(F_DIRECTION, query.direction().name()));
        }
        if (query.kind() != null) {
            filters.add(Filters.eq(F_KIND, query.kind().name()));
        }
        if (query.state() != null) {
            filters.add(Filters.eq(F_STATE, query.state().name()));
        }
        if (query.reasonCategory() != null) {
            // The whole category (LedgerQuery#inCategory), never a prefix of the text.
            filters.add(Filters.or(Filters.eq(F_ERROR, query.reasonCategory()),
                    Filters.regex(F_ERROR, "^" + Pattern.quote(query.reasonCategory() + ":")), Filters.eq(F_NOTICE, query.reasonCategory())));
        }
        if (query.since() != null) {
            filters.add(Filters.gte(F_CREATED, ceilToMillis(query.since())));
        }
        if (query.until() != null) {
            filters.add(Filters.lt(F_CREATED, ceilToMillis(query.until())));
        }
        if (!query.includeMarkers()) {
            filters.add(Filters.ne(F_ERROR, MARKER_REASON));
            filters.add(Filters.nor(Filters.and(Filters.eq(F_KIND, Kind.SELF_TEST.name()), Filters.eq(F_SOURCE, SELF_TEST_SLOT_SOURCE))));
        }
        if (query.after() != null) {
            Date at = Date.from(query.after().createdAt());
            filters.add(Filters.or(Filters.lt(F_CREATED, at), Filters.and(Filters.eq(F_CREATED, at), Filters.lt(F_ID, query.after().id()))));
        }
        List<LedgerEntry> readAhead = new ArrayList<>();
        for (Document document : rows.find(Filters.and(filters)).sort(Sorts.descending(F_CREATED, F_ID)).limit(query.limit() + 1)) {
            readAhead.add(toEntry(document));
        }
        return LedgerPage.of(readAhead, query.limit());
    }

    @Override
    public Map<String, Long> countInboundByOutcome(String integrationId, Instant since, Instant until) {
        Bson match = Filters.and(Filters.eq(F_INTEGRATION, integrationId), Filters.eq(F_KIND, Kind.TRIGGER.name()),
                Filters.gte(F_CREATED, ceilToMillis(since)), Filters.lt(F_CREATED, ceilToMillis(until)), Filters.ne(F_ERROR, MARKER_REASON));
        Document groupKey = new Document("state", "$" + F_STATE).append("error", "$" + F_ERROR);
        Map<String, Long> counts = new TreeMap<>();
        for (Document group : rows.aggregate(List.of(Aggregates.match(match), Aggregates.group(groupKey, Accumulators.sum("n", 1L))))) {
            Document key = group.get("_id", Document.class);
            Number n = group.get("n", Number.class);
            counts.merge(IEmailMessageLedger.outcomeKey(State.valueOf(key.getString("state")), key.getString("error")), n.longValue(), Long::sum);
        }
        return counts;
    }

    /**
     * The smallest millisecond at or after {@code instant}. A BSON date holds
     * milliseconds and {@code Date.from} truncates, which would move a finer
     * {@code since}/{@code until} across a row stored at that millisecond.
     */
    static Date ceilToMillis(Instant instant) {
        Instant truncated = instant.truncatedTo(ChronoUnit.MILLIS);
        return Date.from(truncated.equals(instant) ? instant : truncated.plusMillis(1));
    }

    static Document toDocument(LedgerEntry entry) {
        return new Document(F_ID, entry.id()).append(F_INTEGRATION, entry.integrationId()).append(F_KIND, entry.storedKind())
                .append(F_DIRECTION, entry.direction().name()).append(F_MESSAGE_ID, entry.messageId()).append(F_CONVERSATION, entry.conversationId())
                .append(F_SOURCE, entry.sourceRef()).append(F_IDEMPOTENCY, entry.idempotencyKey()).append(F_RECIPIENT, entry.recipient())
                .append(F_STATE, entry.state().name()).append(F_ATTEMPTS, entry.attempts()).append(F_NEXT, date(entry.nextAttemptAt()))
                .append(F_CLAIM, entry.claimToken()).append(F_PROVIDER, IEmailMessageLedger.cap(entry.providerId(), MAX_PROVIDER_ID))
                .append(F_ERROR, IEmailMessageLedger.cap(entry.lastError(), MAX_LAST_ERROR))
                .append(F_CREATED, date(entry.createdAt())).append(F_UPDATED, date(entry.updatedAt())).append(F_EXPIRES, date(entry.expiresAt()))
                .append(F_THREAD, entry.threadKey())
                .append(F_APPROVAL, IEmailMessageLedger.cap(entry.approvalState(), MAX_APPROVAL_STATE)).append(F_CONTENT_HASH, entry.contentHash())
                .append(F_SIGNED, entry.signed()).append(F_AUTH_VERDICT, IEmailMessageLedger.cap(entry.authVerdict(), MAX_AUTH_VERDICT))
                .append(F_REVIEW, IEmailMessageLedger.cap(entry.review(), MAX_REVIEW)).append(F_HELD_AT, date(entry.heldAt()))
                .append(F_REQUESTER, entry.requester()).append(F_SUBMITTED, date(entry.submittedAt()))
                .append(F_CLAIMED_ID, entry.claimedMessageId()).append(F_NOTICE, IEmailMessageLedger.cap(entry.notice(), MAX_NOTICE));
    }

    static LedgerEntry toEntry(Document document) {
        Integer attempts = document.getInteger(F_ATTEMPTS);
        return new LedgerEntry(document.getString(F_ID), document.getString(F_INTEGRATION), Kind.of(document.getString(F_KIND)),
                Direction.valueOf(document.getString(F_DIRECTION)), document.getString(F_MESSAGE_ID), document.getString(F_CONVERSATION),
                document.getString(F_SOURCE), document.getString(F_IDEMPOTENCY), document.getString(F_RECIPIENT),
                State.valueOf(document.getString(F_STATE)), attempts == null ? 0 : attempts, instant(document.getDate(F_NEXT)),
                document.getString(F_CLAIM), document.getString(F_PROVIDER), document.getString(F_ERROR), instant(document.getDate(F_CREATED)),
                instant(document.getDate(F_UPDATED)), instant(document.getDate(F_EXPIRES)), document.getString(F_THREAD),
                document.getString(F_APPROVAL), document.getString(F_CONTENT_HASH), document.getBoolean(F_SIGNED), document.getString(F_AUTH_VERDICT),
                document.getString(F_REVIEW), instant(document.getDate(F_HELD_AT)), document.getString(F_REQUESTER),
                instant(document.getDate(F_SUBMITTED)), document.getString(F_CLAIMED_ID), document.getString(F_NOTICE));
    }

    private static Date date(Instant instant) {
        return instant == null ? null : Date.from(instant);
    }

    private static Instant instant(Date date) {
        return date == null ? null : date.toInstant();
    }
}
