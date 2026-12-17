/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.mongo;

import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.utils.LogSanitizer;
import org.jboss.logging.Logger;
import ai.labs.eddi.modules.ingestion.IngestionStateStoreException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * MongoDB implementation of {@link IIngestionStateStore}.
 *
 * <p>
 * Three collections: one document-state row per (source, document), one row per
 * run, and one row per source for what concerns the source as a whole (the
 * store fingerprint). The unique index on {@code (sourceId, status=RUNNING)} is
 * what makes {@link #startRun} a real mutual exclusion rather than a
 * check-then-act race — a second caller gets a duplicate-key error and is told
 * a run is already in flight.
 *
 * <h2>Fencing without a join</h2>
 *
 * <p>
 * The fence the interface describes cannot be a lookup of the run row: MongoDB
 * cannot join collections in an update, and multi-document transactions need a
 * replica set, while EDDI supports standalone MongoDB and ships {@code mongo:7}
 * standalone in {@code docker-compose.yml}. So ownership is denormalized onto
 * the document row as {@link #FIELD_FENCING_RUN_ID} and every document write
 * puts the caller's {@code runId} in its own filter. A superseded run's update
 * then matches no document — and on the upsert path it collides with the unique
 * {@code (sourceId, documentId)} index instead, which is the same answer.
 *
 * <p>
 * {@link #FIELD_FENCING_GENERATION} carries the claim's sequence number so the
 * ownership stamps themselves are ordered: a stamp delayed past its own run's
 * reaping cannot take the source back from the run that replaced it.
 */
@ApplicationScoped
@DefaultBean
public class MongoIngestionStateStore implements IIngestionStateStore {

    private static final Logger LOGGER = Logger.getLogger(MongoIngestionStateStore.class);

    static final String DOCUMENTS_COLLECTION = "rag_ingestion_documents";
    static final String RUNS_COLLECTION = "rag_ingestion_runs";
    /** One row per source, for what is about the source rather than a document. */
    static final String SOURCES_COLLECTION = "rag_ingestion_sources";
    /** Spend per source and month; deliberately outside what a purge removes. */
    static final String SPEND_COLLECTION = "rag_ingestion_spend";
    private static final String FIELD_MONTH = "month";
    private static final String FIELD_USD = "usd";

    private static final String FIELD_SOURCE_ID = "sourceId";
    private static final String FIELD_STORE_FINGERPRINT = "storeFingerprint";
    private static final String FIELD_UPDATED_AT = "updatedAt";
    /**
     * The source row's cursors: an array of {@code {partitionId, cursor,
     * listingStartedAt, updatedAt}}, never a map keyed by partition id, because
     * provider ids carry {@code .}, {@code !} and {@code $}, which a field name
     * cannot.
     */
    private static final String FIELD_CURSORS = "cursors";
    private static final String FIELD_PARTITION_ID = "partitionId";
    private static final String FIELD_CURSOR = "cursor";
    private static final String FIELD_LISTING_STARTED_AT = "listingStartedAt";
    private static final String FIELD_DOCUMENT_ID = "documentId";
    private static final String FIELD_CONTENT_HASH = "contentHash";
    private static final String FIELD_ETAG = "etag";
    private static final String FIELD_LAST_MODIFIED = "lastModified";
    private static final String FIELD_FIRST_INGESTED_AT = "firstIngestedAt";
    private static final String FIELD_LAST_INGESTED_AT = "lastIngestedAt";
    private static final String FIELD_LAST_RUN_ID = "lastRunId";
    private static final String FIELD_MISSED_RUNS = "missedRuns";
    private static final String FIELD_TOMBSTONED = "tombstoned";
    /** The run that currently owns this document row — see the class comment. */
    private static final String FIELD_FENCING_RUN_ID = "fencingRunId";
    /** The claim sequence number that stamped {@link #FIELD_FENCING_RUN_ID}. */
    private static final String FIELD_FENCING_GENERATION = "fencingGeneration";

    private static final String FIELD_RUN_ID = "runId";
    private static final String FIELD_GENERATION = "generation";
    private static final String FIELD_STATUS = "status";
    private static final String FIELD_STARTED_AT = "startedAt";
    private static final String FIELD_STALE_AFTER = "staleAfter";
    private static final String FIELD_FINISHED_AT = "finishedAt";
    private static final String FIELD_DOCS_SEEN = "documentsSeen";
    private static final String FIELD_DOCS_INGESTED = "documentsIngested";
    private static final String FIELD_DOCS_UNCHANGED = "documentsUnchanged";
    private static final String FIELD_DOCS_FAILED = "documentsFailed";
    private static final String FIELD_DOCS_TOMBSTONED = "documentsTombstoned";
    private static final String FIELD_SEGMENTS_STORED = "segmentsStored";
    private static final String FIELD_COST_USD = "costUsd";
    private static final String FIELD_ERROR = "error";
    private static final String FIELD_DOCS_SKIPPED = "documentsSkipped";
    private static final String FIELD_STOP_REASON = "stopReason";
    private static final String FIELD_TRIGGER = "trigger";

    private final MongoCollection<Document> documents;
    private final MongoCollection<Document> runs;
    private final MongoCollection<Document> sources;
    private final MongoCollection<Document> spend;

    @Inject
    public MongoIngestionStateStore(MongoDatabase database) {
        this.documents = database.getCollection(DOCUMENTS_COLLECTION);
        this.runs = database.getCollection(RUNS_COLLECTION);
        this.sources = database.getCollection(SOURCES_COLLECTION);
        this.spend = database.getCollection(SPEND_COLLECTION);
        this.spend.createIndex(Indexes.ascending(FIELD_SOURCE_ID, FIELD_MONTH),
                new IndexOptions().name("idx_ingestion_spend").unique(true).background(true));

        this.sources.createIndex(Indexes.ascending(FIELD_SOURCE_ID),
                new IndexOptions().name("idx_ingestion_source").unique(true).background(true));

        this.documents.createIndex(Indexes.ascending(FIELD_SOURCE_ID, FIELD_DOCUMENT_ID),
                new IndexOptions().name("idx_ingestion_doc").unique(true).background(true));
        this.runs.createIndex(Indexes.ascending(FIELD_RUN_ID),
                new IndexOptions().name("idx_ingestion_run").unique(true).background(true));
        this.runs.createIndex(Indexes.descending(FIELD_SOURCE_ID, FIELD_STARTED_AT),
                new IndexOptions().name("idx_ingestion_run_source").background(true));
        // Partial unique index: at most one RUNNING row per source. This is the
        // single-in-flight guarantee — enforced by the database, so it holds
        // across instances rather than only within one JVM.
        this.runs.createIndex(Indexes.ascending(FIELD_SOURCE_ID),
                new IndexOptions().name("idx_ingestion_run_active").unique(true).background(true)
                        .partialFilterExpression(Filters.eq(FIELD_STATUS, IngestionRun.Status.RUNNING.name())));
    }

    /**
     * Runs a driver call, translating its failures.
     *
     * <p>
     * The interface promises {@link IngestionStateStoreException}, and the
     * PostgreSQL store translates every {@code SQLException} to it. This one used
     * to translate a single case in {@link #startRun} and let the rest escape as
     * {@code MongoException}, so what a caller had to catch during a database
     * outage depended on which backend the operator had chosen — which is the drift
     * the shared contract exists to prevent.
     */
    private <T> T translating(String what, Supplier<T> call) {
        try {
            return call.get();
        } catch (IngestionStateStoreException e) {
            throw e;
        } catch (MongoException e) {
            throw new IngestionStateStoreException("Failed to " + what, e);
        }
    }

    private void translating(String what, Runnable call) {
        translating(what, () -> {
            call.run();
            return null;
        });
    }

    @Override
    public Optional<DocumentState> lookup(String sourceId, String documentId) {
        if (sourceId == null || documentId == null) {
            return Optional.empty();
        }
        return translating("look a document up", () -> {
            Document found = documents.find(byDocument(sourceId, documentId)).first();
            return Optional.ofNullable(found).map(MongoIngestionStateStore::toDocumentState);
        });
    }

    @Override
    public void recordIngested(String sourceId, String documentId, String contentHash,
                               String etag, String lastModified, String runId) {

        Instant now = Instant.now();
        Bson update = Updates.combine(
                Updates.set(FIELD_CONTENT_HASH, contentHash),
                Updates.set(FIELD_ETAG, etag),
                Updates.set(FIELD_LAST_MODIFIED, lastModified),
                Updates.set(FIELD_LAST_INGESTED_AT, Date.from(now)),
                Updates.set(FIELD_LAST_RUN_ID, runId),
                Updates.set(FIELD_MISSED_RUNS, 0),
                Updates.set(FIELD_TOMBSTONED, false),
                // setOnInsert, so re-ingesting a changed page keeps the date it first
                // entered the knowledge base rather than resetting its history.
                Updates.setOnInsert(FIELD_FIRST_INGESTED_AT, Date.from(now)));

        translating("record an ingested document", () -> {
            try {
                // upsert, so a document this source has never held gets a row. The
                // fence is in the filter: an existing row owned by another run does
                // not match, the upsert tries to insert instead, and the unique
                // (sourceId, documentId) index rejects it. A duplicate key here can
                // mean nothing else, because that index is the only unique one on
                // this collection.
                return documents.updateOne(ownedDocument(sourceId, documentId, runId), update,
                        new UpdateOptions().upsert(true));
            } catch (MongoWriteException e) {
                if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                    fenced("record an ingested document", sourceId, documentId, runId);
                    return null;
                }
                throw e;
            }
        });
    }

    @Override
    public void recordSeen(String sourceId, String documentId, String runId) {
        translating("record a document as seen",
                () -> documents.updateOne(ownedDocument(sourceId, documentId, runId),
                        Updates.combine(
                                Updates.set(FIELD_LAST_RUN_ID, runId),
                                Updates.set(FIELD_MISSED_RUNS, 0),
                                Updates.set(FIELD_TOMBSTONED, false)),
                        new UpdateOptions().upsert(false)));
    }

    @Override
    public void recordSeen(String sourceId, String documentId, String runId, String etag, String lastModified) {
        translating("record a document as seen",
                () -> documents.updateOne(ownedDocument(sourceId, documentId, runId),
                        Updates.combine(
                                Updates.set(FIELD_LAST_RUN_ID, runId),
                                Updates.set(FIELD_MISSED_RUNS, 0),
                                Updates.set(FIELD_TOMBSTONED, false),
                                Updates.set(FIELD_ETAG, etag),
                                Updates.set(FIELD_LAST_MODIFIED, lastModified)),
                        new UpdateOptions().upsert(false)));
    }

    @Override
    public void recordUnreachable(String sourceId, String documentId, String runId) {
        // Only the run marker: the miss counter and the tombstone flag are left
        // exactly as they were, so this run neither condemns the document nor
        // absolves it.
        translating("record a document as unreachable",
                () -> documents.updateOne(ownedDocument(sourceId, documentId, runId),
                        Updates.set(FIELD_LAST_RUN_ID, runId),
                        new UpdateOptions().upsert(false)));
    }

    @Override
    public List<DocumentState> bumpAndFindMissing(String sourceId, String runId, int missedRunsThreshold) {
        int threshold = Math.max(1, missedRunsThreshold);
        return translating("reconcile missing documents", () -> {

            // Both filters are fenced on the run: a superseded run raises nobody's
            // miss counter and tombstones nobody, so it hands its caller an empty
            // list and deletes no vectors.
            Bson missed = Filters.and(
                    Filters.eq(FIELD_SOURCE_ID, sourceId),
                    Filters.eq(FIELD_FENCING_RUN_ID, runId),
                    Filters.ne(FIELD_LAST_RUN_ID, runId),
                    Filters.ne(FIELD_TOMBSTONED, true));

            documents.updateMany(missed, Updates.inc(FIELD_MISSED_RUNS, 1));

            List<DocumentState> gone = new ArrayList<>();
            for (Document document : documents.find(Filters.and(missed, Filters.gte(FIELD_MISSED_RUNS, threshold)))) {
                gone.add(toDocumentState(document));
            }
            return gone;
        });
    }

    @Override
    public void markTombstoned(String sourceId, List<String> documentIds) {
        if (documentIds == null || documentIds.isEmpty()) {
            return;
        }
        translating("tombstone documents", () -> documents.updateMany(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.in(FIELD_DOCUMENT_ID, documentIds)),
                Updates.set(FIELD_TOMBSTONED, true)));
    }

    @Override
    public void invalidateContent(String sourceId) {
        // Cursors first: a crash between the two writes then leaves documents that
        // still look embedded and a full listing that re-checks them, never a cursor
        // that resumes past documents whose hashes were already forgotten.
        clearCursors(sourceId);
        translating("invalidate a source's content", () -> documents.updateMany(
                Filters.eq(FIELD_SOURCE_ID, sourceId),
                Updates.combine(
                        Updates.set(FIELD_CONTENT_HASH, null),
                        Updates.set(FIELD_ETAG, null),
                        Updates.set(FIELD_LAST_MODIFIED, null))));
    }

    @Override
    public Optional<String> storeFingerprint(String sourceId) {
        return translating("read a source's store fingerprint", () -> {
            Document found = sources.find(Filters.eq(FIELD_SOURCE_ID, sourceId)).first();
            return Optional.ofNullable(found).map(row -> row.getString(FIELD_STORE_FINGERPRINT));
        });
    }

    @Override
    public void recordStoreFingerprint(String sourceId, String fingerprint) {
        translating("record a source's store fingerprint", () -> sources.updateOne(
                Filters.eq(FIELD_SOURCE_ID, sourceId),
                Updates.combine(
                        Updates.set(FIELD_STORE_FINGERPRINT, fingerprint),
                        Updates.set(FIELD_UPDATED_AT, Date.from(Instant.now()))),
                new UpdateOptions().upsert(true)));
    }

    @Override
    public double monthlySpend(String sourceId, YearMonth month) {
        return translating("read a source's spend", () -> {
            Document found = spend.find(Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_MONTH, month.toString())))
                    .first();
            Number usd = found == null ? null : found.get(FIELD_USD, Number.class);
            return usd == null ? 0.0 : usd.doubleValue();
        });
    }

    @Override
    public void addSpend(String sourceId, YearMonth month, double usd) {
        if (!(usd > 0) || !Double.isFinite(usd)) {
            return;
        }
        Bson filter = Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_MONTH, month.toString()));
        translating("record a source's spend", () -> {
            try {
                spend.updateOne(filter, Updates.inc(FIELD_USD, usd), new UpdateOptions().upsert(true));
            } catch (MongoWriteException e) {
                if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                    throw e;
                }
                // Two first writes for one month raced on the upsert; the row exists now.
                spend.updateOne(filter, Updates.inc(FIELD_USD, usd));
            }
        });
    }

    @Override
    public List<PartitionCursor> cursors(String sourceId) {
        return translating("read a source's cursors", () -> {
            Document found = sources.find(Filters.eq(FIELD_SOURCE_ID, sourceId)).first();
            List<PartitionCursor> cursors = new ArrayList<>();
            if (found == null) {
                return cursors;
            }
            for (Document entry : found.getList(FIELD_CURSORS, Document.class, List.of())) {
                cursors.add(new PartitionCursor(entry.getString(FIELD_PARTITION_ID), entry.getString(FIELD_CURSOR),
                        toInstant(entry.getDate(FIELD_LISTING_STARTED_AT)), toInstant(entry.getDate(FIELD_UPDATED_AT))));
            }
            return cursors;
        });
    }

    @Override
    public boolean saveCursor(String sourceId, String partitionId, String cursor, Instant listingStartedAt,
                              String runId) {
        if (cursor == null || cursor.length() > MAX_CURSOR_LENGTH || runId == null) {
            return false;
        }
        Document entry = new Document(FIELD_PARTITION_ID, literal(partitionId))
                .append(FIELD_CURSOR, literal(cursor))
                .append(FIELD_LISTING_STARTED_AT, literal(listingStartedAt == null ? null : Date.from(listingStartedAt)))
                .append(FIELD_UPDATED_AT, literal(Date.from(Instant.now())));
        // One pipeline update, so the old entry is replaced rather than removed in
        // one write and added in another, with a reader in between seeing none. The
        // values are $literal: a cursor or partition id that starts with "$" would
        // otherwise be read as a field path.
        Document others = new Document("$filter", new Document("input",
                new Document("$ifNull", List.of("$" + FIELD_CURSORS, List.of())))
                .append("cond", new Document("$ne", List.of("$$this." + FIELD_PARTITION_ID, literal(partitionId)))));
        List<Bson> pipeline = List.of(new Document("$set", new Document(FIELD_CURSORS,
                new Document("$concatArrays", List.of(others, List.of(entry))))));
        // Fenced on the run that owns the source row, and never an upsert: the row
        // exists from the moment a run is claimed, and a run that no longer owns it
        // must not be able to create one either.
        return translating("store a cursor", () -> sources.updateOne(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_FENCING_RUN_ID, runId)),
                pipeline).getMatchedCount() > 0);
    }

    private static Document literal(Object value) {
        return new Document("$literal", value);
    }

    @Override
    public void clearCursor(String sourceId, String partitionId) {
        translating("clear a cursor", () -> sources.updateOne(Filters.eq(FIELD_SOURCE_ID, sourceId),
                Updates.pull(FIELD_CURSORS, Filters.eq(FIELD_PARTITION_ID, partitionId))));
    }

    @Override
    public void clearCursors(String sourceId) {
        translating("clear a source's cursors", () -> sources.updateOne(Filters.eq(FIELD_SOURCE_ID, sourceId),
                Updates.unset(FIELD_CURSORS)));
    }

    @Override
    public List<DocumentState> listDocuments(String sourceId, int limit) {
        return translating("list a source's documents", () -> {
            List<DocumentState> states = new ArrayList<>();
            for (Document document : documents.find(Filters.eq(FIELD_SOURCE_ID, sourceId))
                    .limit(Math.max(1, limit))) {
                states.add(toDocumentState(document));
            }
            return states;
        });
    }

    @Override
    public void purgeSource(String sourceId) {
        translating("purge a source", () -> {
            documents.deleteMany(Filters.eq(FIELD_SOURCE_ID, sourceId));
            runs.deleteMany(Filters.eq(FIELD_SOURCE_ID, sourceId));
            sources.deleteMany(Filters.eq(FIELD_SOURCE_ID, sourceId));
        });
    }

    @Override
    public Optional<String> startRun(String sourceId, Instant staleAfter) {
        String runId = UUID.randomUUID().toString();
        long generation = nextGeneration(sourceId);
        Document run = new Document(FIELD_RUN_ID, runId)
                .append(FIELD_SOURCE_ID, sourceId)
                .append(FIELD_STATUS, IngestionRun.Status.RUNNING.name())
                .append(FIELD_GENERATION, generation)
                .append(FIELD_STARTED_AT, Date.from(Instant.now()));
        if (staleAfter != null) {
            run.append(FIELD_STALE_AFTER, Date.from(staleAfter));
        }
        // Inside translating, like every other operation on this store: only the
        // duplicate-key case is special, and handling it here rather than around
        // the helper means a connection failure, a timeout or a step-down during
        // the insert leaves as IngestionStateStoreException rather than as a raw
        // MongoException — which is the backend-dependent exception contract the
        // helper exists to remove.
        return translating("start an ingestion run", () -> {
            try {
                runs.insertOne(run);
            } catch (MongoWriteException e) {
                if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                    // The partial unique index rejected it: another run is in flight.
                    // Losing that race is the expected outcome, not an error.
                    return Optional.<String>empty();
                }
                // Anything else is a real failure, and reporting it as "already
                // running" would show the operator a 409 for a broken database. It
                // falls through to translating, which names it as what it is.
                throw e;
            }
            takeOwnership(sourceId, runId, generation);
            return Optional.of(runId);
        });
    }

    @Override
    public void finishRun(IngestionRun run) {
        List<Bson> updates = new ArrayList<>(counterUpdates(run));
        updates.add(Updates.set(FIELD_STATUS, run.status().name()));
        updates.add(Updates.set(FIELD_FINISHED_AT,
                Date.from(run.finishedAt() == null ? Instant.now() : run.finishedAt())));
        updates.add(Updates.set(FIELD_ERROR, run.error()));
        if (run.stopReason() != null) {
            updates.add(Updates.set(FIELD_STOP_REASON, run.stopReason()));
        }
        var result = translating("finish a run", () -> runs.updateOne(
                Filters.and(Filters.eq(FIELD_RUN_ID, run.runId()),
                        Filters.eq(FIELD_STATUS, IngestionRun.Status.RUNNING.name())),
                Updates.combine(updates)));
        // A closed run moves no cursor: the source row's fence is released with it,
        // as PostgreSQL's fence (which reads the run's status) is by the update above.
        // By run id only — a later run that claimed the row has stamped its own.
        translating("release a finished run's cursors", () -> sources.updateOne(
                Filters.eq(FIELD_FENCING_RUN_ID, run.runId()), Updates.unset(FIELD_FENCING_RUN_ID)));
        if (result.getMatchedCount() == 0) {
            // The run was reaped while it was still working. Its own result is
            // discarded — the reaper already declared it dead, and a second run may
            // have started since — but it must not pass unrecorded.
            LOGGER.warnf("Ingestion run %s was already closed (reaped) before it finished; its result is discarded",
                    LogSanitizer.sanitize(run.runId()));
        }
    }

    @Override
    public void reportProgress(IngestionRun progress) {
        // Fenced on RUNNING like finishRun, so a late progress write cannot reopen a
        // finished or reaped run, nor overwrite the counters finishRun wrote.
        translating("report a run's progress", () -> runs.updateOne(
                Filters.and(Filters.eq(FIELD_RUN_ID, progress.runId()),
                        Filters.eq(FIELD_STATUS, IngestionRun.Status.RUNNING.name())),
                Updates.combine(counterUpdates(progress))));
    }

    /**
     * The counters and the trigger, which a progress write and the final write
     * share. The trigger is only ever set, never cleared: a caller that does not
     * know it leaves what the first progress write recorded.
     */
    private static List<Bson> counterUpdates(IngestionRun run) {
        List<Bson> updates = new ArrayList<>(List.of(
                Updates.set(FIELD_DOCS_SEEN, run.documentsSeen()),
                Updates.set(FIELD_DOCS_INGESTED, run.documentsIngested()),
                Updates.set(FIELD_DOCS_UNCHANGED, run.documentsUnchanged()),
                Updates.set(FIELD_DOCS_FAILED, run.documentsFailed()),
                Updates.set(FIELD_DOCS_TOMBSTONED, run.documentsTombstoned()),
                Updates.set(FIELD_DOCS_SKIPPED, run.documentsSkipped()),
                Updates.set(FIELD_SEGMENTS_STORED, run.segmentsStored()),
                Updates.set(FIELD_COST_USD, run.costUsd())));
        if (run.trigger() != null) {
            updates.add(Updates.set(FIELD_TRIGGER, run.trigger().name()));
        }
        return updates;
    }

    @Override
    public Optional<IngestionRun> activeRun(String sourceId) {
        return translating("read the active run", () -> {
            Document found = runs.find(Filters.and(
                    Filters.eq(FIELD_SOURCE_ID, sourceId),
                    Filters.eq(FIELD_STATUS, IngestionRun.Status.RUNNING.name()))).first();
            return Optional.ofNullable(found).map(MongoIngestionStateStore::toRun);
        });
    }

    @Override
    public List<IngestionRun> listRuns(String sourceId, int limit) {
        return translating("list a source's runs", () -> {
            List<IngestionRun> history = new ArrayList<>();
            for (Document document : runs.find(Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                    Filters.ne(FIELD_STATUS, IngestionRun.Status.MAINTENANCE.name())))
                    .sort(Sorts.descending(FIELD_STARTED_AT))
                    .limit(Math.max(1, limit))) {
                history.add(toRun(document));
            }
            return history;
        });
    }

    @Override
    public int reapStaleRuns(String sourceId, Instant startedBefore) {
        List<String> reaped = doReap(sourceId, startedBefore);
        if (!reaped.isEmpty()) {
            // Ownership is taken from the runs this call reaped, and from nobody
            // else, so the worker just declared dead is fenced from this moment
            // rather than only once a replacement run claims the source. No runId
            // matches a missing field.
            //
            // Scoped to those run ids because these are two writes, not one. Once
            // the runs are failed the partial unique index on (sourceId, RUNNING) is
            // free, so a replacement can claim the source and stamp every document
            // with its own id before the release runs. A source-wide release would
            // then wipe the live run's fence, and its recordSeen / recordIngested /
            // recordUnreachable / bumpAndFindMissing would all silently match nothing
            // while it kept crawling and embedding.
            //
            // The source row's fence first, so the reaped worker can no longer move a
            // cursor. In the other order there is a moment when its document writes
            // already match nothing while its saveCursor still lands, and the cursor
            // could pass a document whose state was never recorded. PostgreSQL has no
            // such moment: its saveCursor requires the run row to be RUNNING.
            translating("release a reaped source's cursors",
                    () -> sources.updateOne(
                            Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                                    Filters.in(FIELD_FENCING_RUN_ID, reaped)),
                            Updates.unset(FIELD_FENCING_RUN_ID)));
            translating("release ownership of a reaped source",
                    () -> documents.updateMany(
                            Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                                    Filters.in(FIELD_FENCING_RUN_ID, reaped)),
                            Updates.unset(FIELD_FENCING_RUN_ID)));
        }
        return reaped.size();
    }

    /**
     * Fails every stale run of this source and returns their ids.
     *
     * <p>
     * One at a time, each id claimed by the same statement that fails its run — the
     * ids have to come back <em>with</em> the write, not from a read after it, or a
     * replacement claiming the source in between would be released by the caller.
     * It terminates because every update removes that run from the filter's own
     * match set.
     * </p>
     */
    private List<String> doReap(String sourceId, Instant startedBefore) {
        return translating("reap stale runs", () -> {
            // A run's own deadline decides when it has one; the start-time cut-off only
            // for runs claimed before deadlines were recorded.
            var stale = Filters.and(
                    Filters.eq(FIELD_SOURCE_ID, sourceId),
                    Filters.eq(FIELD_STATUS, IngestionRun.Status.RUNNING.name()),
                    Filters.or(
                            Filters.lt(FIELD_STALE_AFTER, Date.from(Instant.now())),
                            Filters.and(Filters.exists(FIELD_STALE_AFTER, false),
                                    Filters.lt(FIELD_STARTED_AT, Date.from(startedBefore)))));
            var fail = Updates.combine(
                    Updates.set(FIELD_STATUS, IngestionRun.Status.FAILED.name()),
                    Updates.set(FIELD_FINISHED_AT, Date.from(Instant.now())),
                    Updates.set(FIELD_ERROR,
                            "Run abandoned — no completion recorded before the stale threshold"));
            var claimOne = new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER);
            List<String> reaped = new ArrayList<>();
            Document claimed;
            while ((claimed = runs.findOneAndUpdate(stale, fail, claimOne)) != null) {
                reaped.add(claimed.getString(FIELD_RUN_ID));
            }
            return reaped;
        });
    }

    /**
     * The sequence number for the next claim of this source. Racing claimants can
     * compute the same number, which is harmless: only one of them survives the
     * partial unique index on {@code (sourceId, status=RUNNING)}.
     */
    private long nextGeneration(String sourceId) {
        return translating("read a source's run generation", () -> {
            Document newest = runs.find(Filters.eq(FIELD_SOURCE_ID, sourceId))
                    .sort(Sorts.descending(FIELD_GENERATION))
                    .limit(1)
                    .first();
            Number current = newest == null ? null : newest.get(FIELD_GENERATION, Number.class);
            return (current == null ? 0L : current.longValue()) + 1;
        });
    }

    /**
     * Hands the source's existing document rows to the run that has just claimed
     * it, so every later write can be fenced on the {@code runId} the caller
     * already holds.
     *
     * <p>
     * The generation guard is what keeps the stamps ordered. Without it a stamp
     * held up long enough for its own run to be reaped could land after the
     * replacement run's and take the source back, silencing the run that is
     * actually working.
     */
    private void takeOwnership(String sourceId, String runId, long generation) {
        translating("take ownership of a source's documents",
                () -> documents.updateMany(
                        Filters.and(
                                Filters.eq(FIELD_SOURCE_ID, sourceId),
                                Filters.or(
                                        Filters.exists(FIELD_FENCING_GENERATION, false),
                                        Filters.lt(FIELD_FENCING_GENERATION, generation))),
                        Updates.combine(
                                Updates.set(FIELD_FENCING_RUN_ID, runId),
                                Updates.set(FIELD_FENCING_GENERATION, generation))));
        // The source row carries the cursors, and so the same fence. Upserted: a
        // source's first run must be able to store a cursor, and that write is
        // never an upsert itself (see saveCursor). The generation in the filter keeps a
        // stamp delayed past its own run's reaping from taking the row back; when a
        // newer run already holds it, the upsert collides with the unique source
        // index, which is the same answer.
        translating("take ownership of a source's cursors", () -> {
            try {
                sources.updateOne(
                        Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                                Filters.or(Filters.exists(FIELD_FENCING_GENERATION, false),
                                        Filters.lt(FIELD_FENCING_GENERATION, generation))),
                        Updates.combine(
                                Updates.set(FIELD_FENCING_RUN_ID, runId),
                                Updates.set(FIELD_FENCING_GENERATION, generation)),
                        new UpdateOptions().upsert(true));
            } catch (MongoWriteException e) {
                if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                    throw e;
                }
            }
        });
    }

    private static void fenced(String what, String sourceId, String documentId, String runId) {
        // Debug, not warn: the reaper has already decided this run is dead and
        // finishRun says so once. A doomed crawl would otherwise log a line per
        // document about a result that is discarded anyway.
        LOGGER.debugf("Ignored an attempt to %s for source '%s', document '%s': run %s no longer owns the source",
                what, LogSanitizer.sanitize(sourceId), LogSanitizer.sanitize(documentId),
                LogSanitizer.sanitize(runId));
    }

    private static Bson byDocument(String sourceId, String documentId) {
        return Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_DOCUMENT_ID, documentId));
    }

    /** {@link #byDocument} plus the fence — see the class comment. */
    private static Bson ownedDocument(String sourceId, String documentId, String runId) {
        return Filters.and(byDocument(sourceId, documentId), Filters.eq(FIELD_FENCING_RUN_ID, runId));
    }

    private static DocumentState toDocumentState(Document document) {
        return new DocumentState(
                document.getString(FIELD_SOURCE_ID),
                document.getString(FIELD_DOCUMENT_ID),
                document.getString(FIELD_CONTENT_HASH),
                document.getString(FIELD_ETAG),
                document.getString(FIELD_LAST_MODIFIED),
                toInstant(document.getDate(FIELD_FIRST_INGESTED_AT)),
                toInstant(document.getDate(FIELD_LAST_INGESTED_AT)),
                document.getString(FIELD_LAST_RUN_ID),
                document.get(FIELD_MISSED_RUNS) == null ? 0 : document.getInteger(FIELD_MISSED_RUNS),
                Boolean.TRUE.equals(document.getBoolean(FIELD_TOMBSTONED)));
    }

    private static IngestionRun toRun(Document document) {
        return new IngestionRun(
                document.getString(FIELD_RUN_ID),
                document.getString(FIELD_SOURCE_ID),
                IngestionRun.Status.parse(document.getString(FIELD_STATUS)),
                toInstant(document.getDate(FIELD_STARTED_AT)),
                toInstant(document.getDate(FIELD_FINISHED_AT)),
                intOrZero(document, FIELD_DOCS_SEEN),
                intOrZero(document, FIELD_DOCS_INGESTED),
                intOrZero(document, FIELD_DOCS_UNCHANGED),
                intOrZero(document, FIELD_DOCS_FAILED),
                intOrZero(document, FIELD_DOCS_TOMBSTONED),
                intOrZero(document, FIELD_SEGMENTS_STORED),
                document.get(FIELD_COST_USD) == null ? 0.0 : document.getDouble(FIELD_COST_USD),
                document.getString(FIELD_ERROR),
                intOrZero(document, FIELD_DOCS_SKIPPED),
                document.getString(FIELD_STOP_REASON),
                IngestionRun.Trigger.parse(document.getString(FIELD_TRIGGER)));
    }

    private static int intOrZero(Document document, String field) {
        return document.get(field) == null ? 0 : document.getInteger(field);
    }

    private static Instant toInstant(Date date) {
        return date == null ? null : date.toInstant();
    }
}
