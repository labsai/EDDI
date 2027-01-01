/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.mongo;

import ai.labs.eddi.modules.ingestion.IngestionWorkQueue;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.utils.LogSanitizer;
import org.jboss.logging.Logger;
import ai.labs.eddi.modules.ingestion.IngestionStateStoreException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.CountOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.PushOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoException;
import com.mongodb.ReadPreference;
import com.mongodb.MongoWriteException;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.InsertOneModel;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.WriteModel;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Instant;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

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

    /**
     * Removals of a removed source's content that were refused and are owed a retry
     * — see {@link IIngestionStateStore#recordPendingCleanup}.
     */
    static final String PENDING_CLEANUPS_COLLECTION = "rag_ingestion_pending_cleanups";

    private static final String FIELD_CLEANUP_KEY = "cleanupKey";
    private static final String FIELD_RAG_CONFIG_ID = "ragConfigId";
    private static final String FIELD_KNOWLEDGE_BASE = "knowledgeBase";
    private static final String FIELD_SOURCE = "source";
    private static final String FIELD_RECORDED_AT = "recordedAt";
    private static final String FIELD_DESTINATION = "destination";
    private static final String FIELD_ATTEMPTS = "attempts";
    private static final String FIELD_LAST_ATTEMPT_AT = "lastAttemptAt";
    private static final String FIELD_VECTORS_REMOVED = "vectorsRemoved";
    private static final String FIELD_RECORD_ID = "recordId";
    /** On a pending cleanup: the state generation its vectors belong to. */
    private static final String FIELD_CLEANUP_STATE_GENERATION = "stateGeneration";
    /** The keyed token of the person whose erasure still owes the removal. */
    private static final String FIELD_ERASURE_TOKEN = "erasureToken";
    private static final String FIELD_CONTENT_FORGOTTEN = "contentForgotten";
    /** On the per-source row: the generation of the source's state. */
    private static final String FIELD_STATE_GENERATION = "stateGeneration";
    /** On the per-source row: where that generation's vectors are. */
    private static final String FIELD_STATE_DESTINATION = "stateDestination";

    private static final String FIELD_SOURCE_ID = "sourceId";
    private static final String FIELD_STORE_FINGERPRINT = "storeFingerprint";
    private static final String FIELD_RESOLVED_SCOPE = "resolvedScope";
    private static final String FIELD_SCOPE_SIGNATURE = "scopeSignature";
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

    /**
     * On the per-source row: the ownership token {@link #purgeSourceGeneration}
     * deletes the row under — a fresh unique value (never a counter, so a row
     * deleted and created again cannot repeat an earlier one) set by every write to
     * the row and by every successful claim of the source, including claims that
     * keep the generation. A row written before the token existed has none, which
     * reads as "never touched since" (a filter on {@code null} matches a missing
     * field); the first claim or write gives it a value. {@link #FIELD_UPDATED_AT}
     * is matched as well, because a node of the previous release writes the row
     * without a token but does stamp that.
     */
    private static final String FIELD_REVISION = "rev";
    /**
     * The run that holds the source's claim, stamped on the per-source row by every
     * successful claim. It is what lets a write to the row be fenced in the row's
     * own filter: a run that was reaped finds the replacement's id there.
     */
    private static final String FIELD_OWNER_RUN = "ownerRun";
    private static final String FIELD_DOCUMENT_ID = "documentId";
    private static final String FIELD_CONTENT_HASH = "contentHash";
    private static final String FIELD_ETAG = "etag";
    private static final String FIELD_LAST_MODIFIED = "lastModified";
    private static final String FIELD_FIRST_INGESTED_AT = "firstIngestedAt";
    private static final String FIELD_LAST_INGESTED_AT = "lastIngestedAt";
    private static final String FIELD_LAST_RUN_ID = "lastRunId";
    private static final String FIELD_MISSED_RUNS = "missedRuns";
    private static final String FIELD_TOMBSTONED = "tombstoned";
    private static final String FIELD_CITATION_HASH = "citationHash";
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
    private static final String FIELD_DOCS_THROTTLED = "documentsThrottled";
    private static final String FIELD_RESUME_AFTER = "resumeAfter";
    private static final String FIELD_CHANGE_FEED = "changeFeed";
    private static final String FIELD_CHANGES_SEEN = "changesSeen";
    private static final String FIELD_MEDIA_SEGMENTS = "mediaSegments";
    private static final String FIELD_MEDIA_COMPANION_FAILED = "mediaCompanionFailed";
    private static final String FIELD_MEDIA_SKIPPED = "mediaSkipped";
    private static final String FIELD_MEDIA_CAPTIONS_PENDING = "mediaCaptionsPending";
    private static final String FIELD_MEDIA_NATIVE_EMBEDS = "mediaNativeEmbeds";
    private static final String FIELD_MEDIA_CAPTION_CALLS = "mediaCaptionCalls";
    /** On a document row: the runs that may have written its chunks. */
    private static final String FIELD_CHUNK_RUNS = "chunkRuns";
    /**
     * The {@code lastIngestedAt} the list of runs was recorded with: a node of an
     * earlier release moves that field and not the list, which then no longer
     * counts.
     */
    private static final String FIELD_CHUNK_RUNS_AT = "chunkRunsAt";
    /** On the per-source row, so the run that owns the row fences it. */
    private static final String FIELD_OWED_REMOVALS = "owedRemovals";
    private static final String FIELD_KIND = "kind";
    private static final String FIELD_ID = "id";

    /** On the source row: the change-feed cursor. */
    private static final String FIELD_CHANGE_CURSOR = "changeCursor";
    /** On a document row: the folder chain it was last listed under. */
    private static final String FIELD_FOLDER_CHAIN = "folderChain";
    /** The same chain as an array of ids, which the multikey index serves. */
    private static final String FIELD_FOLDER_IDS = "folderIds";

    // The work table (IngestionWorkQueue), on the document rows. Absent on a row
    // written before it, which reads as "no work".
    private static final String FIELD_WORK_STATE = "workState";
    private static final String FIELD_WORK_VERSION = "workVersion";
    private static final String FIELD_WORK_TOKEN = "workToken";
    private static final String FIELD_WORK_PAYLOAD = "workPayload";
    private static final String FIELD_NOT_BEFORE = "notBefore";
    private static final String FIELD_LAST_ERROR = "lastError";
    private static final String FIELD_CLAIMED_BY = "claimedBy";
    private static final String FIELD_CLAIM_UNTIL = "claimUntil";
    /**
     * Set while a claimed document is processed; see IngestionWorkQueue.startWork.
     */
    private static final String FIELD_WORK_STARTED = "workStarted";
    /** Whether the claim found that mark left by a run that was lost. */
    private static final String FIELD_WORK_INTERRUPTED = "workInterrupted";

    /** The longest error text a work row keeps. */
    private static final int MAX_WORK_ERROR_LENGTH = 1_000;

    private final MongoCollection<Document> documents;
    private final MongoCollection<Document> runs;
    private final MongoCollection<Document> sources;
    private final MongoCollection<Document> spend;
    private final MongoCollection<Document> pendingCleanups;

    @Inject
    public MongoIngestionStateStore(MongoDatabase database) {
        this.documents = database.getCollection(DOCUMENTS_COLLECTION);
        this.runs = database.getCollection(RUNS_COLLECTION);
        this.sources = database.getCollection(SOURCES_COLLECTION);
        this.spend = database.getCollection(SPEND_COLLECTION);
        this.spend.createIndex(Indexes.ascending(FIELD_SOURCE_ID, FIELD_MONTH),
                new IndexOptions().name("idx_ingestion_spend").unique(true).background(true));
        this.pendingCleanups = database.getCollection(PENDING_CLEANUPS_COLLECTION);

        this.pendingCleanups.createIndex(Indexes.ascending(FIELD_CLEANUP_KEY),
                new IndexOptions().name("idx_ingestion_pending_cleanup").unique(true).background(true));
        this.pendingCleanups.createIndex(Indexes.ascending(FIELD_RAG_CONFIG_ID, FIELD_RECORDED_AT),
                new IndexOptions().name("idx_ingestion_pending_cleanup_kb").background(true));
        this.pendingCleanups.createIndex(Indexes.ascending(FIELD_LAST_ATTEMPT_AT, FIELD_RECORDED_AT, FIELD_CLEANUP_KEY),
                new IndexOptions().name("idx_ingestion_pending_cleanup_sweep").background(true));
        this.sources.createIndex(Indexes.ascending(FIELD_SOURCE_ID),
                new IndexOptions().name("idx_ingestion_source").unique(true).background(true));

        this.documents.createIndex(Indexes.ascending(FIELD_SOURCE_ID, FIELD_DOCUMENT_ID),
                new IndexOptions().name("idx_ingestion_doc").unique(true).background(true));
        // The claim's index: only rows with work to claim, by due time. Partial on
        // the field's presence, so rows that never had work cost it nothing.
        // With the claim's tiebreak, so the sort is served by the index. Replaces an
        // index of the same purpose without it.
        dropIndexQuietly(this.documents, "idx_ingestion_work_due");
        this.documents.createIndex(
                Indexes.ascending(FIELD_SOURCE_ID, FIELD_WORK_STATE, FIELD_NOT_BEFORE, FIELD_DOCUMENT_ID),
                new IndexOptions().name("idx_ingestion_work_due_v2").background(true)
                        .partialFilterExpression(Filters.exists(FIELD_WORK_STATE, true)));
        // Queued deletions are claimed first; without this, a source with none would
        // have its whole due queue read to find that out.
        this.documents.createIndex(
                Indexes.ascending(FIELD_SOURCE_ID, FIELD_WORK_TOKEN, FIELD_NOT_BEFORE, FIELD_DOCUMENT_ID),
                new IndexOptions().name("idx_ingestion_work_delete").background(true)
                        .partialFilterExpression(Filters.eq(FIELD_WORK_TOKEN, DELETE_TOKEN)));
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
        // The documents under a folder, for a change feed's folder entry.
        this.documents.createIndex(Indexes.ascending(FIELD_SOURCE_ID, FIELD_FOLDER_IDS),
                new IndexOptions().name("idx_ingestion_folder_ids").background(true));
        migrateFolderIds();
    }

    /**
     * Gives every row with a folder chain but no id array one, derived from the
     * chain — rows written before the array was kept. Idempotent and best effort: a
     * row it misses is found again by the next start, and until then only by a
     * later write of its chain.
     */
    private void migrateFolderIds() {
        try {
            documents.updateMany(
                    Filters.and(Filters.exists(FIELD_FOLDER_CHAIN, true), Filters.ne(FIELD_FOLDER_CHAIN, null),
                            Filters.exists(FIELD_FOLDER_IDS, false)),
                    List.of(new Document("$set", new Document(FIELD_FOLDER_IDS, new Document("$filter",
                            new Document("input", new Document("$split", List.of("$" + FIELD_FOLDER_CHAIN, "/")))
                                    .append("cond", new Document("$ne", List.of("$$this", ""))))))));
        } catch (MongoException e) {
            LOGGER.warnf(e, "Could not derive the folder id arrays of older ingestion rows; a change feed finds "
                    + "their folders once their chains are written again");
        }
    }

    /** The ids of a chain, {@code /a/b/} to {@code [a, b]}. */
    static List<String> folderIdsOf(String chain) {
        if (chain == null) {
            return null;
        }
        return Arrays.stream(chain.split("/")).filter(id -> !id.isEmpty()).toList();
    }

    /** Sets a row's chain, both as recorded and as the indexed id array. */
    private static Bson setChain(String chain) {
        return Updates.combine(Updates.set(FIELD_FOLDER_CHAIN, chain), Updates.set(FIELD_FOLDER_IDS,
                folderIdsOf(chain)));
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
                               String etag, String lastModified, String runId, String citationHash) {

        Instant now = Instant.now();
        Bson update = Updates.combine(
                Updates.set(FIELD_CONTENT_HASH, contentHash),
                Updates.set(FIELD_ETAG, etag),
                Updates.set(FIELD_LAST_MODIFIED, lastModified),
                Updates.set(FIELD_LAST_INGESTED_AT, Date.from(now)),
                Updates.set(FIELD_LAST_RUN_ID, runId),
                Updates.set(FIELD_MISSED_RUNS, 0),
                Updates.set(FIELD_TOMBSTONED, false),
                Updates.set(FIELD_CITATION_HASH, citationHash),
                appendChunkRun(runId, KEPT_CHUNK_RUNS),
                Updates.set(FIELD_CHUNK_RUNS_AT, Date.from(now)),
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
    public void recordCitation(String sourceId, String documentId, String runId, String citationHash) {
        translating("record a document's citation",
                () -> documents.updateOne(ownedDocument(sourceId, documentId, runId),
                        Updates.set(FIELD_CITATION_HASH, citationHash),
                        new UpdateOptions().upsert(false)));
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
        recordSeen(sourceId, documentId, runId);
        // The validators only while the row still records what was embedded: once
        // invalidateContent has cleared the hash, a run that read the row before that
        // must not put back validators that would let the next request come back 304
        // for a document whose chunks are gone. Conditional in the same update that
        // writes them.
        translating("record a document's validators",
                () -> documents.updateOne(
                        Filters.and(ownedDocument(sourceId, documentId, runId), Filters.ne(FIELD_CONTENT_HASH, null)),
                        Updates.combine(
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
    public void markTombstoned(String sourceId, String runId, List<String> documentIds) {
        if (documentIds == null || documentIds.isEmpty()) {
            return;
        }
        translating("tombstone documents", () -> documents.updateMany(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.in(FIELD_DOCUMENT_ID, documentIds),
                        Filters.eq(FIELD_FENCING_RUN_ID, runId)),
                Updates.set(FIELD_TOMBSTONED, true)));
    }

    /** One more run in {@code chunkRuns}, cut to the newest. */
    private static Bson appendChunkRun(String runId, int kept) {
        return Updates.pushEach(FIELD_CHUNK_RUNS, List.of(runId), new PushOptions().slice(-kept));
    }

    @Override
    public Optional<Set<String>> chunkRuns(String sourceId, String documentId) {
        return translating("read the runs that wrote a document", () -> {
            // The primary: a secondary behind it would leave out the run that wrote last.
            Document row = documents.withReadPreference(ReadPreference.primary()).find(byDocument(sourceId, documentId)).first();
            List<String> runIds = row == null || row.get(FIELD_CHUNK_RUNS_AT) == null
                    || !row.get(FIELD_CHUNK_RUNS_AT).equals(row.get(FIELD_LAST_INGESTED_AT))
                            ? null
                            : row.getList(FIELD_CHUNK_RUNS, String.class);
            return Optional.ofNullable(runIds).map(Set::copyOf);
        });
    }

    @Override
    public void startPublishing(String sourceId, String documentId, String runId) {
        translating("record that a document is being published", () -> {
            // Full, so the next entry pushes one out: the list stops counting first.
            documents.updateOne(Filters.and(ownedDocument(sourceId, documentId, runId),
                    Filters.exists(FIELD_CHUNK_RUNS + "." + (MAX_CHUNK_RUNS - 1))), Updates.unset(FIELD_CHUNK_RUNS_AT));
            return documents.updateOne(ownedDocument(sourceId, documentId, runId), Updates.combine(
                    Updates.set(FIELD_CONTENT_HASH, null), Updates.set(FIELD_ETAG, null), Updates.set(FIELD_LAST_MODIFIED, null),
                    appendChunkRun(runId, MAX_CHUNK_RUNS)));
        });
    }

    @Override
    public boolean oweRemovals(String sourceId, String runId, List<OwedRemoval> removals) {
        IIngestionStateStore.requireFenceFor(runId, removals);
        Bson row = runId == null
                ? Filters.eq(FIELD_SOURCE_ID, sourceId)
                : Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_FENCING_RUN_ID, runId));
        return translating("record the removals a source owes", () -> {
            if (runId == null) {
                // What an ended run wrote is owed even when a purge or a rename took the
                // source's row meanwhile. Apart from the update below, whose room filter
                // would make a full row look absent.
                sources.updateOne(Filters.eq(FIELD_SOURCE_ID, sourceId),
                        Updates.setOnInsert(FIELD_REVISION, newToken()), new UpdateOptions().upsert(true));
            }
            boolean all = true;
            for (OwedRemoval removal : removals) {
                // Full when the last slot is taken; one already recorded stays recorded.
                Bson room = Filters.or(Filters.exists(FIELD_OWED_REMOVALS + "." + (MAX_OWED_REMOVALS - 1), false),
                        Filters.eq(FIELD_OWED_REMOVALS, owedDocument(removal)));
                all &= sources.updateOne(Filters.and(row, room), Updates.combine(
                        Updates.addToSet(FIELD_OWED_REMOVALS, owedDocument(removal)),
                        Updates.set(FIELD_REVISION, newToken()))).getMatchedCount() > 0;
            }
            return all;
        });
    }

    private static Document owedDocument(OwedRemoval removal) {
        return new Document(FIELD_KIND, removal.kind().name()).append(FIELD_ID, removal.id());
    }

    @Override
    public List<OwedRemoval> owedRemovals(String sourceId) {
        return translating("read the removals a source owes", () -> {
            Document row = sources.withReadPreference(ReadPreference.primary()).find(Filters.eq(FIELD_SOURCE_ID, sourceId)).first();
            List<Document> owed = row == null ? null : row.getList(FIELD_OWED_REMOVALS, Document.class);
            return owed == null
                    ? List.of()
                    : owed.stream().map(entry -> new OwedRemoval(OwedRemoval.Kind.valueOf(entry.getString(FIELD_KIND)),
                            entry.getString(FIELD_ID))).toList();
        });
    }

    @Override
    public void settleOwedRemovals(String sourceId, String runId, List<OwedRemoval> removals) {
        if (removals.isEmpty()) {
            return;
        }
        translating("settle the removals a source owes", () -> sources.updateOne(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_FENCING_RUN_ID, runId)),
                Updates.combine(
                        Updates.pullAll(FIELD_OWED_REMOVALS, removals.stream().map(MongoIngestionStateStore::owedDocument).toList()),
                        Updates.set(FIELD_REVISION, newToken()))));
    }

    @Override
    public void recordContentVersion(String sourceId, String documentId, String runId, String contentHash, String etag,
                                     String lastModified) {
        translating("record a document's content version",
                () -> documents.updateOne(ownedDocument(sourceId, documentId, runId),
                        Updates.combine(
                                Updates.set(FIELD_CONTENT_HASH, contentHash),
                                Updates.set(FIELD_ETAG, etag),
                                Updates.set(FIELD_LAST_MODIFIED, lastModified)),
                        new UpdateOptions().upsert(false)));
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
                        Updates.set(FIELD_LAST_MODIFIED, null),
                        Updates.unset(FIELD_CHUNK_RUNS_AT))));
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
                        Updates.set(FIELD_REVISION, newToken()),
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
    public boolean recordStoreFingerprintUnderClaim(String sourceId, String fingerprint, String claimSourceId, String claimId) {
        return translating("record a source's store fingerprint", () -> {
            // Read from the primary right before the write: the claim lives in another
            // collection, which the write cannot be conditioned on.
            if (runs.withReadPreference(ReadPreference.primary()).find(Filters.and(Filters.eq(FIELD_RUN_ID, claimId),
                    Filters.eq(FIELD_SOURCE_ID, claimSourceId), Filters.eq(FIELD_STATUS, IngestionRun.Status.RUNNING.name()))).first() == null) {
                return false;
            }
            sources.updateOne(
                    Filters.eq(FIELD_SOURCE_ID, sourceId),
                    Updates.combine(
                            Updates.set(FIELD_STORE_FINGERPRINT, fingerprint),
                            Updates.set(FIELD_REVISION, newToken()),
                            Updates.set(FIELD_UPDATED_AT, Date.from(Instant.now()))),
                    new UpdateOptions().upsert(true));
            return true;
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
                new Document("$concatArrays", List.of(others, List.of(entry))))
                .append(FIELD_REVISION, literal(newToken()))));
        // Fenced on the run that owns the source row, and never an upsert: the row
        // exists from the moment a run is claimed, and a run that no longer owns it
        // must not be able to create one either.
        return translating("store a cursor", () -> sources.updateOne(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_FENCING_RUN_ID, runId)),
                pipeline).getMatchedCount() > 0);
    }

    @Override
    public Optional<String> resolvedScope(String sourceId) {
        return readSourceField(sourceId, FIELD_RESOLVED_SCOPE, "read a source's resolved scope");
    }

    @Override
    public void recordResolvedScope(String sourceId, String resolvedScope) {
        writeSourceField(sourceId, FIELD_RESOLVED_SCOPE, resolvedScope, "record a source's resolved scope");
    }

    @Override
    public Optional<String> scopeSignature(String sourceId) {
        return readSourceField(sourceId, FIELD_SCOPE_SIGNATURE, "read a source's scope signature");
    }

    @Override
    public void recordScopeSignature(String sourceId, String signature) {
        writeSourceField(sourceId, FIELD_SCOPE_SIGNATURE, signature, "record a source's scope signature");
    }

    @Override
    public Optional<String> changeCursor(String sourceId) {
        return readSourceField(sourceId, FIELD_CHANGE_CURSOR, "read a source's change cursor");
    }

    @Override
    public boolean recordChangeCursor(String sourceId, String expected, String cursor) {
        // A compare-and-set. With nothing expected, the row may not exist yet: an
        // upsert whose filter only matches a row without a cursor, and a duplicate
        // key — the row exists with a cursor — means another writer was first.
        Bson filter = Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_CHANGE_CURSOR, expected));
        Bson update = Updates.combine(Updates.set(FIELD_CHANGE_CURSOR, cursor),
                Updates.set(FIELD_UPDATED_AT, Date.from(Instant.now())));
        return translating("record a source's change cursor", () -> {
            try {
                var result = sources.updateOne(filter, update, new UpdateOptions().upsert(expected == null));
                return result.getMatchedCount() > 0 || result.getUpsertedId() != null;
            } catch (MongoWriteException e) {
                if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                    return false;
                }
                throw e;
            }
        });
    }

    @Override
    public List<FolderMember> documentsUnderFolder(String sourceId, String folderId, String afterDocumentId,
                                                   int limit) {
        if (folderId == null || folderId.isEmpty()) {
            return List.of();
        }
        return translating("read the documents under a folder", () -> {
            List<Bson> filters = new ArrayList<>(List.of(
                    Filters.eq(FIELD_SOURCE_ID, sourceId),
                    Filters.eq(FIELD_FOLDER_IDS, folderId),
                    Filters.or(Filters.ne(FIELD_TOMBSTONED, true),
                            Filters.in(FIELD_WORK_STATE, WorkState.PENDING.name(), WorkState.CLAIMED.name(),
                                    WorkState.POISON.name()))));
            if (afterDocumentId != null) {
                filters.add(Filters.gt(FIELD_DOCUMENT_ID, afterDocumentId));
            }
            List<FolderMember> members = new ArrayList<>();
            for (Document row : documents.find(Filters.and(filters)).sort(Sorts.ascending(FIELD_DOCUMENT_ID))
                    .limit(Math.max(1, limit))) {
                members.add(new FolderMember(row.getString(FIELD_DOCUMENT_ID), row.getString(FIELD_FOLDER_CHAIN),
                        deletionPending(row)));
            }
            return members;
        });
    }

    @Override
    public void recordFolderChain(String sourceId, String documentId, String runId, String folderChain) {
        var result = translating("record a document's folder chain", () -> documents.updateOne(
                ownedDocument(sourceId, documentId, runId), setChain(folderChain)));
        if (result.getMatchedCount() == 0) {
            fenced("record a folder chain", sourceId, documentId, runId);
        }
    }

    private Optional<String> readSourceField(String sourceId, String field, String what) {
        return translating(what, () -> {
            Document found = sources.find(Filters.eq(FIELD_SOURCE_ID, sourceId)).first();
            return Optional.ofNullable(found).map(row -> row.getString(field));
        });
    }

    private void writeSourceField(String sourceId, String field, String value, String what) {
        translating(what, () -> sources.updateOne(
                Filters.eq(FIELD_SOURCE_ID, sourceId),
                Updates.combine(
                        Updates.set(field, value),
                        Updates.set(FIELD_REVISION, newToken()),
                        Updates.set(FIELD_UPDATED_AT, Date.from(Instant.now()))),
                new UpdateOptions().upsert(true)));
    }

    @Override
    public boolean recordStoreFingerprintIfAbsent(String sourceId, String fingerprint) {
        return translating("record a source's store fingerprint if none is recorded", () -> {
            try {
                // Matches the row only while it holds no fingerprint (a null filter value also
                // matches a missing field); a row that holds one does not match, the upsert
                // tries to insert, and the unique sourceId index rejects it.
                var result = sources.updateOne(
                        Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                                Filters.or(Filters.eq(FIELD_STORE_FINGERPRINT, null), Filters.eq(FIELD_STORE_FINGERPRINT, ""))),
                        Updates.combine(
                                Updates.set(FIELD_STORE_FINGERPRINT, fingerprint),
                                Updates.set(FIELD_UPDATED_AT, Date.from(Instant.now()))),
                        new UpdateOptions().upsert(true));
                return result.getMatchedCount() > 0 || result.getUpsertedId() != null;
            } catch (MongoWriteException e) {
                if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                    return false;
                }
                throw e;
            }
        });
    }

    @Override
    public Optional<StateGeneration> stateGeneration(String sourceId) {
        return translating("read a source's state generation", () -> {
            // From the primary, as the claim reads are: this decides whether an owed
            // removal
            // invalidates the content of a generation, and a lagging secondary would answer
            // with an older one.
            Document found = sources.withReadPreference(ReadPreference.primary()).find(Filters.eq(FIELD_SOURCE_ID, sourceId)).first();
            if (found == null || found.getString(FIELD_STATE_GENERATION) == null) {
                return Optional.<StateGeneration>empty();
            }
            return Optional.of(new StateGeneration(found.getString(FIELD_STATE_GENERATION), found.getString(FIELD_STATE_DESTINATION)));
        });
    }

    @Override
    public void recordStateGeneration(String sourceId, StateGeneration generation) {
        translating("record a source's state generation", () -> sources.updateOne(
                Filters.eq(FIELD_SOURCE_ID, sourceId),
                Updates.combine(
                        Updates.set(FIELD_STATE_GENERATION, generation.generation()),
                        Updates.set(FIELD_STATE_DESTINATION, generation.destination()),
                        Updates.set(FIELD_REVISION, newToken()),
                        Updates.set(FIELD_UPDATED_AT, Date.from(Instant.now()))),
                new UpdateOptions().upsert(true)));
    }

    /**
     * Fenced in the row's own filter: the write matches only a row whose owner is
     * this run (or that no claim has stamped yet), and every successful claim
     * stamps its run id on the row, creating it when it is absent. A reaped run
     * therefore matches nothing and its upsert is refused by the unique index on
     * the source id. The claim is read first so a run that is already over does not
     * touch the row at all.
     */
    @Override
    public boolean recordStateGeneration(String sourceId, StateGeneration generation, String runId) {
        return translating("record a source's state generation", () -> {
            if (runningClaim(sourceId, runId) == null) {
                return false;
            }
            try {
                sources.updateOne(
                        Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                                Filters.or(Filters.eq(FIELD_OWNER_RUN, runId), Filters.exists(FIELD_OWNER_RUN, false))),
                        Updates.combine(
                                Updates.set(FIELD_STATE_GENERATION, generation.generation()),
                                Updates.set(FIELD_STATE_DESTINATION, generation.destination()),
                                Updates.set(FIELD_OWNER_RUN, runId),
                                Updates.set(FIELD_REVISION, newToken()),
                                Updates.set(FIELD_UPDATED_AT, Date.from(Instant.now()))),
                        new UpdateOptions().upsert(true));
                return true;
            } catch (MongoWriteException e) {
                if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                    // The row exists under another owner: this run lost its claim.
                    return false;
                }
                throw e;
            }
        });
    }

    /**
     * Statement by statement, in the order the interface gives, each one fenced on
     * its own: MongoDB cannot make them one transaction on a standalone server (see
     * the class comment).
     *
     * <p>
     * The claim is read first and again before the last statement. A claim reaped
     * in between costs nothing a newer claim owns: the document delete carries the
     * claim in its filter and the run delete stops below the claim's sequence
     * number. The per-source row is deleted under an ownership token: the unique
     * value every write to it and every successful claim of the source sets, read
     * together with the generation at the start and part of the delete's filter. A
     * replacement run that claimed the source after the final claim check — or
     * recorded its fingerprint or generation — changes the row, so the conditional
     * delete matches nothing and the purge answers {@link PurgeOutcome#CLAIM_LOST}:
     * nothing of the replacement is removed, the caller's removal stays owed and is
     * decided again under a claim of its own. A row written before the token
     * existed has none and is deleted only while it still has none (and while its
     * {@code updatedAt} is as read, which a previous-release node's write changes).
     * What stays open: the instant between a replacement claim's insert and its
     * re-stamp of the row, which must coincide with the gap between this method's
     * last claim check and its delete.
     */
    @Override
    public PurgeOutcome purgeSourceGeneration(String sourceId, String expectedGeneration, String claimId) {
        return translating("purge a generation of a source's state", () -> {
            Document claim = runningClaim(sourceId, claimId);
            if (claim == null) {
                return PurgeOutcome.CLAIM_LOST;
            }
            // The primary: a secondary behind it would report an older generation as "not
            // current", and the caller would acknowledge a removal that is still owed.
            Document row = sources.withReadPreference(ReadPreference.primary()).find(Filters.eq(FIELD_SOURCE_ID, sourceId)).first();
            String current = row == null ? null : row.getString(FIELD_STATE_GENERATION);
            if (!Objects.equals(current, expectedGeneration)) {
                return PurgeOutcome.NOT_CURRENT;
            }
            // Read with the generation: the token the row is deleted under. Null for a
            // row without a token (or no row), which the delete's filter matches only
            // while the row still has none.
            Object revision = row == null ? null : row.get(FIELD_REVISION);
            Object updatedAt = row == null ? null : row.get(FIELD_UPDATED_AT);
            Number claimSequence = claim.get(FIELD_GENERATION, Number.class);
            documents.deleteMany(Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_FENCING_RUN_ID, claimId)));
            // A row from before claims were numbered has no sequence, and counts as 0 —
            // as PostgreSQL's column default makes it there.
            runs.deleteMany(Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.ne(FIELD_RUN_ID, claimId),
                    Filters.or(Filters.exists(FIELD_GENERATION, false),
                            Filters.lt(FIELD_GENERATION, claimSequence == null ? 0L : claimSequence.longValue()))));
            if (runningClaim(sourceId, claimId) == null) {
                return PurgeOutcome.CLAIM_LOST;
            }
            beforeSourceRowDelete();
            // Matches a missing field too, which is what a null generation (or a missing
            // revision) means. Nothing matched although a row was read: a run wrote to it
            // since, so it is no longer the row this purge owns.
            long deleted = sources.deleteOne(Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                    Filters.eq(FIELD_STATE_GENERATION, expectedGeneration), Filters.eq(FIELD_REVISION, revision),
                    Filters.eq(FIELD_UPDATED_AT, updatedAt))).getDeletedCount();
            return deleted == 0 && row != null ? PurgeOutcome.CLAIM_LOST : PurgeOutcome.PURGED;
        });
    }

    /**
     * Stamps the claim's run id on the per-source row, creating the row when the
     * source has none yet (a row with only an owner and a token reads as no
     * fingerprint and no generation). The unique index can reject a concurrent
     * upsert once; the retry then updates.
     */
    protected void stampOwner(String sourceId, String runId) {
        Bson update = Updates.combine(Updates.set(FIELD_REVISION, newToken()), Updates.set(FIELD_OWNER_RUN, runId));
        for (int attempt = 0;; attempt++) {
            try {
                sources.updateOne(Filters.eq(FIELD_SOURCE_ID, sourceId), update, new UpdateOptions().upsert(true));
                return;
            } catch (MongoWriteException e) {
                if (attempt > 0 || e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                    throw e;
                }
            }
        }
    }

    private static String newToken() {
        return UUID.randomUUID().toString();
    }

    /**
     * Seam for tests to interleave a replacement run's write between the last claim
     * check and the delete of the per-source row; does nothing.
     */
    protected void beforeSourceRowDelete() {
    }

    private Document runningClaim(String sourceId, String claimId) {
        // The primary: a secondary that has not applied the run's insert would answer
        // "no
        // claim" and stop a run that holds it.
        return runs.withReadPreference(ReadPreference.primary()).find(Filters.and(Filters.eq(FIELD_RUN_ID, claimId),
                Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_STATUS, IngestionRun.Status.RUNNING.name()))).first();
    }

    @Override
    public void recordPendingCleanup(PendingCleanup cleanup) {
        List<Bson> fields = new ArrayList<>(List.of(
                Updates.set(FIELD_RAG_CONFIG_ID, cleanup.ragConfigId()),
                Updates.set(FIELD_KNOWLEDGE_BASE, cleanup.knowledgeBase()),
                Updates.set(FIELD_SOURCE, cleanup.source()),
                Updates.set(FIELD_RECORDED_AT, Date.from(cleanup.recordedAt())),
                Updates.set(FIELD_DESTINATION, cleanup.destination()),
                Updates.set(FIELD_ATTEMPTS, cleanup.attempts()),
                Updates.set(FIELD_LAST_ATTEMPT_AT, cleanup.lastAttemptAt() == null ? null : Date.from(cleanup.lastAttemptAt())),
                Updates.set(FIELD_VECTORS_REMOVED, cleanup.vectorsRemoved()),
                Updates.set(FIELD_RECORD_ID, cleanup.recordId()),
                Updates.set(FIELD_CLEANUP_STATE_GENERATION, cleanup.stateGeneration()),
                Updates.set(FIELD_CONTENT_FORGOTTEN, cleanup.contentForgotten())));
        if (cleanup.erasureToken() != null) {
            fields.add(Updates.set(FIELD_ERASURE_TOKEN, cleanup.erasureToken()));
        }
        translating("record a pending cleanup", () -> pendingCleanups.updateOne(
                Filters.eq(FIELD_CLEANUP_KEY, cleanup.cleanupKey()), Updates.combine(fields), new UpdateOptions().upsert(true)));
    }

    /**
     * The record's identity: its key and its id. {@code eq(null)} also matches a
     * missing field, which is how a record written before ids reads.
     */
    private static Bson sameRecord(PendingCleanup cleanup) {
        return Filters.and(Filters.eq(FIELD_CLEANUP_KEY, cleanup.cleanupKey()), Filters.eq(FIELD_RECORD_ID, cleanup.recordId()));
    }

    @Override
    public Optional<PendingCleanup> pendingCleanup(String cleanupKey) {
        return translating("read a pending cleanup", () -> readPendingCleanups(Filters.eq(FIELD_CLEANUP_KEY, cleanupKey),
                Sorts.ascending(FIELD_CLEANUP_KEY), 1).stream().findFirst());
    }

    @Override
    public boolean notePendingCleanupAttempt(PendingCleanup cleanup, Instant at) {
        // No upsert: a record another retry cleared stays cleared. One statement, so
        // the
        // attempt and the pin land together or not at all. attempts is added to rather
        // than set, so two retries noting at once both count; and never vectorsRemoved,
        // which only goes to true.
        return translating("note an attempt at a pending cleanup", () -> pendingCleanups.updateOne(sameRecord(cleanup), List.of(
                new Document("$set", new Document(FIELD_KNOWLEDGE_BASE, literal(cleanup.knowledgeBase()))
                        .append(FIELD_SOURCE, literal(cleanup.source()))
                        .append(FIELD_ATTEMPTS,
                                new Document("$add", List.of(new Document("$ifNull", Arrays.asList("$" + FIELD_ATTEMPTS, 0)), 1)))
                        .append(FIELD_LAST_ATTEMPT_AT, literal(Date.from(at)))
                        .append(FIELD_DESTINATION, pinned(cleanup)))))
                .getMatchedCount() > 0);
    }

    @Override
    public boolean markPendingCleanupVectorsRemoved(PendingCleanup cleanup) {
        // One conditional statement: the acknowledgment and the pin commit together,
        // and
        // a record pinned to another destination than the one its vectors were removed
        // at
        // is not acknowledged (it stays owed, for the destination it names).
        return translating("acknowledge a pending cleanup's vectors", () -> pendingCleanups.updateOne(
                Filters.and(sameRecord(cleanup),
                        Filters.or(Filters.eq(FIELD_DESTINATION, null), Filters.eq(FIELD_DESTINATION, cleanup.destination()))),
                List.of(new Document("$set", new Document(FIELD_VECTORS_REMOVED, true).append(FIELD_DESTINATION, pinned(cleanup)))))
                .getMatchedCount() > 0);
    }

    @Override
    public boolean markPendingCleanupContentForgotten(PendingCleanup cleanup) {
        return translating("note that content was forgotten for a pending cleanup",
                () -> pendingCleanups.updateOne(sameRecord(cleanup), Updates.set(FIELD_CONTENT_FORGOTTEN, true)).getMatchedCount() > 0);
    }

    /**
     * The record's own destination when it has one, else {@code cleanup}'s: a pin
     * is set once, never over a pinned one.
     */
    private static Document pinned(PendingCleanup cleanup) {
        return new Document("$ifNull", Arrays.asList("$" + FIELD_DESTINATION, literal(cleanup.destination())));
    }

    /** A value an update pipeline stores as it is, never reads as a field path. */
    private static Document literal(Object value) {
        return new Document("$literal", value);
    }

    @Override
    public boolean clearCursorOwnedBy(String sourceId, String partitionId, String runId) {
        if (runId == null) {
            return false;
        }
        return translating("clear a cursor", () -> sources.updateOne(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_FENCING_RUN_ID, runId)),
                Updates.combine(Updates.pull(FIELD_CURSORS, Filters.eq(FIELD_PARTITION_ID, partitionId)),
                        Updates.set(FIELD_REVISION, newToken())))
                .getMatchedCount() > 0);
    }

    @Override
    public void clearCursor(String sourceId, String partitionId) {
        translating("clear a cursor", () -> sources.updateOne(Filters.eq(FIELD_SOURCE_ID, sourceId),
                Updates.combine(Updates.pull(FIELD_CURSORS, Filters.eq(FIELD_PARTITION_ID, partitionId)),
                        Updates.set(FIELD_REVISION, newToken()))));
    }

    @Override
    public void clearCursors(String sourceId) {
        translating("clear a source's cursors", () -> sources.updateOne(Filters.eq(FIELD_SOURCE_ID, sourceId),
                Updates.combine(Updates.unset(FIELD_CURSORS), Updates.set(FIELD_REVISION, newToken()))));
    }

    @Override
    public boolean clearCursorsOwnedBy(String sourceId, String runId) {
        if (runId == null) {
            return false;
        }
        // The fence saveCursor applies: the run that owns the source row.
        return translating("clear a source's cursors", () -> sources.updateOne(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_FENCING_RUN_ID, runId)),
                Updates.combine(Updates.unset(FIELD_CURSORS), Updates.set(FIELD_REVISION, newToken())))
                .getMatchedCount() > 0);
    }

    @Override
    public List<PendingCleanup> pendingCleanups(String ragConfigId) {
        return translating("list a knowledge base's pending cleanups",
                () -> readPendingCleanups(Filters.eq(FIELD_RAG_CONFIG_ID, ragConfigId),
                        Sorts.ascending(FIELD_RECORDED_AT, FIELD_CLEANUP_KEY), Integer.MAX_VALUE));
    }

    @Override
    public List<PendingCleanup> listPendingCleanups(int limit) {
        if (limit <= 0) {
            // Not clamped: MongoDB reads a limit of 0 as "no limit".
            return List.of();
        }
        // Ascending puts a missing or null lastAttemptAt first, which is the order the
        // contract asks for: never attempted, then least recently attempted.
        return translating("list pending cleanups", () -> readPendingCleanups(new Document(),
                Sorts.ascending(FIELD_LAST_ATTEMPT_AT, FIELD_RECORDED_AT, FIELD_CLEANUP_KEY), limit));
    }

    @Override
    public List<String> knowledgeBasesOwed(String cleanupKeyPrefix) {
        // A prefix of the unique key: an index range, whatever else is owed.
        return translating("list knowledge bases owed a removal", () -> pendingCleanups.withReadPreference(ReadPreference.primary())
                .distinct(FIELD_RAG_CONFIG_ID, Filters.regex(FIELD_CLEANUP_KEY, "^" + Pattern.quote(cleanupKeyPrefix)),
                        String.class)
                .into(new ArrayList<>()));
    }

    @Override
    public List<String> knowledgeBasesOwedWithoutLink() {
        Bson ofOneSource = Filters.not(Filters.regex(FIELD_CLEANUP_KEY,
                "^(" + Pattern.quote(PendingCleanup.WHOLE_KNOWLEDGE_BASE) + "|" + Pattern.quote(PendingCleanup.BY_HAND) + ")"));
        // Equal to null: also a record without the field.
        return translating("list owed removals without a link to an owner",
                () -> pendingCleanups.withReadPreference(ReadPreference.primary())
                        .distinct(FIELD_RAG_CONFIG_ID, Filters.and(Filters.eq(FIELD_ERASURE_TOKEN, null), ofOneSource), String.class)
                        .into(new ArrayList<>()));
    }

    @Override
    public void linkPendingCleanupsToErasure(String ragConfigId, String erasureToken) {
        translating("link owed removals to an erasure", () -> pendingCleanups.updateMany(Filters.eq(FIELD_RAG_CONFIG_ID, ragConfigId),
                Updates.set(FIELD_ERASURE_TOKEN, erasureToken)));
    }

    @Override
    public List<String> knowledgeBasesOwedToErasure(String erasureToken) {
        return translating("list the knowledge bases an erasure still owes",
                () -> pendingCleanups.withReadPreference(ReadPreference.primary())
                        .distinct(FIELD_RAG_CONFIG_ID, Filters.eq(FIELD_ERASURE_TOKEN, erasureToken), String.class)
                        .into(new ArrayList<>()));
    }

    private List<PendingCleanup> readPendingCleanups(Bson filter, Bson sort, int limit) {
        List<PendingCleanup> found = new ArrayList<>();
        // The primary: the admission check for a source at a destination whose removal
        // is still
        // owed reads these, and a secondary that has not applied the record would admit
        // it.
        for (Document row : pendingCleanups.withReadPreference(ReadPreference.primary()).find(filter).sort(sort).limit(limit)) {
            Date recordedAt = row.getDate(FIELD_RECORDED_AT);
            Date lastAttemptAt = row.getDate(FIELD_LAST_ATTEMPT_AT);
            Number attempts = row.get(FIELD_ATTEMPTS, Number.class);
            // A row written before these fields existed reads as never attempted,
            // nothing removed yet, and no destination pinned.
            found.add(new PendingCleanup(row.getString(FIELD_CLEANUP_KEY), row.getString(FIELD_RAG_CONFIG_ID),
                    row.getString(FIELD_KNOWLEDGE_BASE), row.getString(FIELD_SOURCE),
                    recordedAt != null ? recordedAt.toInstant() : null, row.getString(FIELD_DESTINATION),
                    attempts == null ? 0 : attempts.intValue(), lastAttemptAt != null ? lastAttemptAt.toInstant() : null,
                    Boolean.TRUE.equals(row.getBoolean(FIELD_VECTORS_REMOVED)), row.getString(FIELD_RECORD_ID),
                    row.getString(FIELD_CLEANUP_STATE_GENERATION), row.getString(FIELD_ERASURE_TOKEN),
                    Boolean.TRUE.equals(row.getBoolean(FIELD_CONTENT_FORGOTTEN))));
        }
        return found;
    }

    @Override
    public void clearPendingCleanup(String cleanupKey, String recordId) {
        translating("clear a pending cleanup", () -> pendingCleanups.deleteOne(
                Filters.and(Filters.eq(FIELD_CLEANUP_KEY, cleanupKey), Filters.eq(FIELD_RECORD_ID, recordId))));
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
    public long countHeldDocuments(String sourceId, int limit) {
        // The condition is DocumentState.holdsAnything, applied before the limit.
        return translating("count a source's documents", () -> documents.countDocuments(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.ne(FIELD_DOCUMENT_ID, SWEEP_MARKER),
                        Filters.or(Filters.ne(FIELD_TOMBSTONED, true),
                                Filters.in(FIELD_WORK_STATE, WorkState.PENDING.name(), WorkState.CLAIMED.name(),
                                        WorkState.POISON.name()))),
                new CountOptions().limit(Math.max(1, limit))));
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
            try {
                takeOwnership(sourceId, runId, generation);
                // Every successful claim stamps its run id and a fresh token on the source
                // row (creating it when absent), so a purge under an earlier claim that has
                // not yet deleted the row finds it changed — also when the new run keeps the
                // generation and records nothing — and a write under an earlier claim finds
                // another owner.
                stampOwner(sourceId, runId);
            } catch (RuntimeException e) {
                // The run's row is inserted and nobody will work on it: the caller gets the
                // failure, not the run id, so it is closed here or the source stays claimed
                // until the reaper takes it. If that fails too, the original failure stands.
                try {
                    runs.updateOne(Filters.and(Filters.eq(FIELD_RUN_ID, runId), Filters.eq(FIELD_SOURCE_ID, sourceId)),
                            Updates.set(FIELD_STATUS, IngestionRun.Status.FAILED.name()));
                } catch (RuntimeException closing) {
                    LOGGER.warnf(closing, "Could not close the claim %s of source '%s' after its start failed; it expires on its own",
                            LogSanitizer.sanitize(runId), LogSanitizer.sanitize(sourceId));
                }
                throw e;
            }
            return Optional.of(runId);
        });
    }

    @Override
    public boolean renewRun(String sourceId, String runId, Instant staleAfter) {
        // One conditional update on the claim's row, like the reaper's: the server
        // orders the two, so a claim reaped first is never revived.
        var result = translating("renew a claim", () -> runs.updateOne(
                Filters.and(Filters.eq(FIELD_RUN_ID, runId),
                        Filters.eq(FIELD_SOURCE_ID, sourceId),
                        Filters.eq(FIELD_STATUS, IngestionRun.Status.RUNNING.name())),
                Updates.max(FIELD_STALE_AFTER, Date.from(staleAfter))));
        return result.getMatchedCount() > 0;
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
        if (run.resumeAfter() != null) {
            updates.add(Updates.set(FIELD_RESUME_AFTER, Date.from(run.resumeAfter())));
        }
        if (run.changeFeed() != null) {
            updates.add(Updates.set(FIELD_CHANGE_FEED, run.changeFeed()));
        }
        updates.add(Updates.set(FIELD_CHANGES_SEEN, run.changesSeen()));
        var result = translating("finish a run", () -> runs.updateOne(
                Filters.and(Filters.eq(FIELD_RUN_ID, run.runId()),
                        Filters.eq(FIELD_STATUS, IngestionRun.Status.RUNNING.name())),
                Updates.combine(updates)));
        // A closed run moves no cursor: the source row's fence is released with it,
        // as PostgreSQL's fence (which reads the run's status) is by the update above.
        // By run id only — a later run that claimed the row has stamped its own.
        try {
            translating("release a finished run's cursors", () -> sources.updateOne(
                    Filters.eq(FIELD_FENCING_RUN_ID, run.runId()), Updates.unset(FIELD_FENCING_RUN_ID)));
        } catch (RuntimeException e) {
            // The run is closed; its claims are still released below. The leftover fence
            // lets this closed run's cursor saves through until the next claim of the
            // source overwrites it (takeOwnership), so it is a warning, not debug.
            LOGGER.warnf(e, "Could not release the cursor fence of finished run %s; the next claim of the source "
                    + "replaces it", LogSanitizer.sanitize(run.runId()));
        }
        if (result.getMatchedCount() == 0) {
            // The run was reaped while it was still working. Its own result is
            // discarded — the reaper already declared it dead, and a second run may
            // have started since — but it must not pass unrecorded.
            LOGGER.warnf("Ingestion run %s was already closed (reaped) before it finished; its result is discarded",
                    LogSanitizer.sanitize(run.runId()));
        }
        // A finished run holds no claims: whatever its drain did not release goes
        // back to pending here too.
        try {
            releaseClaims(run.sourceId(), run.runId());
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "Could not release the claims of run %s; the next run takes them over",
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
                Updates.set(FIELD_MEDIA_SEGMENTS, run.media().segments()),
                Updates.set(FIELD_MEDIA_COMPANION_FAILED, run.media().companionFailed()),
                Updates.set(FIELD_MEDIA_SKIPPED, run.media().skipped()),
                Updates.set(FIELD_MEDIA_CAPTIONS_PENDING, run.media().captionsPending()),
                Updates.set(FIELD_MEDIA_NATIVE_EMBEDS, run.media().nativeEmbeds()),
                Updates.set(FIELD_MEDIA_CAPTION_CALLS, run.media().captionCalls()),
                Updates.set(FIELD_DOCS_SEEN, run.documentsSeen()),
                Updates.set(FIELD_DOCS_INGESTED, run.documentsIngested()),
                Updates.set(FIELD_DOCS_UNCHANGED, run.documentsUnchanged()),
                Updates.set(FIELD_DOCS_FAILED, run.documentsFailed()),
                Updates.set(FIELD_DOCS_TOMBSTONED, run.documentsTombstoned()),
                Updates.set(FIELD_DOCS_SKIPPED, run.documentsSkipped()),
                Updates.set(FIELD_SEGMENTS_STORED, run.segmentsStored()),
                Updates.set(FIELD_COST_USD, run.costUsd()),
                Updates.set(FIELD_DOCS_THROTTLED, run.documentsThrottled())));
        if (run.trigger() != null) {
            updates.add(Updates.set(FIELD_TRIGGER, run.trigger().name()));
        }
        return updates;
    }

    @Override
    public Optional<IngestionRun> activeRun(String sourceId) {
        return translating("read the active run", () -> {
            // The primary, as runningClaim reads it: a run decides on this answer whether
            // it still owns its source before deleting vectors, and a lagging secondary
            // would still show a superseded run as RUNNING.
            Document found = runs.withReadPreference(ReadPreference.primary()).find(Filters.and(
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
            // The dead runs' claims go back to pending now, rather than once their
            // leases pass: the crash costs the run its slice, not the documents. The mark
            // on the document it was processing stays, for the next claim to count.
            translating("release a reaped run's claims",
                    () -> documents.updateMany(
                            Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                                    Filters.eq(FIELD_WORK_STATE, WorkState.CLAIMED.name()),
                                    Filters.in(FIELD_CLAIMED_BY, reaped)),
                            Updates.combine(Updates.set(FIELD_WORK_STATE, WorkState.PENDING.name()),
                                    Updates.unset(FIELD_CLAIMED_BY), Updates.unset(FIELD_CLAIM_UNTIL))));
        }
        return reaped.size();
    }

    // === the work table (IngestionWorkQueue) ===

    @Override
    public List<EnqueueOutcome> enqueueWork(String sourceId, String runId, List<WorkRequest> requests,
                                            Instant now) {
        if (requests.size() > MAX_ENQUEUE_BATCH) {
            throw new IllegalArgumentException("At most " + MAX_ENQUEUE_BATCH + " documents are queued at a time");
        }
        for (WorkRequest request : requests) {
            if (request.payload() != null && request.payload().length() > MAX_PAYLOAD_LENGTH) {
                throw new IllegalArgumentException("A work payload is limited to " + MAX_PAYLOAD_LENGTH
                        + " characters");
            }
        }
        if (requests.isEmpty()) {
            return List.of();
        }
        return IngestionWorkQueue.lastPerDocument(requests, latest -> enqueueDistinct(sourceId, runId, latest, now));
    }

    /** {@link #enqueueWork} for requests that name each document once. */
    private List<EnqueueOutcome> enqueueDistinct(String sourceId, String runId, List<WorkRequest> requests,
                                                 Instant now) {
        return translating("queue documents", () -> {
            // One read of the page's rows decides each document; one unordered bulk
            // write applies it. The decision is safe to take outside the write: only the
            // run that owns the source queues for it, and every write still carries the
            // fence and the equal-work condition in its own filter.
            Map<String, Document> existing = new HashMap<>();
            List<String> ids = requests.stream().map(WorkRequest::documentId).distinct().toList();
            for (Document row : documents.find(Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                    Filters.in(FIELD_DOCUMENT_ID, ids)))) {
                existing.put(row.getString(FIELD_DOCUMENT_ID), row);
            }
            EnqueueOutcome[] outcomes = new EnqueueOutcome[requests.size()];
            List<WriteModel<Document>> writes = new ArrayList<>();
            List<Integer> writeIndex = new ArrayList<>();
            for (int i = 0; i < requests.size(); i++) {
                WorkRequest request = requests.get(i);
                String documentId = request.documentId();
                Document row = existing.get(documentId);
                if (row == null) {
                    writes.add(new InsertOneModel<>(newWorkRow(sourceId, runId, request, now)));
                    outcomes[i] = EnqueueOutcome.QUEUED;
                } else if (!runId.equals(row.getString(FIELD_FENCING_RUN_ID))) {
                    fenced("queue a document", sourceId, documentId, runId);
                    outcomes[i] = EnqueueOutcome.FENCED;
                    continue;
                } else if (isEqualWork(row, request)) {
                    writes.add(new UpdateOneModel<>(ownedDocument(sourceId, documentId, runId),
                            request.folderChain() == null
                                    ? Updates.set(FIELD_LAST_RUN_ID, runId)
                                    : Updates.combine(Updates.set(FIELD_LAST_RUN_ID, runId),
                                            setChain(request.folderChain()))));
                    outcomes[i] = EnqueueOutcome.ALREADY_QUEUED;
                } else {
                    writes.add(new UpdateOneModel<>(
                            Filters.and(ownedDocument(sourceId, documentId, runId),
                                    Filters.nor(equalWork(request))),
                            rearm(runId, request, now)));
                    outcomes[i] = EnqueueOutcome.QUEUED;
                }
                writeIndex.add(i);
            }
            if (!writes.isEmpty()) {
                try {
                    documents.bulkWrite(writes, new BulkWriteOptions().ordered(false));
                } catch (MongoBulkWriteException e) {
                    for (BulkWriteError error : e.getWriteErrors()) {
                        if (error.getCategory() != ErrorCategory.DUPLICATE_KEY) {
                            throw e;
                        }
                        // Inserted meanwhile by another run, which owns it.
                        outcomes[writeIndex.get(error.getIndex())] = EnqueueOutcome.FENCED;
                    }
                }
            }
            return List.of(outcomes);
        });
    }

    /**
     * Equal work: the same token (two nulls included), pending, claimed or poisoned
     * — or done for a document never ingested (a file with no text), which
     * re-queueing would only download again.
     */
    private static Bson equalWork(WorkRequest request) {
        Bson token = Filters.eq(FIELD_WORK_TOKEN, request.versionToken());
        return Filters.and(
                Filters.or(
                        Filters.in(FIELD_WORK_STATE, WorkState.PENDING.name(), WorkState.CLAIMED.name(),
                                WorkState.POISON.name()),
                        Filters.and(Filters.eq(FIELD_WORK_STATE, WorkState.DONE.name()),
                                Filters.eq(FIELD_LAST_INGESTED_AT, null))),
                // Every deletion has one token, so its payload tells a real one from a
                // media withdrawal it must replace.
                DELETE_TOKEN.equals(request.versionToken())
                        ? Filters.and(token, Filters.eq(FIELD_WORK_PAYLOAD, request.payload()))
                        : token);
    }

    /** {@link #equalWork}, judged on a row already read. */
    private static boolean isEqualWork(Document row, WorkRequest request) {
        WorkState state = WorkState.parse(row.getString(FIELD_WORK_STATE));
        boolean pending = state == WorkState.PENDING || state == WorkState.CLAIMED || state == WorkState.POISON;
        boolean doneNeverIngested = state == WorkState.DONE && row.get(FIELD_LAST_INGESTED_AT) == null;
        return (pending || doneNeverIngested) && Objects.equals(row.getString(FIELD_WORK_TOKEN), request.versionToken())
                && (!DELETE_TOKEN.equals(request.versionToken())
                        || Objects.equals(row.getString(FIELD_WORK_PAYLOAD), request.payload()));
    }

    private static Bson rearm(String runId, WorkRequest request, Instant now) {
        List<Bson> updates = new ArrayList<>(List.of(
                Updates.set(FIELD_LAST_RUN_ID, runId),
                Updates.set(FIELD_WORK_STATE, WorkState.PENDING.name()),
                Updates.inc(FIELD_WORK_VERSION, 1L),
                Updates.set(FIELD_WORK_TOKEN, request.versionToken()),
                Updates.set(FIELD_WORK_PAYLOAD, request.payload()),
                Updates.set(FIELD_NOT_BEFORE, Date.from(now)),
                Updates.set(FIELD_ATTEMPTS, 0),
                Updates.unset(FIELD_LAST_ERROR),
                Updates.unset(FIELD_WORK_STARTED),
                Updates.unset(FIELD_CLAIMED_BY),
                Updates.unset(FIELD_CLAIM_UNTIL)));
        if (request.folderChain() != null) {
            updates.add(setChain(request.folderChain()));
        }
        return Updates.combine(updates);
    }

    /**
     * A document this source never held: a row with no vectors (tombstoned, no
     * content hash), owned by this run, with its work.
     */
    private static Document newWorkRow(String sourceId, String runId, WorkRequest request, Instant now) {
        return new Document(FIELD_SOURCE_ID, sourceId)
                .append(FIELD_DOCUMENT_ID, request.documentId())
                .append(FIELD_LAST_RUN_ID, runId)
                .append(FIELD_MISSED_RUNS, 0)
                .append(FIELD_TOMBSTONED, true)
                .append(FIELD_FENCING_RUN_ID, runId)
                .append(FIELD_WORK_STATE, WorkState.PENDING.name())
                .append(FIELD_WORK_VERSION, 1L)
                .append(FIELD_WORK_TOKEN, request.versionToken())
                .append(FIELD_WORK_PAYLOAD, request.payload())
                .append(FIELD_NOT_BEFORE, Date.from(now))
                .append(FIELD_ATTEMPTS, 0)
                .append(FIELD_FOLDER_CHAIN, request.folderChain())
                .append(FIELD_FOLDER_IDS, folderIdsOf(request.folderChain()));
    }

    @Override
    public List<WorkClaim> claimWork(String sourceId, String claimer, int limit, Instant now, Instant claimUntil) {
        if (limit <= 0) {
            return List.of();
        }
        Date at = Date.from(now);
        // One findOneAndUpdate per row: each moves exactly one row out of the
        // filter's match set atomically, so two claimers on two nodes never come back
        // with the same row. Fenced on the claimer, like every document write.
        Bson due = Filters.and(
                Filters.eq(FIELD_SOURCE_ID, sourceId),
                Filters.eq(FIELD_FENCING_RUN_ID, claimer),
                Filters.or(
                        Filters.and(Filters.eq(FIELD_WORK_STATE, WorkState.PENDING.name()),
                                Filters.lte(FIELD_NOT_BEFORE, at)),
                        Filters.and(Filters.eq(FIELD_WORK_STATE, WorkState.CLAIMED.name()),
                                Filters.or(Filters.lte(FIELD_CLAIM_UNTIL, at),
                                        Filters.ne(FIELD_CLAIMED_BY, claimer)))));
        // A pipeline update: a mark left by a lost run becomes an attempt in the same
        // write that claims the row. Every expression reads the row as it was.
        Document interrupted = new Document("$eq", Arrays.asList("$" + FIELD_WORK_STARTED, true));
        List<Bson> claim = List.of(new Document("$set", new Document(FIELD_WORK_STATE, WorkState.CLAIMED.name())
                .append(FIELD_CLAIMED_BY, new Document("$literal", claimer))
                .append(FIELD_CLAIM_UNTIL, Date.from(claimUntil))
                .append(FIELD_WORK_INTERRUPTED, interrupted)
                .append(FIELD_WORK_STARTED, false)
                .append(FIELD_ATTEMPTS, new Document("$add", List.of(
                        new Document("$ifNull", List.of("$" + FIELD_ATTEMPTS, 0)),
                        new Document("$cond", List.of(interrupted, 1, 0)))))));
        var options = new FindOneAndUpdateOptions()
                .sort(Sorts.ascending(FIELD_NOT_BEFORE, FIELD_DOCUMENT_ID))
                .returnDocument(ReturnDocument.AFTER);
        // Deletions first, whenever they were queued: they cost no embedding, so one
        // must not wait behind upserts a budget stop keeps releasing.
        Bson dueDeletion = Filters.and(due, Filters.eq(FIELD_WORK_TOKEN, DELETE_TOKEN));
        return translating("claim queued documents", () -> {
            List<WorkClaim> claims = new ArrayList<>();
            for (Bson filter : List.of(dueDeletion, due)) {
                Document claimed;
                while (claims.size() < limit
                        && (claimed = documents.findOneAndUpdate(filter, claim, options)) != null) {
                    claims.add(new WorkClaim(claimed.getString(FIELD_DOCUMENT_ID),
                            longOrZero(claimed, FIELD_WORK_VERSION), claimed.getString(FIELD_WORK_TOKEN),
                            claimed.getString(FIELD_WORK_PAYLOAD), intOrZero(claimed, FIELD_ATTEMPTS),
                            Boolean.TRUE.equals(claimed.getBoolean(FIELD_WORK_INTERRUPTED))));
                }
            }
            return claims;
        });
    }

    /** The condition every claimed-row update carries. */
    private static Bson held(String sourceId, String documentId, String claimer, long workVersion) {
        return Filters.and(byDocument(sourceId, documentId),
                Filters.eq(FIELD_CLAIMED_BY, claimer),
                Filters.eq(FIELD_WORK_VERSION, workVersion),
                Filters.eq(FIELD_WORK_STATE, WorkState.CLAIMED.name()));
    }

    @Override
    public boolean startWork(String sourceId, String documentId, String claimer, long workVersion) {
        return translating("start a queued document", () -> documents.updateOne(
                held(sourceId, documentId, claimer, workVersion), Updates.set(FIELD_WORK_STARTED, true))
                .getMatchedCount() > 0);
    }

    @Override
    public boolean completeWork(String sourceId, String documentId, String claimer, long workVersion) {
        return translating("complete a queued document", () -> documents.updateOne(
                held(sourceId, documentId, claimer, workVersion),
                Updates.combine(
                        Updates.set(FIELD_WORK_STATE, WorkState.DONE.name()),
                        Updates.set(FIELD_ATTEMPTS, 0),
                        Updates.unset(FIELD_CLAIMED_BY),
                        Updates.unset(FIELD_CLAIM_UNTIL),
                        Updates.unset(FIELD_NOT_BEFORE),
                        Updates.unset(FIELD_LAST_ERROR),
                        Updates.unset(FIELD_WORK_STARTED),
                        Updates.unset(FIELD_WORK_PAYLOAD)))
                .getMatchedCount() > 0);
    }

    @Override
    public boolean completeWorkPricedOut(String sourceId, String documentId, String claimer, long workVersion,
                                         long costMicros) {
        return translating("complete a priced-out document", () -> documents.updateOne(
                held(sourceId, documentId, claimer, workVersion),
                Updates.combine(
                        Updates.set(FIELD_WORK_STATE, WorkState.DONE.name()),
                        Updates.set(FIELD_ATTEMPTS, 0),
                        Updates.unset(FIELD_CLAIMED_BY),
                        Updates.unset(FIELD_CLAIM_UNTIL),
                        Updates.unset(FIELD_NOT_BEFORE),
                        Updates.set(FIELD_LAST_ERROR, IngestionWorkQueue.pricedOutNote(costMicros)),
                        Updates.unset(FIELD_WORK_STARTED),
                        Updates.unset(FIELD_WORK_PAYLOAD)))
                .getMatchedCount() > 0);
    }

    @Override
    public int forgetPricedOut(String sourceId, String runId, long affordableMicros) {
        return translating("re-open priced-out documents", () -> (int) documents.updateMany(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                        Filters.eq(FIELD_FENCING_RUN_ID, runId),
                        Filters.eq(FIELD_WORK_STATE, WorkState.DONE.name()),
                        Filters.gte(FIELD_LAST_ERROR, IngestionWorkQueue.PRICED_OUT_PREFIX),
                        Filters.lte(FIELD_LAST_ERROR, IngestionWorkQueue.pricedOutNote(affordableMicros))),
                Updates.combine(Updates.set(FIELD_WORK_TOKEN, ""), Updates.unset(FIELD_LAST_ERROR)))
                .getModifiedCount());
    }

    @Override
    public boolean deferWork(String sourceId, String documentId, String claimer, long workVersion,
                             Instant notBefore) {
        return translating("defer a queued document", () -> documents.updateOne(
                held(sourceId, documentId, claimer, workVersion),
                Updates.combine(
                        Updates.set(FIELD_WORK_STATE, WorkState.PENDING.name()),
                        Updates.set(FIELD_NOT_BEFORE, Date.from(notBefore)),
                        Updates.unset(FIELD_WORK_STARTED),
                        Updates.unset(FIELD_CLAIMED_BY),
                        Updates.unset(FIELD_CLAIM_UNTIL)))
                .getMatchedCount() > 0);
    }

    @Override
    public FailOutcome failWork(String sourceId, String documentId, String claimer, long workVersion, String error,
                                Instant notBefore, int maxAttempts) {
        int cap = Math.max(1, maxAttempts);
        // A pipeline update, so the attempt count after this failure decides the
        // state in the same atomic write.
        Document attemptsAfter = new Document("$add",
                List.of(new Document("$ifNull", List.of("$" + FIELD_ATTEMPTS, 0)), 1));
        Document poisoned = new Document("$gte", List.of(attemptsAfter, cap));
        List<Bson> update = List.of(
                new Document("$set", new Document(FIELD_WORK_STATE,
                        new Document("$cond", List.of(poisoned, WorkState.POISON.name(), WorkState.PENDING.name())))
                        .append(FIELD_NOT_BEFORE, new Document("$cond", Arrays.asList(poisoned, null, Date.from(notBefore))))
                        .append(FIELD_ATTEMPTS, attemptsAfter)
                        // $literal: an error text starting with "$" must not be read as a
                        // field path by the pipeline update.
                        .append(FIELD_LAST_ERROR, new Document("$literal", truncate(error)))),
                new Document("$unset", List.of(FIELD_CLAIMED_BY, FIELD_CLAIM_UNTIL, FIELD_WORK_STARTED)));
        return translating("record a failed attempt", () -> {
            Document after = documents.findOneAndUpdate(held(sourceId, documentId, claimer, workVersion), update,
                    new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
            if (after == null) {
                return FailOutcome.NOT_CLAIMED;
            }
            return WorkState.POISON.name().equals(after.getString(FIELD_WORK_STATE))
                    ? FailOutcome.POISONED
                    : FailOutcome.RETRY;
        });
    }

    @Override
    public int releaseClaims(String sourceId, String claimer) {
        return translating("release claimed documents", () -> (int) documents.updateMany(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                        Filters.eq(FIELD_WORK_STATE, WorkState.CLAIMED.name()),
                        Filters.eq(FIELD_CLAIMED_BY, claimer)),
                Updates.combine(Updates.set(FIELD_WORK_STATE, WorkState.PENDING.name()),
                        Updates.unset(FIELD_WORK_STARTED),
                        Updates.unset(FIELD_CLAIMED_BY), Updates.unset(FIELD_CLAIM_UNTIL)))
                .getModifiedCount());
    }

    @Override
    public int resumeDeferredWork(String sourceId, String runId, Instant deferredUntil, Instant now) {
        return translating("resume deferred documents", () -> (int) documents.updateMany(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_FENCING_RUN_ID, runId),
                        Filters.eq(FIELD_WORK_STATE, WorkState.PENDING.name()),
                        Filters.eq(FIELD_NOT_BEFORE, Date.from(deferredUntil))),
                Updates.set(FIELD_NOT_BEFORE, Date.from(now)))
                .getModifiedCount());
    }

    @Override
    public int deferDueWork(String sourceId, String runId, Instant notBefore) {
        Date until = Date.from(notBefore);
        return translating("defer queued documents", () -> (int) documents.updateMany(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_FENCING_RUN_ID, runId),
                        Filters.eq(FIELD_WORK_STATE, WorkState.PENDING.name()),
                        Filters.or(Filters.exists(FIELD_NOT_BEFORE, false), Filters.eq(FIELD_NOT_BEFORE, null),
                                Filters.lt(FIELD_NOT_BEFORE, until)),
                        Filters.ne(FIELD_WORK_TOKEN, DELETE_TOKEN)),
                Updates.set(FIELD_NOT_BEFORE, until))
                .getModifiedCount());
    }

    @Override
    public boolean cancelQueuedDeletion(String sourceId, String documentId, String runId) {
        return translating("withdraw a queued deletion", () -> documents.updateOne(
                Filters.and(ownedDocument(sourceId, documentId, runId),
                        Filters.in(FIELD_WORK_STATE, WorkState.PENDING.name(), WorkState.CLAIMED.name(),
                                WorkState.POISON.name()),
                        Filters.eq(FIELD_WORK_TOKEN, DELETE_TOKEN)),
                Updates.combine(
                        Updates.unset(FIELD_WORK_STATE),
                        Updates.unset(FIELD_WORK_PAYLOAD),
                        Updates.unset(FIELD_NOT_BEFORE),
                        Updates.set(FIELD_ATTEMPTS, 0),
                        Updates.unset(FIELD_LAST_ERROR),
                        Updates.unset(FIELD_CLAIMED_BY),
                        Updates.unset(FIELD_CLAIM_UNTIL)))
                .getModifiedCount() > 0);
    }

    @Override
    public int cancelUnlistedWork(String sourceId, String runId) {
        return translating("withdraw the work of unlisted documents", () -> (int) documents.updateMany(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                        Filters.eq(FIELD_FENCING_RUN_ID, runId),
                        Filters.or(Filters.in(FIELD_WORK_STATE, WorkState.PENDING.name(), WorkState.POISON.name()),
                                // Inherited from a closed run, as in cancelWork.
                                Filters.and(Filters.eq(FIELD_WORK_STATE, WorkState.CLAIMED.name()),
                                        Filters.ne(FIELD_CLAIMED_BY, runId))),
                        Filters.ne(FIELD_LAST_RUN_ID, runId),
                        Filters.ne(FIELD_WORK_TOKEN, DELETE_TOKEN)),
                Updates.combine(
                        Updates.unset(FIELD_WORK_STATE),
                        Updates.unset(FIELD_WORK_PAYLOAD),
                        Updates.unset(FIELD_NOT_BEFORE),
                        Updates.set(FIELD_ATTEMPTS, 0),
                        Updates.unset(FIELD_LAST_ERROR),
                        Updates.unset(FIELD_CLAIMED_BY),
                        Updates.unset(FIELD_CLAIM_UNTIL)))
                .getModifiedCount());
    }

    @Override
    public boolean cancelWork(String sourceId, String documentId, String runId) {
        return translating("withdraw the work of a deleted document", () -> documents.updateOne(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                        Filters.eq(FIELD_DOCUMENT_ID, documentId),
                        Filters.eq(FIELD_FENCING_RUN_ID, runId),
                        Filters.or(Filters.in(FIELD_WORK_STATE, WorkState.PENDING.name(), WorkState.POISON.name()),
                                // Inherited from a closed run whose claim was never released:
                                // the drain would take it over, so it is withdrawn too.
                                Filters.and(Filters.eq(FIELD_WORK_STATE, WorkState.CLAIMED.name()),
                                        Filters.ne(FIELD_CLAIMED_BY, runId)))),
                Updates.combine(
                        Updates.unset(FIELD_WORK_STATE),
                        Updates.unset(FIELD_WORK_PAYLOAD),
                        Updates.unset(FIELD_NOT_BEFORE),
                        Updates.set(FIELD_ATTEMPTS, 0),
                        Updates.unset(FIELD_LAST_ERROR),
                        Updates.unset(FIELD_CLAIMED_BY),
                        Updates.unset(FIELD_CLAIM_UNTIL)))
                .getModifiedCount() > 0);
    }

    @Override
    public WorkCounts workCounts(String sourceId, Instant now) {
        Date at = Date.from(now);
        Document pending = new Document("$eq", List.of("$" + FIELD_WORK_STATE, WorkState.PENDING.name()));
        Document claimed = new Document("$eq", List.of("$" + FIELD_WORK_STATE, WorkState.CLAIMED.name()));
        Document due = new Document("$lte", List.of("$" + FIELD_NOT_BEFORE, at));
        Document lapsed = new Document("$lte", List.of("$" + FIELD_CLAIM_UNTIL, at));
        Document waiting = new Document("$and", List.of(pending, new Document("$gt", List.of("$" + FIELD_NOT_BEFORE,
                at))));
        Document group = new Document("_id", null)
                .append("queued", countIf(new Document("$or", List.of(
                        new Document("$and", List.of(pending, due)),
                        new Document("$and", List.of(claimed, lapsed))))))
                .append("waiting", countIf(waiting))
                .append("inFlight", countIf(new Document("$and", List.of(claimed,
                        new Document("$gt", List.of("$" + FIELD_CLAIM_UNTIL, at))))))
                .append("done", countIf(new Document("$eq", List.of("$" + FIELD_WORK_STATE, WorkState.DONE.name()))))
                .append("failed", countIf(new Document("$eq", List.of("$" + FIELD_WORK_STATE,
                        WorkState.POISON.name()))))
                .append("next", new Document("$min", new Document("$cond",
                        Arrays.asList(waiting, "$" + FIELD_NOT_BEFORE, null))));
        // One pass over the source's rows with work, served by the claim's index.
        List<Bson> pipeline = List.of(
                new Document("$match", new Document(FIELD_SOURCE_ID, sourceId)
                        .append(FIELD_WORK_STATE, new Document("$exists", true))),
                new Document("$group", group));
        return translating("count queued documents", () -> {
            Document result = documents.aggregate(pipeline).first();
            if (result == null) {
                return WorkCounts.NONE;
            }
            return new WorkCounts(longOrZero(result, "queued"), longOrZero(result, "waiting"),
                    longOrZero(result, "inFlight"), longOrZero(result, "done"), longOrZero(result, "failed"),
                    toInstant(result.getDate("next")));
        });
    }

    private static Document countIf(Document condition) {
        return new Document("$sum", new Document("$cond", List.of(condition, 1L, 0L)));
    }

    private static void dropIndexQuietly(MongoCollection<Document> collection, String name) {
        try {
            collection.dropIndex(name);
        } catch (MongoException e) {
            // Absent, which is the usual case.
        }
    }

    @Override
    public int rearmFailedDeletions(String sourceId, String runId, Instant now) {
        return translating("re-arm failed deletions", () -> (int) documents.updateMany(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId), Filters.eq(FIELD_FENCING_RUN_ID, runId),
                        Filters.eq(FIELD_WORK_STATE, WorkState.POISON.name()),
                        Filters.eq(FIELD_WORK_TOKEN, DELETE_TOKEN)),
                Updates.combine(
                        Updates.set(FIELD_WORK_STATE, WorkState.PENDING.name()),
                        Updates.set(FIELD_NOT_BEFORE, Date.from(now))))
                .getModifiedCount());
    }

    @Override
    public int retryFailedWork(String sourceId, Instant now) {
        return translating("re-arm failed documents", () -> (int) documents.updateMany(
                Filters.and(Filters.eq(FIELD_SOURCE_ID, sourceId),
                        Filters.eq(FIELD_WORK_STATE, WorkState.POISON.name())),
                Updates.combine(
                        Updates.set(FIELD_WORK_STATE, WorkState.PENDING.name()),
                        Updates.set(FIELD_ATTEMPTS, 0),
                        Updates.unset(FIELD_LAST_ERROR),
                        Updates.set(FIELD_NOT_BEFORE, Date.from(now))))
                .getModifiedCount());
    }

    private static String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= MAX_WORK_ERROR_LENGTH ? error : error.substring(0, MAX_WORK_ERROR_LENGTH);
    }

    private static long longOrZero(Document document, String field) {
        Object value = document.get(field);
        return value instanceof Number number ? number.longValue() : 0L;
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
                Boolean.TRUE.equals(document.getBoolean(FIELD_TOMBSTONED)),
                document.getString(FIELD_CITATION_HASH),
                document.getString(FIELD_FOLDER_CHAIN),
                workPending(document),
                deletionPending(document));
    }

    private static boolean workPending(Document row) {
        WorkState state = WorkState.parse(row.getString(FIELD_WORK_STATE));
        // A poisoned row is still retryable work: it counts as held.
        return state == WorkState.PENDING || state == WorkState.CLAIMED || state == WorkState.POISON;
    }

    /** Whether a row's work is a queued deletion. */
    private static boolean deletionPending(Document row) {
        // A poisoned deletion counts: a retry re-arms it unchanged, so a restored file
        // must be queued over it.
        return (workPending(row) || WorkState.parse(row.getString(FIELD_WORK_STATE)) == WorkState.POISON)
                && DELETE_TOKEN.equals(row.getString(FIELD_WORK_TOKEN));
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
                IngestionRun.Trigger.parse(document.getString(FIELD_TRIGGER)),
                intOrZero(document, FIELD_DOCS_THROTTLED),
                toInstant(document.getDate(FIELD_RESUME_AFTER)),
                document.getString(FIELD_CHANGE_FEED),
                intOrZero(document, FIELD_CHANGES_SEEN),
                new MediaCounts(intOrZero(document, FIELD_MEDIA_SEGMENTS),
                        intOrZero(document, FIELD_MEDIA_COMPANION_FAILED), intOrZero(document, FIELD_MEDIA_SKIPPED),
                        intOrZero(document, FIELD_MEDIA_CAPTIONS_PENDING), intOrZero(document, FIELD_MEDIA_NATIVE_EMBEDS),
                        intOrZero(document, FIELD_MEDIA_CAPTION_CALLS)));
    }

    private static int intOrZero(Document document, String field) {
        return document.get(field) == null ? 0 : document.getInteger(field);
    }

    private static Instant toInstant(Date date) {
        return date == null ? null : date.toInstant();
    }
}
