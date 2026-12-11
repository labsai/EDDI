/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.mongo;

import ai.labs.eddi.modules.ingestion.ContentHashes;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore;
import ai.labs.eddi.modules.ingestion.files.IngestedFileIds;
import com.mongodb.MongoGridFSException;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.gridfs.GridFSBucket;
import com.mongodb.client.gridfs.GridFSBuckets;
import com.mongodb.client.gridfs.model.GridFSFile;
import com.mongodb.client.gridfs.model.GridFSUploadOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * MongoDB GridFS implementation of {@link IIngestedFileStore}.
 *
 * <p>
 * GridFS rather than a plain document because a document is capped at 16 MB and
 * an uploaded manual is routinely larger. The bucket is separate from the
 * conversation attachment bucket: these files belong to a knowledge base, they
 * outlive every conversation, and conversation erasure must not reach them.
 */
@ApplicationScoped
@DefaultBean
public class MongoIngestedFileStore implements IIngestedFileStore {

    static final String BUCKET_NAME = "rag_ingested_files";

    private static final String META_SOURCE_KEY = "sourceKey";
    private static final String META_FILE_ID = "fileId";
    private static final String META_MIME_TYPE = "mimeType";
    private static final String META_CONTENT_HASH = "contentHash";
    /**
     * Store-assigned, strictly increasing position of a copy among all copies,
     * taken from a counter in the database right after the copy is published. It —
     * never the writing instance's {@code uploadDate} — decides which copy is
     * newer.
     */
    private static final String META_SEQ = "seq";
    private static final String SEQ_FIELD = "metadata." + META_SEQ;
    private static final String COUNTER_ID = "ingestedFileSeq";
    /**
     * Set on a copy from the moment its bytes are written until it is published. A
     * staged copy is invisible to every read, listing and count. Publication is
     * followed at once by the number from the counter; should that fail, the copy
     * is deleted and the caller told, but it was listable for that moment. A copy
     * written before this marker existed has none and is visible.
     */
    private static final String META_STAGED = "staged";
    private static final String STAGED_FIELD = "metadata." + META_STAGED;
    private static final Bson NOT_STAGED = Filters.ne(STAGED_FIELD, true);
    /**
     * How long a copy may stay staged, or published without its sequence, before it
     * is taken for abandoned by a process that stopped between the two writes. The
     * writes follow each other within milliseconds; a day is far beyond any pause
     * and any clock skew between instances.
     */
    private static final long ABANDONED_AFTER_MILLIS = 86_400_000L;
    /** Steps reported to {@link #afterStep}. */
    protected static final String STEP_UPLOADED = "uploaded";
    protected static final String STEP_PUBLISHED = "published";
    private static final String VERSION_SEPARATOR = ":";
    /** The fields of a run row {@link MongoIngestionStateStore} writes. */
    private static final String RUN_ID = "runId";
    private static final String RUN_SOURCE_ID = "sourceId";
    private static final String RUN_STATUS = "status";
    private static final Bson ORDER = Sorts.ascending(SEQ_FIELD, "uploadDate", "_id");

    private final GridFSBucket bucket;
    private final MongoCollection<Document> files;
    private final MongoCollection<Document> counters;
    /** The ingestion runs, whose running row is a source's claim. */
    private final MongoCollection<Document> runs;

    @Inject
    public MongoIngestedFileStore(MongoDatabase database) {
        this.bucket = GridFSBuckets.create(database, BUCKET_NAME);
        this.files = database.getCollection(BUCKET_NAME + ".files");
        this.counters = database.getCollection(BUCKET_NAME + ".seq");
        this.runs = database.getCollection(MongoIngestionStateStore.RUNS_COLLECTION);
        // Every query here filters on these two. Without the index each one is a
        // collection scan of every file every knowledge base has ever been given.
        this.files.createIndex(
                Indexes.ascending("metadata." + META_SOURCE_KEY, "metadata." + META_FILE_ID),
                new IndexOptions().name("rag_ingested_files_source_file"));
    }

    @Override
    public StoredFile store(String sourceKey, String fileName, String mimeType, byte[] content) {
        String fileId = IngestedFileIds.forFileName(fileName);
        String hash = ContentHashes.sha256Bytes(content);
        Document metadata = new Document(META_SOURCE_KEY, sourceKey)
                .append(META_FILE_ID, fileId)
                .append(META_MIME_TYPE, mimeType)
                .append(META_CONTENT_HASH, hash)
                .append(META_STAGED, true);

        try {
            // What is already there is noted first, then the replacement is written,
            // then only those earlier copies are dropped. Writing first means a
            // failure in between leaves the previous file readable rather than
            // leaving the source with a document row and no bytes behind it; deleting
            // a snapshot rather than "everything that is not mine" means two uploads
            // of the same name racing leave a spare copy instead of leaving none.
            reclaimAbandoned(sourceKey, fileId);
            Set<ObjectId> previous = objectIdsOf(visibleByFileId(sourceKey, fileId));
            ObjectId copy = bucket.uploadFromStream(fileName, new ByteArrayInputStream(content),
                    new GridFSUploadOptions().metadata(metadata));
            long seq;
            try {
                seq = publish(copy);
            } catch (RuntimeException e) {
                // Not published means not stored: leave no copy the caller was told does not
                // exist.
                deleteIfPresent(copy);
                throw e;
            }
            previous.forEach(this::deleteIfPresent);
            return new StoredFile(fileId, sourceKey, fileName, mimeType, content.length, hash, Instant.now(),
                    versionOf(copy, seq));
        } catch (RuntimeException e) {
            throw new IngestedFileStoreException("Could not store uploaded file '" + fileName + "'", e);
        }
    }

    @Override
    public List<StoredFile> list(String sourceKey) {
        // Keyed by file id so a spare copy left by a racing re-upload is shown once,
        // as the operator's one file, rather than twice.
        Map<String, StoredFile> newestByFileId = new LinkedHashMap<>();
        try {
            for (GridFSFile file : bucket.find(Filters.and(Filters.eq("metadata." + META_SOURCE_KEY, sourceKey), NOT_STAGED))
                    // _id breaks the tie: three uploads inside one millisecond share
                    // an uploadDate, and an ambiguous sort makes the list order — and
                    // which copy counts as current — a coin toss.
                    .sort(ORDER)) {
                StoredFile stored = toStoredFile(file);
                newestByFileId.put(stored.fileId(), stored);
            }
        } catch (RuntimeException e) {
            throw new IngestedFileStoreException("Could not list uploaded files of source " + sourceKey, e);
        }
        return new ArrayList<>(newestByFileId.values());
    }

    @Override
    public Optional<StoredFile> find(String sourceKey, String fileId) {
        try {
            return Optional.ofNullable(newest(sourceKey, fileId)).map(MongoIngestedFileStore::toStoredFile);
        } catch (RuntimeException e) {
            throw new IngestedFileStoreException("Could not read uploaded file " + fileId, e);
        }
    }

    @Override
    public Optional<byte[]> load(String sourceKey, String fileId) {
        try {
            GridFSFile file = newest(sourceKey, fileId);
            if (file == null) {
                return Optional.empty();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bucket.downloadToStream(file.getObjectId(), out);
            return Optional.of(out.toByteArray());
        } catch (RuntimeException e) {
            throw new IngestedFileStoreException("Could not read uploaded file " + fileId, e);
        }
    }

    @Override
    public boolean delete(String sourceKey, String fileId) {
        boolean deleted = false;
        try {
            for (GridFSFile file : bucket.find(byFileId(sourceKey, fileId))) {
                deleted |= deleteIfPresent(file.getObjectId());
            }
        } catch (RuntimeException e) {
            throw new IngestedFileStoreException("Could not delete uploaded file " + fileId, e);
        }
        return deleted;
    }

    /**
     * The version is the GridFS copy's own {@code _id} and its store-assigned
     * sequence: every upload is a new copy under a new id, and an id is never
     * reused, so deleting by it can never take a replacement stored after
     * {@code listed} was read. Copies with a lower sequence — a spare one left by
     * two same-name uploads racing, which {@code listed} superseded — are deleted
     * first, so none of them becomes the current file once {@code listed} is gone;
     * then {@code listed} itself.
     *
     * <p>
     * The sequence is taken from a counter in the database just after a copy is
     * published, so a copy published after {@code listed} was read always has a
     * higher one, whatever clock the instance that wrote it runs on; ordering by
     * {@code uploadDate} could not promise that across instances.
     * </p>
     * <p>
     * A copy with no sequence that is not staged and was not published a moment ago
     * was written before sequences existed. Every sequenced copy is newer than it,
     * so deleting a sequenced version takes those too, and deleting a legacy
     * version takes the legacy copies sorting before it. A copy still being
     * uploaded is staged, hence never taken for a legacy one.
     */
    @Override
    public boolean deleteVersion(String sourceKey, StoredFile listed) {
        return deleteVersion(sourceKey, listed, () -> {
        });
    }

    /**
     * GridFS cannot make a delete conditional on a row of another collection, so
     * the claim is read — one indexed lookup — immediately before every copy this
     * call deletes (each spare, then the listed copy), never once up front. A claim
     * reaped in the one round trip between that read and its delete still costs one
     * copy at most, and only one the removal was entitled to delete a moment
     * earlier: the version check keeps every copy stored since the listing. The
     * stronger, atomic form is PostgreSQL's.
     */
    @Override
    public boolean deleteVersionUnderClaim(String sourceKey, StoredFile listed, String claimId) {
        if (claimId == null) {
            throw new IllegalArgumentException("A delete under a claim needs the claim's id");
        }
        return deleteVersion(sourceKey, listed, () -> {
            if (!claimHeld(sourceKey, claimId)) {
                throw new ClaimNotHeldException(sourceKey, claimId);
            }
        });
    }

    private boolean claimHeld(String sourceKey, String claimId) {
        try {
            // From the primary: a lagging secondary can still report a claim the primary
            // has reaped as RUNNING, and the answer fences a delete.
            return runs.withReadPreference(ReadPreference.primary())
                    .find(Filters.and(Filters.eq(RUN_ID, claimId), Filters.eq(RUN_SOURCE_ID, sourceKey),
                            Filters.eq(RUN_STATUS, "RUNNING")))
                    .first() != null;
        } catch (RuntimeException e) {
            throw new IngestedFileStoreException("Could not read the claim " + claimId + " of source " + sourceKey, e);
        }
    }

    /**
     * @param fence
     *            run immediately before each destructive step; throws to stop
     */
    private boolean deleteVersion(String sourceKey, StoredFile listed, Runnable fence) {
        if (listed == null || listed.version() == null) {
            return false;
        }
        String[] parts = listed.version().split(VERSION_SEPARATOR, 2);
        if (!ObjectId.isValid(parts[0])) {
            return false;
        }
        Long listedSeq = null;
        if (parts.length == 2) {
            try {
                listedSeq = Long.parseLong(parts[1]);
            } catch (NumberFormatException e) {
                return false;
            }
        }
        ObjectId target = new ObjectId(parts[0]);
        try {
            // The id alone names a copy of any source: it must be this source's, this
            // file's, before anything — it or a spare of it — is deleted.
            GridFSFile targetFile = bucket.find(Filters.and(Filters.eq("_id", target),
                    visibleByFileId(sourceKey, listed.fileId()))).first();
            if (targetFile == null) {
                return false;
            }
            Bson noSeq = settledWithoutSequence();
            if (listedSeq != null) {
                // The store's own number proves the copies below it superseded; a copy
                // without one predates sequences and is older than every sequenced copy.
                for (GridFSFile spare : bucket.find(Filters.and(visibleByFileId(sourceKey, listed.fileId()),
                        Filters.or(Filters.lt(SEQ_FIELD, listedSeq), noSeq))).into(new ArrayList<>())) {
                    fence.run();
                    deleteIfPresent(spare.getObjectId());
                }
            } else {
                // A listed legacy copy: only legacy copies sorting before it are provably
                // superseded. A copy being uploaded now is staged, so it is not mistaken
                // for one.
                for (GridFSFile older : bucket.find(Filters.and(visibleByFileId(sourceKey, listed.fileId()), noSeq))
                        .sort(ORDER).into(new ArrayList<>())) {
                    if (isOlder(older, targetFile)) {
                        fence.run();
                        deleteIfPresent(older.getObjectId());
                    }
                }
            }
            fence.run();
            return deleteIfPresent(target);
        } catch (ClaimNotHeldException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IngestedFileStoreException("Could not delete uploaded file " + listed.fileId(), e);
        }
    }

    private void deleteCopies(Iterable<GridFSFile> copies) {
        for (GridFSFile copy : copies) {
            deleteIfPresent(copy.getObjectId());
        }
    }

    /** The order {@link #ORDER} gives copies that carry no sequence. */
    private static boolean isOlder(GridFSFile candidate, GridFSFile reference) {
        int byDate = candidate.getUploadDate().compareTo(reference.getUploadDate());
        return byDate != 0 ? byDate < 0 : candidate.getObjectId().compareTo(reference.getObjectId()) < 0;
    }

    /**
     * Makes a completed copy visible and then gives it its place in the order.
     *
     * <p>
     * The two writes are one decision, taken in this order on purpose. The copy
     * becomes visible first; only then is the next number of a counter the database
     * owns taken and written onto it. A copy that became visible after a listing
     * was read therefore always takes a number above every number that listing
     * could show, so {@link #deleteVersion} can never mistake it for a superseded
     * spare. Taking the number first and publishing later would let an upload that
     * holds a low number publish after a higher one was listed, and be deleted as a
     * spare after it reported success. Between the two writes the copy has no
     * sequence and is not staged; {@link #deleteVersion} leaves such a copy alone
     * until {@link #ABANDONED_AFTER_MILLIS} have passed.
     * </p>
     */
    private long publish(ObjectId copy) {
        afterStep(STEP_UPLOADED, copy);
        if (files.updateOne(Filters.eq("_id", copy), Updates.set(STAGED_FIELD, false)).getMatchedCount() == 0) {
            throw new IllegalStateException("The uploaded copy vanished before it was published");
        }
        afterStep(STEP_PUBLISHED, copy);
        Document counter = counters.findOneAndUpdate(Filters.eq("_id", COUNTER_ID),
                new Document("$inc", new Document("value", 1L)),
                new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
        if (counter == null) {
            throw new IllegalStateException("The sequence counter did not answer");
        }
        long seq = ((Number) counter.get("value")).longValue();
        // No match: a delete removed the published copy in between. The upload was
        // stored and then removed, which is a valid order of two requests.
        files.updateOne(Filters.eq("_id", copy), Updates.set(SEQ_FIELD, seq));
        return seq;
    }

    /** Seam for tests to interleave another request; does nothing. */
    protected void afterStep(String step, ObjectId copy) {
    }

    /**
     * Deletes the staged copies of one file that an interrupted upload left behind,
     * staged for longer than {@link #ABANDONED_AFTER_MILLIS}. They are invisible,
     * so dropping them takes nothing a reader sees; a younger one may still be
     * committing and is left. A copy published without its number is not touched
     * here: it is visible, so it goes with the other earlier copies once a
     * replacement has been written.
     */
    private void reclaimAbandoned(String sourceKey, String fileId) {
        deleteCopies(bucket.find(Filters.and(byFileId(sourceKey, fileId), Filters.eq(STAGED_FIELD, true),
                abandonedBefore()))
                .into(new ArrayList<>()));
    }

    private static Bson abandonedBefore() {
        return Filters.lt("uploadDate", new Date(System.currentTimeMillis() - ABANDONED_AFTER_MILLIS));
    }

    /**
     * A copy that is visible without a sequence and so is older than every
     * sequenced one: written before sequences existed, or abandoned between its
     * publication and its sequence. One published a moment ago is not: it is not
     * yet ordered, so it is never taken for a superseded spare.
     */
    private static Bson settledWithoutSequence() {
        return Filters.and(Filters.exists(SEQ_FIELD, false),
                Filters.or(Filters.exists(STAGED_FIELD, false), abandonedBefore()));
    }

    private static String versionOf(ObjectId copy, Long seq) {
        return seq == null ? copy.toHexString() : copy.toHexString() + VERSION_SEPARATOR + seq;
    }
    /**
     * GridFS refuses to delete a file that is already gone, and two callers
     * removing the same copy is ordinary rather than exceptional — a replace racing
     * a delete. Reporting that as "could not store" would be a lie about an upload
     * that succeeded.
     */
    private boolean deleteIfPresent(ObjectId id) {
        try {
            bucket.delete(id);
            return true;
        } catch (MongoGridFSException e) {
            return false;
        }
    }

    @Override
    public long deleteAll(String sourceKey) {
        long deleted = 0;
        try {
            for (GridFSFile file : bucket.find(Filters.eq("metadata." + META_SOURCE_KEY, sourceKey))) {
                if (deleteIfPresent(file.getObjectId())) {
                    deleted++;
                }
            }
        } catch (RuntimeException e) {
            throw new IngestedFileStoreException("Could not delete the uploaded files of source " + sourceKey, e);
        }
        return deleted;
    }

    @Override
    public Usage usage(String sourceKey) {
        try {
            // Aggregated in the database: a source at its 500-file limit would
            // otherwise stream every file's metadata across the wire on every upload.
            // Grouped by file id first: a spare copy left by a racing re-upload is
            // one file to the operator, and counting it twice would push a source
            // over its own limit for reasons nobody can see.
            Document totals = files.aggregate(List.of(
                    new Document("$match", new Document("metadata." + META_SOURCE_KEY, sourceKey)
                            .append(STAGED_FIELD, new Document("$ne", true))),
                    new Document("$sort", new Document(SEQ_FIELD, 1).append("uploadDate", 1).append("_id", 1)),
                    new Document("$group", new Document("_id", "$metadata." + META_FILE_ID)
                            .append("length", new Document("$last", "$length"))),
                    new Document("$group", new Document("_id", null)
                            .append("fileCount", new Document("$sum", 1))
                            .append("totalBytes", new Document("$sum", "$length")))))
                    .first();
            if (totals == null) {
                return Usage.empty();
            }
            return new Usage(totals.getInteger("fileCount", 0), toLong(totals.get("totalBytes")));
        } catch (RuntimeException e) {
            throw new IngestedFileStoreException("Could not measure the uploaded files of source " + sourceKey, e);
        }
    }

    /** The current copy: the last one written wins. */
    private GridFSFile newest(String sourceKey, String fileId) {
        return bucket.find(visibleByFileId(sourceKey, fileId)).sort(Sorts.descending(SEQ_FIELD, "uploadDate", "_id")).first();
    }

    private Set<ObjectId> objectIdsOf(Bson filter) {
        return bucket.find(filter).into(new ArrayList<>()).stream()
                .map(GridFSFile::getObjectId)
                .collect(Collectors.toSet());
    }

    private static Bson visibleByFileId(String sourceKey, String fileId) {
        return Filters.and(byFileId(sourceKey, fileId), NOT_STAGED);
    }

    private static Bson byFileId(String sourceKey, String fileId) {
        return Filters.and(
                Filters.eq("metadata." + META_SOURCE_KEY, sourceKey),
                Filters.eq("metadata." + META_FILE_ID, fileId));
    }

    private static StoredFile toStoredFile(GridFSFile file) {
        Document metadata = file.getMetadata() == null ? new Document() : file.getMetadata();
        Date uploaded = file.getUploadDate();
        return new StoredFile(
                metadata.getString(META_FILE_ID),
                metadata.getString(META_SOURCE_KEY),
                file.getFilename(),
                metadata.getString(META_MIME_TYPE),
                file.getLength(),
                metadata.getString(META_CONTENT_HASH),
                uploaded == null ? Instant.EPOCH : uploaded.toInstant(),
                versionOf(file.getObjectId(), metadata.get(META_SEQ) instanceof Number n ? n.longValue() : null));
    }

    /**
     * {@code $sum} answers with whichever numeric type fits; the total is bytes.
     */
    private static long toLong(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }
}
