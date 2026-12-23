/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.spend;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.jboss.logging.Logger;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.gt;
import static com.mongodb.client.model.Filters.lt;
import static com.mongodb.client.model.Filters.lte;
import static com.mongodb.client.model.Filters.ne;

/**
 * MongoDB {@link IDocumentSpendStore}: one document per (kind, subject, day)
 * with {@code _id = <kind>:<day>:<subject>} (neither the kind nor the day
 * contains a colon, so the id is unambiguous).
 * <p>
 * A charge is one {@code findOneAndUpdate} with {@code $inc} and
 * {@code upsert}; the duplicate-key error two callers can get when both create
 * the first bucket of a day is retried once, as in
 * {@code MongoTeamBudgetStore}. The same update puts the charge's id into the
 * bucket's document. All ids stay there: a bucket takes one day's charges of
 * one subject, and MongoDB's 16 MB document limit holds over 300,000 of them.
 * Past that the bucket refuses further charges rather than forget an id. The
 * indexes are created on first use, the whole pass bounded by
 * {@link #INDEX_TIMEOUT_SECONDS}; a failure is logged and lookups still work.
 */
@ApplicationScoped
@DefaultBean
public class MongoDocumentSpendStore implements IDocumentSpendStore {

    private static final Logger LOGGER = Logger.getLogger(MongoDocumentSpendStore.class);

    static final String COLLECTION = "document_spend_days";
    static final long INDEX_TIMEOUT_SECONDS = 10;

    private static final String F_KIND = "kind";
    private static final String F_SUBJECT = "subject";
    private static final String F_DAY = "day";
    private static final String F_SPENT = "spentUsd";
    private static final String F_CALLS = "calls";
    private static final String F_EXPIRES = "expiresAt";
    /** The ids of the charges the bucket took. */
    private static final String F_CHARGES = "charges";
    /** Of no use to a reader. */
    private static final Bson WITHOUT_CHARGES = Projections.exclude(F_CHARGES);

    private final MongoCollection<Document> days;
    /** How long after a failed index pass the next one is tried. */
    static final long INDEX_RETRY_MILLIS = 5 * 60 * 1000L;

    private volatile boolean indexesReady;
    private volatile long nextIndexAttemptAtMillis;
    private final AtomicLong nextSweepAtMillis = new AtomicLong();

    @Inject
    public MongoDocumentSpendStore(MongoDatabase database) {
        this.days = database.getCollection(COLLECTION);
    }

    static String id(SubjectKind kind, String subject, long epochDay) {
        return kind.name() + ":" + epochDay + ":" + subject;
    }

    /**
     * Creates the indexes, bounded in time; never throws. After a failure (the
     * database unreachable at first use) the next pass is tried
     * {@link #INDEX_RETRY_MILLIS} later, so a node does not stay without indexes
     * and the TTL backstop until it restarts.
     */
    void ensureIndexes() {
        if (indexesReady || System.currentTimeMillis() < nextIndexAttemptAtMillis) {
            return;
        }
        synchronized (this) {
            if (indexesReady || System.currentTimeMillis() < nextIndexAttemptAtMillis) {
                return;
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(INDEX_TIMEOUT_SECONDS);
            try {
                days.withTimeout(remainingMillis(deadline), TimeUnit.MILLISECONDS).createIndex(Indexes.ascending(F_KIND, F_SUBJECT, F_DAY),
                        new IndexOptions().name("idx_document_spend_subject"));
                days.withTimeout(remainingMillis(deadline), TimeUnit.MILLISECONDS).createIndex(Indexes.ascending(F_DAY),
                        new IndexOptions().name("idx_document_spend_day"));
                days.withTimeout(remainingMillis(deadline), TimeUnit.MILLISECONDS).createIndex(Indexes.ascending(F_EXPIRES),
                        new IndexOptions().name("idx_document_spend_ttl").expireAfter(0L, TimeUnit.SECONDS));
                indexesReady = true;
            } catch (RuntimeException e) {
                nextIndexAttemptAtMillis = System.currentTimeMillis() + INDEX_RETRY_MILLIS;
                LOGGER.warnf("Could not create the %s indexes; lookups fall back to a scan until a retry succeeds: %s", COLLECTION,
                        sanitize(e.getMessage()));
            }
        }
    }

    private static long remainingMillis(long deadlineNanos) {
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    @Override
    public DayPosting addOnce(String chargeId, SubjectKind kind, String subject, long epochDay, double usd, long oldestRetainedDay) {
        ensureIndexes();
        double amount = Double.isFinite(usd) && usd > 0.0 ? usd : 0.0;
        long retainedDays = Math.max(1L, epochDay - oldestRetainedDay + 1);
        Date expiresAt = Date.from(LocalDate.ofEpochDay(epochDay + retainedDays).atStartOfDay(ZoneOffset.UTC).toInstant());
        Bson byId = eq("_id", id(kind, subject, epochDay));
        // A bucket that already took the charge does not match; the upsert then
        // collides
        // with it on _id, which is how a repeated posting shows.
        Bson filter = chargeId != null ? and(byId, ne(F_CHARGES, chargeId)) : byId;
        Bson amounts = Updates.combine(Updates.inc(F_SPENT, amount), Updates.inc(F_CALLS, 1L), Updates.setOnInsert(F_KIND, kind.name()),
                Updates.setOnInsert(F_SUBJECT, subject), Updates.setOnInsert(F_DAY, epochDay), Updates.setOnInsert(F_EXPIRES, expiresAt));
        Bson update = chargeId != null ? Updates.combine(amounts, Updates.push(F_CHARGES, chargeId)) : amounts;
        FindOneAndUpdateOptions upsert = new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER)
                .projection(WITHOUT_CHARGES);
        Document after;
        boolean added = true;
        try {
            try {
                after = days.findOneAndUpdate(filter, update, upsert);
            } catch (MongoException e) {
                if (ErrorCategory.fromErrorCode(e.getCode()) != ErrorCategory.DUPLICATE_KEY) {
                    throw e;
                }
                // The bucket exists: either two callers created the first bucket of the day at
                // once, and the same update now applies to it, or it already took this charge.
                after = days.findOneAndUpdate(filter, update,
                        new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER).projection(WITHOUT_CHARGES));
                if (after == null) {
                    added = false;
                    after = days.find(byId).projection(WITHOUT_CHARGES).first();
                }
            }
        } catch (MongoException e) {
            throw new DocumentSpendStoreException("Could not record document spend", e);
        }
        try {
            days.deleteMany(and(eq(F_KIND, kind.name()), eq(F_SUBJECT, subject), lt(F_DAY, oldestRetainedDay)));
        } catch (MongoException e) {
            // The increment is committed; expired buckets go with a later write, the sweep
            // or the TTL index.
            LOGGER.debugf("Could not delete expired document spend buckets; retried on a later write: %s", sanitize(e.getMessage()));
        }
        sweepIfDue(oldestRetainedDay);
        return new DayPosting(after != null ? toDaySpend(after) : new DaySpend(kind, subject, epochDay, 0.0, 0L), added);
    }

    @Override
    public void removeCall(SubjectKind kind, String subject, long epochDay) {
        ensureIndexes();
        try {
            days.updateOne(and(eq("_id", id(kind, subject, epochDay)), gt(F_CALLS, 0L)), Updates.inc(F_CALLS, -1L));
        } catch (MongoException e) {
            throw new DocumentSpendStoreException("Could not give back a counted call", e);
        }
    }

    private void sweepIfDue(long oldestRetainedDay) {
        long now = System.currentTimeMillis();
        long due = nextSweepAtMillis.get();
        if (now >= due && nextSweepAtMillis.compareAndSet(due, now + SWEEP_INTERVAL_MILLIS)) {
            try {
                deleteBefore(oldestRetainedDay);
            } catch (DocumentSpendStoreException e) {
                LOGGER.debugf("Document spend sweep failed; retried later: %s", sanitize(e.getMessage()));
            }
        }
    }

    @Override
    public void removeUserCharge(String chargeId, long epochDay, double usd) {
        double amount = Double.isFinite(usd) && usd > 0.0 ? usd : 0.0;
        try {
            days.updateOne(and(eq(F_DAY, epochDay), eq(F_KIND, SubjectKind.USER.name()), eq(F_CHARGES, chargeId)),
                    Updates.combine(Updates.inc(F_SPENT, -amount), Updates.inc(F_CALLS, -1L), Updates.pull(F_CHARGES, chargeId)));
            // Any empty user bucket of the day, also when the charge was not found: an
            // earlier attempt may have stopped here, and it could not record whose bucket
            // it
            // had emptied. Only a removal empties one, so none of them is needed.
            days.deleteMany(and(eq(F_DAY, epochDay), eq(F_KIND, SubjectKind.USER.name()), lte(F_CALLS, 0L)));
        } catch (MongoException e) {
            throw new DocumentSpendStoreException("Could not take back document spend", e);
        }
    }

    @Override
    public double spent(SubjectKind kind, String subject, long epochDay) {
        ensureIndexes();
        try {
            Document found = days.find(eq("_id", id(kind, subject, epochDay))).projection(WITHOUT_CHARGES).first();
            return found == null ? 0.0 : number(found, F_SPENT);
        } catch (MongoException e) {
            throw new DocumentSpendStoreException("Could not read document spend", e);
        }
    }

    @Override
    public long deleteBySubject(SubjectKind kind, String subject) {
        ensureIndexes();
        try {
            return days.deleteMany(and(eq(F_KIND, kind.name()), eq(F_SUBJECT, subject))).getDeletedCount();
        } catch (MongoException e) {
            throw new DocumentSpendStoreException("Could not delete document spend", e);
        }
    }

    @Override
    public List<DaySpend> findBySubject(SubjectKind kind, String subject, int max) {
        if (max <= 0) {
            // MongoDB reads limit(0) as "no limit"; PostgreSQL's LIMIT 0 returns nothing
            return List.of();
        }
        ensureIndexes();
        try {
            List<DaySpend> found = new ArrayList<>();
            // Primary and majority: an erasure verifies with this read.
            for (Document document : days.withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
                    .find(and(eq(F_KIND, kind.name()), eq(F_SUBJECT, subject))).projection(WITHOUT_CHARGES)
                    .sort(Sorts.descending(F_DAY)).limit(max)) {
                found.add(toDaySpend(document));
            }
            return found;
        } catch (MongoException e) {
            throw new DocumentSpendStoreException("Could not read document spend", e);
        }
    }

    @Override
    public long deleteBefore(long oldestRetainedDay) {
        ensureIndexes();
        try {
            return days.deleteMany(lt(F_DAY, oldestRetainedDay)).getDeletedCount();
        } catch (MongoException e) {
            throw new DocumentSpendStoreException("Could not delete expired document spend", e);
        }
    }

    private static DaySpend toDaySpend(Document document) {
        return new DaySpend(SubjectKind.valueOf(document.getString(F_KIND)), document.getString(F_SUBJECT),
                document.get(F_DAY, Number.class).longValue(), number(document, F_SPENT),
                document.get(F_CALLS) instanceof Number n ? n.longValue() : 0L);
    }

    private static double number(Document document, String field) {
        return document != null && document.get(field) instanceof Number n ? n.doubleValue() : 0.0;
    }
}
