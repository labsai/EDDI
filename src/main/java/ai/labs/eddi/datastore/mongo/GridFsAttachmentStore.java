/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.attachments.AttachmentLockOrder;
import ai.labs.eddi.engine.attachments.AttachmentLockOrder.Lock;
import ai.labs.eddi.engine.attachments.AttachmentQuotas;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.Derivation.Kind;
import ai.labs.eddi.engine.attachments.DerivedBlobs;
import ai.labs.eddi.engine.attachments.DerivedCaps;
import ai.labs.eddi.engine.attachments.IAttachmentGrantMigration;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.attachments.LibraryStoreSupport;
import ai.labs.eddi.engine.attachments.MimeValidator;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.QuotaMode;
import ai.labs.eddi.engine.attachments.QuotaReservation;
import ai.labs.eddi.engine.attachments.TeamLibraryPolicy;
import ai.labs.eddi.engine.attachments.blob.BlobBackend;
import ai.labs.eddi.engine.attachments.blob.BlobBackendSelector;
import ai.labs.eddi.engine.attachments.blob.BlobKeys;
import ai.labs.eddi.engine.attachments.blob.BlobLocator;
import ai.labs.eddi.engine.attachments.blob.BlobMetrics;
import ai.labs.eddi.engine.attachments.blob.BlobStreams;
import ai.labs.eddi.engine.attachments.blob.StreamedUpload;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.MongoWriteException;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.gridfs.GridFSBucket;
import com.mongodb.client.gridfs.GridFSBuckets;
import com.mongodb.client.gridfs.model.GridFSFile;
import com.mongodb.client.gridfs.model.GridFSUploadOptions;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.bson.BsonNull;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.NoSuchFileException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * MongoDB GridFS implementation of {@link IAttachmentStore}.
 * <p>
 * Files are stored in the {@code attachments} GridFS bucket. The public
 * {@code storageRef} is a random UUID kept in the file metadata (not the raw
 * ObjectId), so references are unguessable; legacy blobs referenced by their
 * plain ObjectId hex still resolve.
 * <p>
 * <b>Grants</b> live in their own collection, {@value #GRANTS_COLLECTION}
 * ({@code storageRef, conversationId, createdAt}), keyed by the blob's
 * canonical reference. For one release they are also written to the legacy
 * {@code metadata.grants} array and read from both, so a node of the previous
 * release in a rolling upgrade still authorizes a grant made here, and the
 * reverse; {@code AttachmentGrantBackfill} copies the legacy array over.
 * Deleting a blob deletes the grants on it; deleting a conversation's
 * attachments also deletes the grants that conversation <em>held</em> on other
 * blobs, in both shapes.
 * <p>
 * <b>Lineage.</b> A derived blob is a file of the same bucket whose
 * {@code metadata.rootRef} names its root; its {@code conversationId},
 * {@code userId}, {@code tenantId}, {@code ownerScope} and {@code ownerKey} are
 * copied from the root when it is written, so the conversation cascade reaches
 * it and a grantee's erasure does not. A derived file is authorized on its
 * root's file. {@code ownerKey} absent (every file stored before it existed)
 * reads as {@code conversationId}.
 * <p>
 * <b>Quotas.</b> A GridFS upload is not one atomic write, so the quota check
 * and the upload run under a lease lock per quota scope — a document in
 * {@code attachments.quota_locks} keyed by conversation or user, inserted to
 * take the lock (a duplicate key means it is held) and deleted to release it. A
 * lock whose holder died is taken over once its lease has expired. The usage
 * itself is always counted from the blobs, so nothing can drift. A derived
 * write takes the root's source lock, from the same collection, after them.
 * <p>
 * <b>Reservations</b> ({@value #RESERVATIONS_COLLECTION}) hold quota for writes
 * in flight and count as usage of their buckets until they expire by the
 * server's {@code $$NOW}; a TTL index removes stragglers. They are written
 * under the same lease locks as an upload, and deleted with their conversation,
 * under its lock. A writer re-checks that it still holds its leases once its
 * write is visible, and takes the write back if one was taken over.
 * <p>
 * <b>Large files.</b> A streamed upload above
 * {@code eddi.attachments.max-size-bytes} keeps its bytes in a blob backend
 * ({@code gridfs}, its own {@code attachment_blobs} bucket); it is recorded as
 * an empty file of this bucket whose metadata names the locator and the size
 * ({@link #sizeOf}), so every query of the bucket sees it as before. A delete
 * of such a file records a tombstone in {@value #TOMBSTONES_COLLECTION} before
 * the file goes, then deletes the object; an upload records an intent tombstone
 * before its first byte. See {@link #sweepTombstones}.
 *
 * @since 6.0.0
 */
@ApplicationScoped
@DefaultBean
public class GridFsAttachmentStore implements IAttachmentStore, IAttachmentGrantMigration {

    private static final Logger LOGGER = Logger.getLogger(GridFsAttachmentStore.class);
    private static final String BUCKET_NAME = "attachments";
    private static final String META_CONVERSATION_ID = "conversationId";
    private static final String META_STORAGE_REF = "storageRef";
    private static final String META_MIME_TYPE = "mimeType";
    private static final String META_GRANTS = "grants";
    private static final String META_USER_ID = "userId";
    private static final String META_TENANT_ID = "tenantId";
    static final String META_OWNER_SCOPE = "ownerScope";
    static final String META_OWNER_KEY = "ownerKey";
    static final String META_ROOT_REF = "rootRef";
    static final String META_PARENT_REF = "parentRef";
    static final String META_KIND = "kind";
    static final String META_UNIT_ID = "unitId";
    static final String META_PAGE = "page";
    static final String META_SHA256 = "sha256";
    static final String META_PAGE_COUNT = "pageCount";
    static final String META_LAST_ACCESSED_AT = "lastAccessedAt";
    static final String META_SIZE_BYTES = "sizeBytes";
    /**
     * Where a file's bytes live when they are not in the bucket: the backend and
     * key of a {@link BlobLocator}. Such a file is stored empty, and
     * {@value #META_SIZE_BYTES} is its size.
     */
    static final String META_BLOB_BACKEND = "blobBackend";
    static final String META_BLOB_KEY = "blobKey";
    /**
     * The {@link QuotaMode} of a streamed upload; absent for
     * {@link QuotaMode#STANDARD}.
     */
    static final String META_QUOTA_MODE = "quotaMode";
    /**
     * A library document's own fields, on its root file; absent on every
     * conversation-owned file. {@value #META_LAST_ACCESSED_AT} is its last access,
     * from which retention counts.
     */
    static final String META_LIBRARY_TITLE = "libraryTitle";
    static final String META_LIBRARY_SLUG = "librarySlug";
    static final String META_AGENT_SCOPE = "agentScope";
    static final String META_CONTRIBUTED_BY = "contributedBy";
    static final String META_SAVED_AT = "savedAt";
    static final String META_REMOVED_AT = "removedAt";
    static final String META_RETENTION_DAYS = "retentionDays";
    /** Who confirmed a team add that needed a mandatory approval. */
    static final String META_APPROVED_BY = "approvedBy";
    /** The user an administrator confirmed a team add for. */
    static final String META_ON_BEHALF_OF = "onBehalfOf";
    /**
     * On a team document only, from the move of its root until the rest of the team
     * add is done: the owner key it moved from. See {@link #unfinishedTeamAdd}.
     */
    static final String META_UNFINISHED_ADD_FROM = "unfinishedAddFrom";
    /** The scopes of a library owner, as stored. */
    private static final List<String> LIBRARY_SCOPES = List.of(OwnerScope.USER.name(), OwnerScope.TEAM.name());
    /**
     * Owned by a conversation: no owner scope recorded (every file stored before it
     * existed) or {@code CONVERSATION}. {@code $nin} matches a missing field.
     */
    private static final Bson CONVERSATION_OWNED = Filters.nin("metadata." + META_OWNER_SCOPE, LIBRARY_SCOPES);
    private static final Bson LIBRARY_OWNED = Filters.in("metadata." + META_OWNER_SCOPE, LIBRARY_SCOPES);
    private static final String LIBRARY_DELETE_DENIED = "Delete denied: this is a library document; library documents are removed through the library";
    /**
     * How often a derived write starts over when its root changed owner meanwhile.
     */
    static final int OWNER_CHANGE_ATTEMPTS = 3;
    static final String LOCKS_COLLECTION = BUCKET_NAME + ".quota_locks";
    static final String GRANTS_COLLECTION = "attachment_grants";
    static final String GRANT_STORAGE_REF = "storageRef";
    static final String GRANT_CONVERSATION_ID = "conversationId";
    static final String GRANT_CREATED_AT = "createdAt";
    static final String BACKFILL_COLLECTION = "attachment_grants_backfill";
    static final String RESERVATIONS_COLLECTION = "attachment_reservations";
    static final String RESERVATION_OWNER_KEY = "ownerKey";
    static final String RESERVATION_BYTES = "bytes";
    static final String RESERVATION_COUNT = "count";
    static final String RESERVATION_EXPIRES_AT = "expiresAt";
    static final String RESERVATION_CREATED_AT = "createdAt";
    static final String RESERVATION_QUOTA_MODE = "quotaMode";
    /**
     * Backend objects waiting to be removed: of a deleted file whose backend could
     * not delete its bytes (due at once), or of an upload in flight (due once its
     * reservation could no longer be converted). See {@link #sweepTombstones}.
     */
    static final String TOMBSTONES_COLLECTION = "attachment_blob_tombstones";
    static final String TOMBSTONE_BACKEND = "backend";
    static final String TOMBSTONE_KEY = "key";
    static final String TOMBSTONE_OWNER_KEY = "ownerKey";
    static final String TOMBSTONE_NOT_BEFORE = "notBefore";
    static final String TOMBSTONE_ATTEMPTS = "attempts";
    static final String TOMBSTONE_CREATED_AT = "createdAt";
    static final String TOMBSTONE_CLAIMED_UNTIL = "claimedUntil";
    /**
     * Set to {@value #KIND_RETIREMENT} on the tombstone of a file being deleted;
     * absent on an upload's intent tombstone. The sweep drops an intent tombstone
     * whose object a file references (the upload completed) but keeps a retirement
     * one until the file is gone and the bytes are deleted.
     */
    static final String TOMBSTONE_KIND = "kind";
    static final String KIND_RETIREMENT = "retirement";
    /** How long a sweep holds a tombstone it is working on. */
    static final Duration TOMBSTONE_CLAIM = Duration.ofMinutes(5);
    /** How long past its reservation an upload's intent tombstone waits. */
    static final Duration INTENT_GRACE = Duration.ofMinutes(1);
    /** The tombstones a delete or a streamed upload retries on its way out. */
    static final int TOMBSTONE_SWEEP_BATCH = 5;
    /** A reservation that has not expired, by the database's clock. */
    private static final Bson LIVE_RESERVATION = Filters.expr(new Document("$gt", List.of("$" + RESERVATION_EXPIRES_AT, "$$NOW")));
    private static final Bson EXPIRED_RESERVATION = Filters.expr(new Document("$lte", List.of("$" + RESERVATION_EXPIRES_AT, "$$NOW")));
    private static final String BACKFILL_CURSOR = "cursor";
    /**
     * How long a quota lock is held at most before another upload may take it over.
     */
    static final long LOCK_LEASE_MILLIS = 60_000;
    private static final String SOURCE_LOCK_KEY_PREFIX = "source:";
    /** How long an upload waits for a quota lock before giving up. */
    static final long LOCK_WAIT_MILLIS = 15_000;
    private static final long LOCK_POLL_MILLIS = 25;
    static final long INDEX_TIMEOUT_SECONDS = 10;
    /** How often an erasure scans again after losing its lock's lease part way. */
    static final int ERASURE_SCAN_ATTEMPTS = 3;
    /** Matches roots only: a file with no {@code metadata.rootRef}. */
    private static final Bson ROOTS_ONLY = Filters.eq("metadata." + META_ROOT_REF, null);

    private final GridFSBucket gridFSBucket;
    /**
     * The same bucket, read from the PRIMARY, for the two reads that must see every
     * upload already committed: the quota usage and the erasure sweep. The client
     * default is primary too ({@code PersistenceModule}); this stays explicit
     * because the plain bucket once read {@code nearest}, where a lagging secondary
     * undercounted the uploads a quota had admitted, and left committed blobs out
     * of a conversation's erasure while its discovery records were deleted.
     */
    private final GridFSBucket primaryReadBucket;
    private final MongoCollection<Document> filesCollection;
    /**
     * The bucket's chunks. A file is deleted chunks first, then its document (the
     * driver's own delete goes the other way): a failure part way then leaves the
     * document, so a retry still finds the file and finishes it.
     */
    private final MongoCollection<Document> chunksCollection;
    /**
     * Read from the PRIMARY: {@link #holdsAll} must see a lease another writer took
     * over, and a lagging secondary would still show this writer's token.
     */
    private final MongoCollection<Document> locksCollection;
    /**
     * Read from the PRIMARY, like the quota usage: a member's first read follows
     * the grant that admitted it by milliseconds, and a lagging secondary would
     * refuse it.
     */
    private final MongoCollection<Document> grantsCollection;
    /** The backfill's cursor, kept across starts. */
    private final MongoCollection<Document> backfillCollection;
    /**
     * Quota held by writes in flight, read from the PRIMARY: it is part of every
     * usage count.
     */
    private final MongoCollection<Document> reservationsCollection;
    /** Read from the PRIMARY, like the reservations. */
    private final MongoCollection<Document> tombstonesCollection;

    @ConfigProperty(name = "eddi.attachments.max-size-bytes", defaultValue = "20971520") // 20 MB
    long maxSizeBytes;

    @ConfigProperty(name = "eddi.attachments.max-per-conversation", defaultValue = "50")
    long maxPerConversation;

    @ConfigProperty(name = "eddi.attachments.max-total-bytes-per-conversation", defaultValue = "104857600") // 100 MB
    long maxTotalBytesPerConversation;

    @ConfigProperty(name = "eddi.attachments.max-per-user", defaultValue = "500")
    long maxPerUser;

    @ConfigProperty(name = "eddi.attachments.max-total-bytes-per-user", defaultValue = "1073741824")
    long maxTotalBytesPerUser;

    @ConfigProperty(name = "eddi.attachments.derived.max-per-source", defaultValue = "" + DerivedCaps.DEFAULT_MAX_PER_SOURCE)
    long derivedMaxPerSource = DerivedCaps.DEFAULT_MAX_PER_SOURCE;

    @ConfigProperty(name = "eddi.attachments.derived.max-total-bytes-per-source",
                    defaultValue = "" + DerivedCaps.DEFAULT_MAX_TOTAL_BYTES_PER_SOURCE)
    long derivedMaxTotalBytesPerSource = DerivedCaps.DEFAULT_MAX_TOTAL_BYTES_PER_SOURCE;

    @ConfigProperty(name = "eddi.attachments.derived.max-slices-per-source", defaultValue = "" + DerivedCaps.DEFAULT_MAX_SLICES_PER_SOURCE)
    long derivedMaxSlicesPerSource = DerivedCaps.DEFAULT_MAX_SLICES_PER_SOURCE;

    @ConfigProperty(name = "eddi.attachments.derived.max-slice-bytes-per-source",
                    defaultValue = "" + DerivedCaps.DEFAULT_MAX_SLICE_BYTES_PER_SOURCE)
    long derivedMaxSliceBytesPerSource = DerivedCaps.DEFAULT_MAX_SLICE_BYTES_PER_SOURCE;

    @ConfigProperty(name = "eddi.attachments.derived.max-text-bytes-per-source",
                    defaultValue = "" + DerivedCaps.DEFAULT_MAX_TEXT_BYTES_PER_SOURCE)
    long derivedMaxTextBytesPerSource = DerivedCaps.DEFAULT_MAX_TEXT_BYTES_PER_SOURCE;

    @ConfigProperty(name = "eddi.documents.library.max-per-user", defaultValue = "" + LibraryStoreSupport.DEFAULT_MAX_PER_USER)
    long libraryMaxPerUser = LibraryStoreSupport.DEFAULT_MAX_PER_USER;

    @ConfigProperty(name = "eddi.documents.library.max-total-bytes-per-user",
                    defaultValue = "" + LibraryStoreSupport.DEFAULT_MAX_TOTAL_BYTES_PER_USER)
    long libraryMaxTotalBytesPerUser = LibraryStoreSupport.DEFAULT_MAX_TOTAL_BYTES_PER_USER;

    @ConfigProperty(name = "eddi.documents.library.retention-days", defaultValue = "" + LibraryStoreSupport.DEFAULT_RETENTION_DAYS)
    int libraryRetentionDays = LibraryStoreSupport.DEFAULT_RETENTION_DAYS;

    @ConfigProperty(name = "eddi.documents.library.max-grants-per-document",
                    defaultValue = "" + LibraryStoreSupport.DEFAULT_MAX_GRANTS_PER_DOCUMENT)
    int libraryMaxGrantsPerDocument = LibraryStoreSupport.DEFAULT_MAX_GRANTS_PER_DOCUMENT;

    @ConfigProperty(name = "eddi.documents.team-library.max-per-team", defaultValue = "" + LibraryStoreSupport.DEFAULT_MAX_PER_TEAM)
    long teamLibraryMaxPerTeam = LibraryStoreSupport.DEFAULT_MAX_PER_TEAM;

    @ConfigProperty(name = "eddi.documents.team-library.max-total-bytes-per-team",
                    defaultValue = "" + LibraryStoreSupport.DEFAULT_MAX_TOTAL_BYTES_PER_TEAM)
    long teamLibraryMaxTotalBytesPerTeam = LibraryStoreSupport.DEFAULT_MAX_TOTAL_BYTES_PER_TEAM;

    /**
     * A team's own settings, which tighten its quota; {@code null} outside CDI
     * (tests).
     */
    @Inject
    Instance<TeamLibraryPolicy> teamLibraryPolicy;

    /**
     * The longest a streamed upload may take: the reservation the store takes for
     * one lasts this long.
     */
    @ConfigProperty(name = "eddi.attachments.blob.upload-ttl-seconds", defaultValue = "3600")
    long uploadTtlSeconds = 3600;

    /**
     * Where large blobs go; {@code null} outside CDI (tests), which stores none.
     */
    @Inject
    BlobBackendSelector blobBackends;

    /** Announces deleted roots; {@code null} outside CDI (tests). */
    @Inject
    Event<AttachmentRootDeleted> rootDeletedEvent;

    /** Announces roots that changed owner; {@code null} outside CDI (tests). */
    @Inject
    Event<AttachmentOwnerChanged> ownerChangedEvent;

    /** {@code null} outside CDI (tests). */
    @Inject
    MeterRegistry meterRegistry;

    @Inject
    public GridFsAttachmentStore(MongoDatabase database) {
        this.gridFSBucket = GridFSBuckets.create(database, BUCKET_NAME);
        this.primaryReadBucket = gridFSBucket.withReadPreference(ReadPreference.primary());
        this.filesCollection = database.getCollection(BUCKET_NAME + ".files");
        this.chunksCollection = database.getCollection(BUCKET_NAME + ".chunks");
        this.locksCollection = database.getCollection(LOCKS_COLLECTION).withReadPreference(ReadPreference.primary());
        this.grantsCollection = database.getCollection(GRANTS_COLLECTION).withReadPreference(ReadPreference.primary());
        this.backfillCollection = database.getCollection(BACKFILL_COLLECTION).withReadPreference(ReadPreference.primary());
        this.reservationsCollection = database.getCollection(RESERVATIONS_COLLECTION).withReadPreference(ReadPreference.primary());
        this.tombstonesCollection = database.getCollection(TOMBSTONES_COLLECTION).withReadPreference(ReadPreference.primary());
    }

    /**
     * The reservation indexes, within a budget of their own; called at startup by
     * {@link GridFsIndexInitializer}. A TTL index on the expiry removes what no
     * reserve swept — only a backstop: usage filters on the expiry itself, since
     * the TTL monitor runs about once a minute.
     */
    public void ensureReservationIndexes() {
        ensureReservationIndexes(reservationsCollection, System.nanoTime() + TimeUnit.SECONDS.toNanos(INDEX_TIMEOUT_SECONDS), System::nanoTime);
    }

    static void ensureReservationIndexes(MongoCollection<Document> reservations, long deadlineNanos, LongSupplier nanoClock) {
        List<Map.Entry<Bson, IndexOptions>> indexes = List.of(
                Map.entry(Indexes.ascending(RESERVATION_EXPIRES_AT), new IndexOptions().expireAfter(0L, TimeUnit.SECONDS)),
                Map.entry(Indexes.ascending(META_CONVERSATION_ID), new IndexOptions()),
                Map.entry(Indexes.ascending(META_USER_ID), new IndexOptions()));
        for (Map.Entry<Bson, IndexOptions> index : indexes) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoClock.getAsLong());
            if (remainingMillis <= 0) {
                LOGGER.warn("Ran out of time creating the attachment reservation indexes; reservation lookups fall back to a scan");
                return;
            }
            try {
                reservations.withTimeout(remainingMillis, TimeUnit.MILLISECONDS).createIndex(index.getKey(), index.getValue());
            } catch (MongoTimeoutException e) {
                LOGGER.warnf("Timed out creating an attachment reservation index; reservation lookups fall back to a scan: %s",
                        sanitize(e.getMessage()));
                return;
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not create an attachment reservation index; reservation lookups fall back to a scan: %s",
                        sanitize(e.getMessage()));
            }
        }
    }

    /**
     * Creates the metadata indexes within one {@link #INDEX_TIMEOUT_SECONDS} budget
     * for the whole pass, so an unreachable database delays startup by that much at
     * most rather than by one timeout per index. Called once at startup by
     * {@link GridFsIndexInitializer}, not from the constructor: the bean is created
     * on first use, which put a blocking index build on the first attachment
     * request.
     */
    public void ensureIndexes() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(INDEX_TIMEOUT_SECONDS);
        ensureIndexes(filesCollection, deadline, System::nanoTime);
        ensureGrantIndexes(grantsCollection, deadline, System::nanoTime);
    }

    /**
     * The lineage indexes, within a budget of their own; called at startup by
     * {@link GridFsIndexInitializer} after {@link #ensureIndexes()}.
     */
    public void ensureLineageIndexes() {
        ensureLineageIndexes(filesCollection, System.nanoTime() + TimeUnit.SECONDS.toNanos(INDEX_TIMEOUT_SECONDS), System::nanoTime);
    }

    /**
     * The library indexes, within a budget of their own; called at startup by
     * {@link GridFsIndexInitializer}.
     */
    public void ensureLibraryIndexes() {
        ensureLibraryIndexes(filesCollection, System.nanoTime() + TimeUnit.SECONDS.toNanos(INDEX_TIMEOUT_SECONDS), System::nanoTime);
    }

    /**
     * The library listings and the reaper's scans, on {@code (ownerKey,
     * lastAccessedAt)} and {@code (ownerKey, removedAt)}, and the slug check on
     * {@code (ownerKey, librarySlug)} — partial on library roots (a library owner
     * scope and a {@code savedAt}), which every owner-keyed query names, so they
     * hold library roots only and serve those queries. The reaper's scans
     * ({@code expired}, {@code removedBefore}) name no owner and scan the library
     * roots. Slug uniqueness itself runs under the library's bucket lock. A failure
     * is logged, as for the other indexes.
     */
    static void ensureLibraryIndexes(MongoCollection<Document> filesCollection, long deadlineNanos, LongSupplier nanoClock) {
        String ownerKey = "metadata." + META_OWNER_KEY;
        Bson libraryRoots = Filters.and(Filters.exists("metadata." + META_SAVED_AT), Filters.in("metadata." + META_OWNER_SCOPE, LIBRARY_SCOPES));
        List<Map.Entry<Bson, IndexOptions>> indexes = List.of(
                Map.entry(Indexes.ascending(ownerKey, "metadata." + META_LAST_ACCESSED_AT),
                        new IndexOptions().partialFilterExpression(libraryRoots)),
                Map.entry(Indexes.ascending(ownerKey, "metadata." + META_REMOVED_AT), new IndexOptions().partialFilterExpression(libraryRoots)),
                Map.entry(Indexes.ascending(ownerKey, "metadata." + META_LIBRARY_SLUG), new IndexOptions().partialFilterExpression(libraryRoots)));
        for (Map.Entry<Bson, IndexOptions> index : indexes) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoClock.getAsLong());
            if (remainingMillis <= 0) {
                LOGGER.warn("Ran out of time creating the attachment library indexes; library lookups fall back to a scan");
                return;
            }
            try {
                filesCollection.withTimeout(remainingMillis, TimeUnit.MILLISECONDS).createIndex(index.getKey(), index.getValue());
            } catch (MongoTimeoutException e) {
                LOGGER.warnf("Timed out creating an attachment library index; library lookups fall back to a scan: %s", sanitize(e.getMessage()));
                return;
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not create an attachment library index; library lookups fall back to a scan: %s", sanitize(e.getMessage()));
            }
        }
    }

    /**
     * The lineage lookups ({@code findDerived}, {@code listDerived}, the cascade)
     * on {@code (rootRef, kind, unitId)}, and the dedup backstop: unique on
     * {@code (ownerKey, rootRef, sha256)} for derived files only. Dedup itself runs
     * under the source lock and does not rely on the unique index. A failure is
     * logged, as for the metadata indexes.
     */
    static void ensureLineageIndexes(MongoCollection<Document> filesCollection, long deadlineNanos, LongSupplier nanoClock) {
        String root = "metadata." + META_ROOT_REF;
        List<Map.Entry<Bson, IndexOptions>> indexes = List.of(
                Map.entry(Indexes.ascending(root, "metadata." + META_KIND, "metadata." + META_UNIT_ID), new IndexOptions()),
                Map.entry(Indexes.ascending("metadata." + META_OWNER_KEY, root, "metadata." + META_SHA256),
                        new IndexOptions().unique(true).partialFilterExpression(Filters.exists(root))));
        for (Map.Entry<Bson, IndexOptions> index : indexes) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoClock.getAsLong());
            if (remainingMillis <= 0) {
                LOGGER.warn("Ran out of time creating the attachment lineage indexes; lineage lookups fall back to a scan");
                return;
            }
            try {
                filesCollection.withTimeout(remainingMillis, TimeUnit.MILLISECONDS).createIndex(index.getKey(), index.getValue());
            } catch (MongoTimeoutException e) {
                LOGGER.warnf("Timed out creating an attachment lineage index; lineage lookups fall back to a scan: %s", sanitize(e.getMessage()));
                return;
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not create an attachment lineage index; lineage lookups fall back to a scan: %s", sanitize(e.getMessage()));
            }
        }
    }

    /**
     * The grant indexes, within what is left of the same budget: a unique one on
     * {@code (storageRef, conversationId)} — every authorization and the idempotent
     * grant — and one on {@code conversationId}, for listing and for pruning the
     * grants a deleted conversation held. A failure is logged, as for the metadata
     * indexes; nothing here relies on the unique index for correctness.
     */
    static void ensureGrantIndexes(MongoCollection<Document> grantsCollection, long deadlineNanos, LongSupplier nanoClock) {
        List<Map.Entry<Bson, IndexOptions>> indexes = List.of(
                Map.entry(Indexes.ascending(GRANT_STORAGE_REF, GRANT_CONVERSATION_ID), new IndexOptions().unique(true)),
                Map.entry(Indexes.ascending(GRANT_CONVERSATION_ID), new IndexOptions()));
        for (Map.Entry<Bson, IndexOptions> index : indexes) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoClock.getAsLong());
            if (remainingMillis <= 0) {
                LOGGER.warn("Ran out of time creating the attachment grant indexes; grant lookups fall back to a scan");
                return;
            }
            try {
                grantsCollection.withTimeout(remainingMillis, TimeUnit.MILLISECONDS).createIndex(index.getKey(), index.getValue());
            } catch (MongoTimeoutException e) {
                LOGGER.warnf("Timed out creating an attachment grant index; grant lookups fall back to a scan: %s", sanitize(e.getMessage()));
                return;
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not create an attachment grant index; grant lookups fall back to a scan: %s", sanitize(e.getMessage()));
            }
        }
    }

    /**
     * Indexes every metadata field a query here filters on, all before one shared
     * deadline.
     * <p>
     * GridFS indexes only {@code filename} and {@code uploadDate} by itself, so
     * resolving a {@code storageRef} (every load, grant and delete), the quota
     * check on every upload, listing a conversation's attachments and GDPR's
     * per-conversation delete were all full scans of {@code attachments.files},
     * growing with every attachment anyone ever uploaded.
     * <p>
     * None is unique: blobs stored before {@code storageRef} existed have none, and
     * a unique index would refuse to build over them. A failure is logged, not
     * thrown — an index is an optimisation, and a deployment whose database user
     * may not create one must still start. A refusal moves on to the next index; a
     * timeout ends the pass, since the next call would only wait on the same
     * unreachable server. Each call gets what is left of the budget, not a fresh
     * one — {@code withTimeout} bounds a single operation.
     *
     * @param deadlineNanos
     *            the {@code nanoClock} reading by which the whole pass must be done
     */
    static void ensureIndexes(MongoCollection<Document> filesCollection, long deadlineNanos, LongSupplier nanoClock) {
        for (String field : List.of(META_STORAGE_REF, META_CONVERSATION_ID, META_GRANTS, META_USER_ID)) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoClock.getAsLong());
            if (remainingMillis <= 0) {
                LOGGER.warnf("Ran out of time creating the attachments metadata indexes, from metadata.%s on; attachment lookups fall back to a scan",
                        field);
                return;
            }
            try {
                filesCollection.withTimeout(remainingMillis, TimeUnit.MILLISECONDS).createIndex(Indexes.ascending("metadata." + field));
            } catch (MongoTimeoutException e) {
                LOGGER.warnf("Timed out creating the index on attachments metadata.%s; skipping the rest, attachment lookups fall back to a scan: %s",
                        field, sanitize(e.getMessage()));
                return;
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not create the index on attachments metadata.%s; attachment lookups fall back to a scan: %s",
                        field, sanitize(e.getMessage()));
            }
        }
    }

    @Override
    public Attachment store(byte[] bytes, String declaredMime, String filename,
                            String conversationId, String tenantId, String userId)
            throws AttachmentStoreException {

        if (bytes == null || bytes.length == 0) {
            throw new AttachmentRejectedException("Attachment data is empty");
        }
        if (bytes.length > maxSizeBytes) {
            throw new AttachmentRejectedException(
                    "Attachment exceeds max size: %d bytes (limit: %d)".formatted(bytes.length, maxSizeBytes));
        }

        // MIME validation
        String detectedMime = MimeValidator.detectMime(bytes);
        if (!MimeValidator.isCompatibleContent(declaredMime, bytes)) {
            throw new AttachmentRejectedException(
                    "MIME type mismatch: declared='%s', detected='%s'".formatted(declaredMime, detectedMime));
        }

        String resolvedMime = MimeValidator.normalize(declaredMime != null ? declaredMime : detectedMime);
        String storageRef = UUID.randomUUID().toString();

        Document metadata = new Document()
                .append(META_CONVERSATION_ID, conversationId)
                .append(META_TENANT_ID, tenantId)
                .append(META_MIME_TYPE, resolvedMime)
                .append("sizeBytes", (long) bytes.length)
                .append(META_STORAGE_REF, storageRef)
                .append(META_GRANTS, new ArrayList<String>())
                .append(META_OWNER_SCOPE, OwnerScope.CONVERSATION.name())
                .append(META_OWNER_KEY, conversationId);
        if (userId != null) {
            metadata.append(META_USER_ID, userId);
        }

        GridFSUploadOptions options = new GridFSUploadOptions().metadata(metadata);

        boolean conversationQuota = maxPerConversation > 0 || maxTotalBytesPerConversation > 0;
        boolean userQuota = userId != null && (maxPerUser > 0 || maxTotalBytesPerUser > 0);
        // Conversation first, then user: every upload takes them in this order, so two
        // uploads can never wait on each other in a cycle.
        List<String[]> held = new ArrayList<>();
        try {
            lockAll(bucketLocks(conversationQuota ? conversationId : null, userQuota ? userId : null), held);
            if (conversationQuota) {
                AttachmentQuotas.checkUsage(AttachmentQuotaExceededException.SCOPE_CONVERSATION, usage(META_CONVERSATION_ID, conversationId),
                        bytes.length, maxPerConversation, maxTotalBytesPerConversation);
            }
            if (userQuota) {
                AttachmentQuotas.checkUsage(AttachmentQuotaExceededException.SCOPE_USER, usage(META_USER_ID, userId), bytes.length, maxPerUser,
                        maxTotalBytesPerUser);
            }
            ObjectId uploaded = gridFSBucket.uploadFromStream(
                    filename != null ? filename : "unnamed",
                    new ByteArrayInputStream(bytes),
                    options);
            // Still the holder of every lock it checked the quotas under? An upload that
            // stalled past its lease may have been taken over by another writer, which
            // then checked the quotas without this blob; it must not stay. Checked after
            // the blob is visible, as in storeDerived: a writer that took a lock over
            // before it saw this blob is detected here, one that took it over later
            // counts it.
            if (!holdsAll(held)) {
                deleteIfPresent(uploaded);
                throw new AttachmentBusyException("Too many concurrent uploads for this conversation. Please retry.");
            }
        } finally {
            releaseAll(held);
        }

        LOGGER.debugf("Stored attachment '%s' (%s, %d bytes) for conversation '%s' → GridFS %s",
                sanitize(filename), resolvedMime, bytes.length, sanitize(conversationId), storageRef);

        return new Attachment(storageRef, filename, resolvedMime, bytes.length, conversationId);
    }

    private void releaseAll(List<String[]> held) {
        for (int i = held.size() - 1; i >= 0; i--) {
            releaseLock(held.get(i)[0], held.get(i)[1]);
        }
    }

    // ---------------------------------------------------------------- streaming

    @Override
    public Attachment store(InputStream in, long declaredLength, String declaredMime, String filename, String conversationId,
                            String tenantId, String userId, String reservationId, QuotaMode quotaMode)
            throws AttachmentStoreException {
        if (quotaMode == null) {
            throw new IllegalArgumentException("A streamed upload needs a quota mode");
        }
        if (quotaMode == QuotaMode.LARGE_PER_USER && userId == null) {
            throw new IllegalArgumentException("A large upload counts against its user, so it needs one");
        }
        if (in == null || declaredLength < 1) {
            throw new AttachmentRejectedException("Attachment data is empty");
        }
        boolean inline = declaredLength <= maxSizeBytes;
        if (!inline && quotaMode == QuotaMode.STANDARD) {
            throw new AttachmentRejectedException(
                    "Attachment exceeds max size: %d bytes (limit: %d)".formatted(declaredLength, maxSizeBytes));
        }
        if (!inline && blobBackends == null) {
            throw new AttachmentStoreException("No blob backend is configured for large attachments");
        }
        // The quota is held from before the first byte until the blob is recorded.
        QuotaReservation reservation = reservationId != null
                ? requireCovering(reservationId, conversationId, userId, declaredLength, quotaMode)
                : reserve(new OwnerRef(OwnerScope.CONVERSATION, conversationId, userId), conversationId, userId, declaredLength, 1,
                        uploadTtl(), quotaMode);
        boolean stored = false;
        try {
            StreamedUpload upload = StreamedUpload.begin(in, declaredLength, declaredMime);
            Attachment attachment = inline
                    ? storeStreamedInline(upload, filename, conversationId, tenantId, userId, reservation, quotaMode)
                    : storeStreamedInBackend(upload, filename, conversationId, tenantId, userId, reservation, quotaMode);
            stored = true;
            LOGGER.debugf("Stored streamed attachment '%s' (%s, %d bytes, %s) for conversation '%s'", sanitize(filename),
                    attachment.mimeType(), declaredLength, inline ? "inline" : "in its blob backend", sanitize(conversationId));
            return attachment;
        } finally {
            if (!stored) {
                // Used up either way: converted above, or given back here. A failed release
                // never replaces the upload's own exception and never skips the sweep below:
                // the reservation expires by itself.
                try {
                    release(reservation.id());
                } catch (RuntimeException releaseFailure) {
                    LOGGER.warnf(releaseFailure, "Could not release attachment quota reservation %s; it expires on its own",
                            reservation.id());
                }
            }
            sweepTombstonesQuietly();
        }
    }

    private Duration uploadTtl() {
        return Duration.ofSeconds(Math.max(1, Math.min(uploadTtlSeconds, QuotaReservation.MAX_TTL.toSeconds())));
    }

    /**
     * A caller's reservation, if it can cover this upload: live, of this
     * conversation, user and quota mode, and holding at least its bytes and one
     * file. Checked before the first byte is read.
     */
    private QuotaReservation requireCovering(String reservationId, String conversationId, String userId, long bytes, QuotaMode mode)
            throws AttachmentStoreException {
        Document live = reservationsCollection.find(Filters.and(Filters.eq("_id", reservationId), LIVE_RESERVATION,
                Filters.eq(META_CONVERSATION_ID, conversationId), Filters.eq(META_USER_ID, userId),
                Filters.eq(RESERVATION_QUOTA_MODE, mode.stored()))).first();
        if (live == null) {
            throw new AttachmentQuotaExceededException(AttachmentQuotaExceededException.SCOPE_RESERVATION,
                    "No live quota reservation of this conversation, user and quota mode covers this upload. Please retry.");
        }
        long reserved = ((Number) live.get(RESERVATION_BYTES)).longValue();
        int count = ((Number) live.get(RESERVATION_COUNT)).intValue();
        if (reserved < bytes || count < 1) {
            throw new AttachmentQuotaExceededException(AttachmentQuotaExceededException.SCOPE_RESERVATION,
                    "The upload (%d bytes) is larger than the %d bytes reserved for it".formatted(bytes, reserved));
        }
        return new QuotaReservation(reservationId, live.getString(RESERVATION_OWNER_KEY), reserved, count,
                live.getDate(RESERVATION_EXPIRES_AT).toInstant());
    }

    /**
     * The metadata of a streamed root; {@code locator} {@code null} for one stored
     * inline.
     */
    private static Document streamedMetadata(String storageRef, String conversationId, String tenantId, String userId, String mime,
                                             long size, String sha256, BlobLocator locator, QuotaMode mode) {
        Document metadata = new Document()
                .append(META_CONVERSATION_ID, conversationId)
                .append(META_TENANT_ID, tenantId)
                .append(META_MIME_TYPE, mime)
                .append(META_SIZE_BYTES, size)
                .append(META_STORAGE_REF, storageRef)
                .append(META_GRANTS, new ArrayList<String>())
                .append(META_OWNER_SCOPE, OwnerScope.CONVERSATION.name())
                .append(META_OWNER_KEY, conversationId)
                .append(META_SHA256, sha256);
        if (userId != null) {
            metadata.append(META_USER_ID, userId);
        }
        if (locator != null) {
            metadata.append(META_BLOB_BACKEND, locator.backend()).append(META_BLOB_KEY, locator.key());
        }
        if (mode.stored() != null) {
            metadata.append(META_QUOTA_MODE, mode.stored());
        }
        return metadata;
    }

    /**
     * Small enough for the bucket: read whole (bounded by the memory guard, as
     * every upload always was), stored uncharged, then converted — the blob is
     * visible before the reservation goes, so usage never reads "neither".
     */
    private Attachment storeStreamedInline(StreamedUpload upload, String filename, String conversationId, String tenantId, String userId,
                                           QuotaReservation reservation, QuotaMode mode)
            throws AttachmentStoreException {
        byte[] bytes = upload.readFully();
        String storageRef = UUID.randomUUID().toString();
        Document metadata = streamedMetadata(storageRef, conversationId, tenantId, userId, upload.resolvedMime(), bytes.length,
                upload.sha256Hex(), null, mode);
        ObjectId id = gridFSBucket.uploadFromStream(filename != null ? filename : "unnamed", new ByteArrayInputStream(bytes),
                new GridFSUploadOptions().metadata(metadata));
        try {
            convert(reservation.id(), storageRef);
        } catch (AttachmentStoreException | RuntimeException e) {
            deleteQuietly(id);
            throw e;
        }
        return new Attachment(storageRef, filename, upload.resolvedMime(), bytes.length, conversationId);
    }

    /**
     * Too large for the bucket: streamed to the blob backend holding no lock, then
     * recorded as an empty GridFS file whose metadata names the bytes' locator and
     * size (so every query of the bucket sees it as before), then converted.
     * <p>
     * An <em>intent tombstone</em>, written before the first byte and due only once
     * the reservation can no longer be converted, leaves the object of a writer
     * that dies mid-upload to the sweep. The writer removes it once the blob is
     * recorded and converted; a sweep that claims it first finds the blob and keeps
     * the object.
     */
    private Attachment storeStreamedInBackend(StreamedUpload upload, String filename, String conversationId, String tenantId,
                                              String userId, QuotaReservation reservation, QuotaMode mode)
            throws AttachmentStoreException {
        BlobBackend backend = blobBackends.forWrites();
        BlobLocator locator = new BlobLocator(backend.name(), BlobKeys.random());
        long length = upload.declaredLength();
        writeTombstone(locator, conversationId, reservation.expiresAt().plus(INTENT_GRACE));
        if (reservationsCollection.find(Filters.and(Filters.eq("_id", reservation.id()), LIVE_RESERVATION)).first() == null) {
            // An erasure (or a release) took the reservation while the type was sniffed.
            // Checked
            // after the marker is written, so an erasure that runs later finds the marker.
            removeTombstone(locator);
            throw reservationGone();
        }
        try {
            try (InputStream fenced = new FencedInputStream(upload.stream(), FENCE_CHECK_BYTES, FENCE_CHECK_NANOS,
                    () -> intentIsLive(locator))) {
                backend.put(locator.key(), fenced, length, length);
            }
            if (!intentIsLive(locator)) {
                // A sweep took the marker while the last chunk was in flight: the bytes
                // are the writer's to remove, the sweep may have passed them already.
                throw new IOException("The upload was abandoned: its intent was taken by a sweep");
            }
        } catch (IOException e) {
            if (StreamedUpload.keyTaken(e)) {
                removeTombstone(locator);
            } else {
                discard(locator, conversationId);
            }
            throw StreamedUpload.putFailed(e);
        } catch (RuntimeException e) {
            discard(locator, conversationId);
            throw e;
        }
        BlobMetrics.recordWritten(meterRegistry, backend.name(), length);
        String storageRef = UUID.randomUUID().toString();
        ObjectId id = null;
        try {
            Document metadata = streamedMetadata(storageRef, conversationId, tenantId, userId, upload.resolvedMime(), length,
                    upload.sha256Hex(), locator, mode);
            id = gridFSBucket.uploadFromStream(filename != null ? filename : "unnamed", new ByteArrayInputStream(new byte[0]),
                    new GridFSUploadOptions().metadata(metadata));
            convert(reservation.id(), storageRef);
        } catch (AttachmentStoreException | RuntimeException e) {
            if (id != null && promoteToRetirement(locator, conversationId, e) && deleteQuietly(id)) {
                discard(locator, conversationId);
            } else {
                // The file record may exist: its insert can be applied although the reply
                // never came (id is then unknown), or its delete failed. Deleting the bytes
                // now could leave a file that names missing bytes; the tombstone, due at
                // once, lets the sweep decide by whether any file still references them.
                dueNow(locator, conversationId);
            }
            throw e;
        }
        removeIntent(locator);
        return new Attachment(storageRef, filename, upload.resolvedMime(), length, conversationId);
    }

    /**
     * Bytes of an upload between two checks of its intent: about one GridFS chunk.
     */
    private static final long FENCE_CHECK_BYTES = GridFsBlobBackend.DEFAULT_CHUNK_BYTES;
    /** Longest an upload goes without a check once it has read anything. */
    private static final long FENCE_CHECK_NANOS = TimeUnit.SECONDS.toNanos(1);

    /**
     * Checks, after a read returns and before its bytes reach the backend, that the
     * upload's intent is still live: a writer that stalled past the sweep gets its
     * late chunk refused instead of written where nothing will look. It is a check,
     * not a transaction (GridFS has none across the chunk insert): a sweep that
     * lands between the check and the insert still leaves that one chunk, which the
     * writer's own cleanup removes unless the writer stops in that same instant.
     */
    static final class FencedInputStream extends FilterInputStream {
        private final long everyBytes;
        private final long everyNanos;
        private final BooleanSupplier live;
        private long sinceCheck;
        private long lastCheck = System.nanoTime();

        FencedInputStream(InputStream in, long everyBytes, long everyNanos, BooleanSupplier live) {
            super(in);
            this.everyBytes = everyBytes;
            this.everyNanos = everyNanos;
            this.live = live;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b != -1) {
                account(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            int n = in.read(buf, off, len);
            if (n > 0) {
                account(n);
            }
            return n;
        }

        private void account(int n) throws IOException {
            sinceCheck += n;
            long now = System.nanoTime();
            if (sinceCheck >= everyBytes || now - lastCheck >= everyNanos) {
                sinceCheck = 0;
                lastCheck = now;
                if (!live.getAsBoolean()) {
                    throw new IOException("The upload was abandoned: its intent was taken by a sweep");
                }
            }
        }
    }

    /** @return whether the file is gone */
    private boolean deleteQuietly(ObjectId id) {
        try {
            // Chunks first, then the document: a chunk delete that fails leaves the
            // document,
            // which a retry or a scan still finds, instead of chunks no scan can reach.
            deleteIfPresent(id);
            return true;
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not remove an attachment whose upload failed: %s", sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * Marks the bytes of a failed upload's file for retirement before its record is
     * removed, as a delete does: a sweep that claimed the upload's intent (and
     * found the file) would otherwise drop the marker once the record is gone and
     * the backend delete failed. When the marker cannot be written the record and
     * its bytes are kept, still discoverable.
     *
     * @return whether the record may now be removed
     */
    private boolean promoteToRetirement(BlobLocator locator, String ownerKey, Exception cause) {
        try {
            writeTombstoneDueAt(locator, ownerKey, new Document("$add", List.of("$$NOW", TOMBSTONE_CLAIM.toMillis())), true);
            return true;
        } catch (AttachmentStoreException e) {
            LOGGER.warnf("Could not mark the bytes of a failed upload for retirement; its file record is kept (%s): %s",
                    sanitize(cause.getMessage()), sanitize(e.getMessage()));
            return false;
        }
    }

    private void dueNow(BlobLocator locator, String ownerKey) {
        try {
            writeTombstone(locator, ownerKey, null);
        } catch (AttachmentStoreException recordFailure) {
            LOGGER.errorf("Could not make an attachment blob tombstone due in backend '%s': %s", locator.backend(),
                    sanitize(recordFailure.getMessage()));
        }
    }

    @Override
    public InputStream open(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        GridFSFile file = readableForRead(storageRef, requestingConversationId);
        BlobLocator locator = locatorOf(file);
        if (locator == null) {
            try {
                return new BucketReadStream(gridFSBucket.openDownloadStream(file.getObjectId()));
            } catch (MongoException e) {
                throw new AttachmentStoreException("Failed to open the attachment's bytes", e);
            }
        }
        try {
            return BlobStreams.whole(openLocated(locator, 0, -1), sizeOf(file));
        } catch (IOException e) {
            throw new AttachmentStoreException("Failed to open the attachment's bytes in its blob backend", e);
        }
    }

    /**
     * A bucket download stream whose driver failures surface as the
     * {@link IOException} every {@link InputStream} reader handles: the driver
     * throws an unchecked {@link MongoException} from a chunk read.
     */
    static final class BucketReadStream extends FilterInputStream {

        BucketReadStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            try {
                return in.read();
            } catch (MongoException e) {
                throw new IOException("Failed to read the attachment's bytes", e);
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                return in.read(b, off, len);
            } catch (MongoException e) {
                throw new IOException("Failed to read the attachment's bytes", e);
            }
        }

        @Override
        public long skip(long n) throws IOException {
            try {
                return in.skip(n);
            } catch (MongoException e) {
                throw new IOException("Failed to read the attachment's bytes", e);
            }
        }

        @Override
        public int available() throws IOException {
            try {
                return in.available();
            } catch (MongoException e) {
                throw new IOException("Failed to read the attachment's bytes", e);
            }
        }

        @Override
        public void close() throws IOException {
            try {
                in.close();
            } catch (MongoException e) {
                throw new IOException("Failed to close the attachment's bytes", e);
            }
        }
    }

    @Override
    public InputStream openRange(String storageRef, String requestingConversationId, long offset, long length)
            throws AttachmentStoreException {
        BlobStreams.requireValidRange(offset, length);
        GridFSFile file = readableForRead(storageRef, requestingConversationId);
        BlobLocator locator = locatorOf(file);
        try {
            if (locator == null) {
                InputStream in = new BucketReadStream(gridFSBucket.openDownloadStream(file.getObjectId()));
                try {
                    in.skipNBytes(Math.min(offset, file.getLength()));
                } catch (IOException | RuntimeException e) {
                    in.close();
                    throw e;
                }
                return BlobStreams.limit(in, length);
            }
            return BlobStreams.wholeRange(openLocated(locator, offset, length), sizeOf(file), offset, length);
        } catch (IOException | MongoException e) {
            throw new AttachmentStoreException("Failed to open the attachment's bytes", e);
        }
    }

    /**
     * The file, authorized as {@link #load} authorizes it; a slice is touched
     * (slices are a least-recently-used cache; nothing else is, so a read stays a
     * read).
     */
    private GridFSFile readableForRead(String storageRef, String requester) throws AttachmentStoreException {
        GridFSFile file = findFileByRef(storageRef);
        if (file == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        authorize(file, storageRef, requester);
        if (Kind.PDF_SLICE.name().equals(meta(file, META_KIND))) {
            // Best effort, as in load: a failed touch only makes the slice look older to
            // the next eviction, and must not refuse a read that is authorized.
            try {
                filesCollection.updateOne(Filters.eq("_id", file.getObjectId()), Updates.set("metadata." + META_LAST_ACCESSED_AT, new Date()));
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not record the access to attachment slice %s: %s", sanitize(storageRef), sanitize(e.getMessage()));
            }
        }
        return file;
    }

    /**
     * A located blob's bytes from its backend — all of them for a negative
     * {@code length}. A backend that has no object under a key a file still names
     * has lost data: a store failure, never "not found".
     */
    private InputStream openLocated(BlobLocator locator, long offset, long length) throws IOException {
        BlobBackend backend = backendFor(locator);
        try {
            InputStream in = length < 0 ? backend.get(locator.key()) : backend.getRange(locator.key(), offset, length);
            return BlobMetrics.countingReads(meterRegistry, backend.name(), in);
        } catch (NoSuchFileException e) {
            throw new IOException("The blob backend has no object for this attachment", e);
        }
    }

    private BlobBackend backendFor(BlobLocator locator) throws IOException {
        if (blobBackends == null) {
            throw new IOException("No blob backend is configured on this node");
        }
        return blobBackends.forLocator(locator);
    }

    /**
     * Where a file's bytes are when they are not in the bucket; {@code null} for
     * inline.
     */
    private static BlobLocator locatorOf(GridFSFile file) {
        String key = meta(file, META_BLOB_KEY);
        return key != null ? new BlobLocator(meta(file, META_BLOB_BACKEND), key) : null;
    }

    /**
     * A file's size: its GridFS length, or — for one whose bytes live in a blob
     * backend, recorded as an empty file — the size its metadata records.
     */
    static long sizeOf(GridFSFile file) {
        Document metadata = file.getMetadata();
        if (metadata != null && metadata.getString(META_BLOB_KEY) != null && metadata.get(META_SIZE_BYTES) instanceof Number size) {
            return size.longValue();
        }
        return file.getLength();
    }

    // --------------------------------------------------------------- tombstones

    /**
     * Writes a tombstone for {@code locator}, due at {@code notBefore} (a database
     * time) or, for {@code null}, at once — or makes an existing one due sooner.
     * Times are the server's ({@code $$NOW}), as for reservations.
     */
    private void writeTombstone(BlobLocator locator, String ownerKey, Instant notBefore) throws AttachmentStoreException {
        writeTombstoneDueAt(locator, ownerKey, notBefore != null ? literal(Date.from(notBefore)) : "$$NOW", false);
    }

    /**
     * As above, due at {@code due}: an aggregation expression for a date.
     * {@code retirement} marks the tombstone of a file being deleted, and stays
     * marked: a later write of another kind does not clear it.
     */
    private void writeTombstoneDueAt(BlobLocator locator, String ownerKey, Object due, boolean retirement)
            throws AttachmentStoreException {
        Document set = new Document(TOMBSTONE_BACKEND, literal(locator.backend()))
                .append(TOMBSTONE_KEY, literal(locator.key()))
                .append(TOMBSTONE_OWNER_KEY, literal(ownerKey))
                .append(TOMBSTONE_ATTEMPTS, new Document("$ifNull", List.of("$" + TOMBSTONE_ATTEMPTS, 0)))
                .append(TOMBSTONE_CREATED_AT, new Document("$ifNull", List.of("$" + TOMBSTONE_CREATED_AT, "$$NOW")))
                .append(TOMBSTONE_NOT_BEFORE, new Document("$min", List.of(
                        new Document("$ifNull", List.of("$" + TOMBSTONE_NOT_BEFORE, due)), due)));
        if (retirement) {
            set.append(TOMBSTONE_KIND, literal(KIND_RETIREMENT));
        }
        try {
            tombstonesCollection.updateOne(Filters.eq("_id", tombstoneId(locator)), List.of(new Document("$set", set)),
                    new UpdateOptions().upsert(true));
        } catch (RuntimeException e) {
            throw new AttachmentStoreException("Failed to record an attachment blob tombstone", e);
        }
    }

    private static String tombstoneId(BlobLocator locator) {
        return locator.backend() + "/" + locator.key();
    }

    private void removeTombstone(BlobLocator locator) {
        try {
            tombstonesCollection.deleteOne(Filters.eq("_id", tombstoneId(locator)));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not remove an attachment blob tombstone; the sweep will: %s", sanitize(e.getMessage()));
        }
    }

    /** The marker with this id, unless it has become a file's retirement mark. */
    private static Bson intentOnly(Object id) {
        return Filters.and(Filters.eq("_id", id), Filters.ne(TOMBSTONE_KIND, KIND_RETIREMENT));
    }

    /**
     * Removes the upload's own intent marker once its file is recorded. A deleter
     * may have promoted the marker to a retirement mark meanwhile; that one is the
     * only record of the bytes of a file about to go, and stays.
     */
    private void removeIntent(BlobLocator locator) {
        try {
            tombstonesCollection.deleteOne(intentOnly(tombstoneId(locator)));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not remove an attachment blob tombstone; the sweep will: %s", sanitize(e.getMessage()));
        }
    }

    /**
     * Whether the upload's intent marker is there and no sweep holds it: while it
     * is, a chunk written is one the sweep will find.
     */
    private boolean intentIsLive(BlobLocator locator) {
        return tombstonesCollection.find(Filters.and(Filters.eq("_id", tombstoneId(locator)),
                Filters.or(Filters.exists(TOMBSTONE_CLAIMED_UNTIL, false),
                        Filters.expr(new Document("$lt", List.of("$" + TOMBSTONE_CLAIMED_UNTIL, "$$NOW"))))))
                .first() != null;
    }

    /**
     * Deletes an object no file references any more, and its tombstone. If the
     * backend cannot delete it now, the tombstone stays (due at once) and a later
     * sweep retries — for every reader the blob is gone already.
     */
    private void discard(BlobLocator locator, String ownerKey) {
        try {
            backendFor(locator).delete(locator.key());
        } catch (IOException | RuntimeException e) {
            BlobMetrics.recordTombstone(meterRegistry, locator.backend());
            LOGGER.warnf("Could not delete an attachment's bytes from blob backend '%s'; left for the tombstone sweep: %s", locator.backend(),
                    sanitize(e.getMessage()));
            try {
                writeTombstone(locator, ownerKey, null);
            } catch (AttachmentStoreException recordFailure) {
                LOGGER.errorf("Could not record a tombstone for an undeleted attachment blob in backend '%s': %s", locator.backend(),
                        sanitize(recordFailure.getMessage()));
            }
            return;
        }
        removeTombstone(locator);
    }

    private void sweepTombstonesQuietly() {
        try {
            sweepTombstones(TOMBSTONE_SWEEP_BATCH);
        } catch (RuntimeException e) {
            LOGGER.debugf("Attachment blob tombstone sweep failed; the next one retries: %s", sanitize(e.getMessage()));
        }
    }

    /**
     * Claims each due tombstone for {@link #TOMBSTONE_CLAIM} by the server's clock,
     * so two sweeps never work on one; a sweep that dies leaves a claim that
     * lapses. An object a file still references (an upload that completed before
     * its writer removed the tombstone) is kept and only the tombstone goes —
     * unless the tombstone is a file's retirement mark, which stays, checked again
     * later, until the file is gone and the bytes are deleted. A failed delete is
     * retried later, backing off by the minute.
     */
    @Override
    public int sweepTombstones(int max) {
        return sweepTombstones(max, null);
    }

    /**
     * As {@link #sweepTombstones(int)}, limited to the tombstones of
     * {@code ownerKeyOrNull} when given, so other owners' markers cannot use up an
     * erasure's attempts.
     */
    private int sweepTombstones(int max, String ownerKeyOrNull) {
        int cleared = 0;
        for (int i = 0; i < max; i++) {
            Bson due = Filters.and(Filters.expr(new Document("$lte", List.of("$" + TOMBSTONE_NOT_BEFORE, "$$NOW"))),
                    Filters.or(Filters.exists(TOMBSTONE_CLAIMED_UNTIL, false),
                            Filters.expr(new Document("$lt", List.of("$" + TOMBSTONE_CLAIMED_UNTIL, "$$NOW")))));
            Document claimed = tombstonesCollection.findOneAndUpdate(
                    ownerKeyOrNull != null ? Filters.and(due, Filters.eq(TOMBSTONE_OWNER_KEY, ownerKeyOrNull)) : due,
                    List.of(new Document("$set", new Document(TOMBSTONE_CLAIMED_UNTIL,
                            new Document("$add", List.of("$$NOW", TOMBSTONE_CLAIM.toMillis()))))),
                    new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
            if (claimed == null) {
                break;
            }
            // Only the claim this sweep took: a delete or a check that ran past it may find
            // another sweep holding the marker now, and that claim and retry time stay.
            Bson mine = Filters.and(Filters.eq("_id", claimed.get("_id")),
                    Filters.eq(TOMBSTONE_CLAIMED_UNTIL, claimed.get(TOMBSTONE_CLAIMED_UNTIL)));
            BlobLocator locator = new BlobLocator(claimed.getString(TOMBSTONE_BACKEND), claimed.getString(TOMBSTONE_KEY));
            boolean referenced = primaryReadBucket.find(Filters.and(Filters.eq("metadata." + META_BLOB_KEY, locator.key()),
                    Filters.eq("metadata." + META_BLOB_BACKEND, locator.backend()))).first() != null;
            if (referenced && KIND_RETIREMENT.equals(claimed.getString(TOMBSTONE_KIND))) {
                // A deleter may be between marking the file and removing it: were this
                // tombstone dropped now, a node that stopped after the file went would
                // leave its bytes with nothing that finds them. Check again later.
                tombstonesCollection.updateOne(mine, List.of(
                        new Document("$set", new Document(TOMBSTONE_NOT_BEFORE,
                                new Document("$add", List.of("$$NOW", TOMBSTONE_CLAIM.toMillis())))),
                        new Document("$unset", TOMBSTONE_CLAIMED_UNTIL)));
                continue;
            }
            if (!referenced) {
                try {
                    backendFor(locator).delete(locator.key());
                } catch (IOException | RuntimeException e) {
                    int attempts = claimed.get(TOMBSTONE_ATTEMPTS) instanceof Number n ? n.intValue() + 1 : 1;
                    tombstonesCollection.updateOne(mine, List.of(new Document("$set",
                            new Document(TOMBSTONE_ATTEMPTS, attempts)
                                    .append(TOMBSTONE_NOT_BEFORE,
                                            new Document("$add", List.of("$$NOW", Duration.ofMinutes(Math.min(attempts, 60)).toMillis())))),
                            new Document("$unset", TOMBSTONE_CLAIMED_UNTIL)));
                    LOGGER.debugf("Could not delete an attachment blob from backend '%s'; retrying later: %s", locator.backend(),
                            sanitize(e.getMessage()));
                    continue;
                }
            }
            if (referenced) {
                // An intent whose upload completed. A deleter may have promoted it to a
                // retirement mark since this sweep read it: that one stays.
                // Counted only when this call removed it: a promoted intent stays, and a
                // marker a concurrent operation already removed is that one's.
                if (tombstonesCollection.deleteOne(intentOnly(claimed.get("_id"))).getDeletedCount() > 0) {
                    cleared++;
                }
            } else if (tombstonesCollection.deleteOne(Filters.eq("_id", claimed.get("_id"))).getDeletedCount() > 0) {
                cleared++;
            }
        }
        return cleared;
    }

    /**
     * An erasure is complete only when no object of the owner is left in a blob
     * backend. The owner's tombstones — whose delete failed, or backed off — are
     * made due and swept now; any that remain (the backend still refuses, or
     * another sweep holds the claim) fail the erasure, so its caller records it as
     * incomplete and retries, instead of reporting a clean erasure with the bytes
     * still stored. A retry that finds no files reaches the same check.
     */
    private void requireNoPendingBlobs(String ownerKey) {
        if (!sweepOwnerTombstones(ownerKey)) {
            return;
        }
        long pending = tombstonesCollection.countDocuments(Filters.eq(TOMBSTONE_OWNER_KEY, ownerKey));
        if (pending > 0) {
            throw new IllegalStateException(
                    "Erasure of the attachments of '%s' is incomplete: %d blob(s) could not yet be deleted from their blob backend; retry"
                            .formatted(sanitize(ownerKey), pending));
        }
    }

    /**
     * Makes the owner's blob tombstones due and sweeps them, batch by batch.
     *
     * @return whether the owner had any tombstone to begin with
     */
    private boolean sweepOwnerTombstones(String ownerKey) {
        if (tombstonesCollection.countDocuments(Filters.eq(TOMBSTONE_OWNER_KEY, ownerKey)) == 0) {
            return false;
        }
        tombstonesCollection.updateMany(
                Filters.and(Filters.eq(TOMBSTONE_OWNER_KEY, ownerKey), Filters.exists(TOMBSTONE_CLAIMED_UNTIL, false)),
                List.of(new Document("$set", new Document(TOMBSTONE_NOT_BEFORE, "$$NOW"))));
        for (int round = 0; round < ERASURE_SWEEP_ROUNDS && sweepTombstones(TOMBSTONE_SWEEP_BATCH, ownerKey) >= TOMBSTONE_SWEEP_BATCH; round++) {
            // The owner's markers only, so those of others cannot use up the batch; until
            // it comes back short.
        }
        return true;
    }

    /** Sweep batches an erasure runs to reach its own tombstones. */
    private static final int ERASURE_SWEEP_ROUNDS = 10;

    @Override
    public long pendingTombstones(String ownerKeyOrNull) {
        return ownerKeyOrNull == null
                ? tombstonesCollection.countDocuments()
                : tombstonesCollection.countDocuments(Filters.eq(TOMBSTONE_OWNER_KEY, ownerKeyOrNull));
    }

    /**
     * The tombstone indexes and the index the sweep asks "does a file still
     * reference this object?" with, within a budget of their own; called at startup
     * by {@link GridFsIndexInitializer}.
     */
    public void ensureBlobIndexes() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(INDEX_TIMEOUT_SECONDS);
        List<Map.Entry<MongoCollection<Document>, Bson>> indexes = List.of(
                Map.entry(tombstonesCollection, Indexes.ascending(TOMBSTONE_NOT_BEFORE)),
                Map.entry(tombstonesCollection, Indexes.ascending(TOMBSTONE_OWNER_KEY)),
                Map.entry(filesCollection, Indexes.ascending("metadata." + META_BLOB_KEY)));
        for (Map.Entry<MongoCollection<Document>, Bson> index : indexes) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMillis <= 0) {
                LOGGER.warn("Ran out of time creating the attachment blob indexes; tombstone lookups fall back to a scan");
                return;
            }
            try {
                index.getKey().withTimeout(remainingMillis, TimeUnit.MILLISECONDS).createIndex(index.getValue(),
                        new IndexOptions().sparse(true));
            } catch (MongoTimeoutException e) {
                LOGGER.warnf("Timed out creating an attachment blob index; tombstone lookups fall back to a scan: %s", sanitize(e.getMessage()));
                return;
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not create an attachment blob index; tombstone lookups fall back to a scan: %s", sanitize(e.getMessage()));
            }
        }
    }

    /**
     * Marks a file's bytes for removal before the file goes, when they live in a
     * blob backend: a node that stops between the two leaves a tombstone the sweep
     * finds still referenced, and drops. Returns what to discard once the file is
     * gone, or {@code null} for an inline file.
     */
    private BlobLocator retire(GridFSFile file) {
        BlobLocator locator = locatorOf(file);
        if (locator == null) {
            return null;
        }
        String ownerKey = meta(file, META_OWNER_KEY) != null ? meta(file, META_OWNER_KEY) : meta(file, META_CONVERSATION_ID);
        try {
            // Due only after the file delete and the discard that follows have had time
            // to run: a sweep that came in between would find the file still there and
            // drop the tombstone, and a node stopping then would leave the object
            // unmarked. The discard makes it due at once if it cannot delete.
            writeTombstoneDueAt(locator, ownerKey, new Document("$add", List.of("$$NOW", TOMBSTONE_CLAIM.toMillis())), true);
        } catch (AttachmentStoreException e) {
            // The file stays: once its document is gone nothing records that its object
            // exists, and a node stopping before the discard would leak it for good.
            throw new IllegalStateException("Could not record a tombstone before deleting an attachment; it is kept", e);
        }
        return locator;
    }

    /**
     * Deletes a file ({@link #deleteIfPresent}), its bytes elsewhere marked first;
     * collects them into {@code retired}.
     *
     * @return whether this call removed the file's document
     */
    private boolean deleteFile(GridFSFile file, List<Map.Entry<BlobLocator, String>> retired) {
        BlobLocator locator = retire(file);
        boolean removed = deleteIfPresent(file.getObjectId());
        if (locator != null) {
            String ownerKey = meta(file, META_OWNER_KEY) != null ? meta(file, META_OWNER_KEY) : meta(file, META_CONVERSATION_ID);
            retired.add(Map.entry(locator, ownerKey));
        }
        return removed;
    }

    /**
     * {@link #deleteFile}, but only while the file is still conversation-owned —
     * one condition on the files document, so a {@link #promote} that committed
     * after the file was read keeps it. Its bytes elsewhere are marked first, as
     * for any delete; a file that stayed is still referenced, so the sweep keeps
     * them and drops the mark.
     *
     * @return whether it was deleted
     */
    private boolean deleteFileIfConversationOwned(GridFSFile file, List<Map.Entry<BlobLocator, String>> retired) {
        BlobLocator locator = retire(file);
        if (filesCollection.deleteOne(Filters.and(Filters.eq("_id", file.getObjectId()), CONVERSATION_OWNED)).getDeletedCount() == 0) {
            return false;
        }
        chunksCollection.deleteMany(Filters.eq("files_id", file.getObjectId()));
        if (locator != null) {
            String ownerKey = meta(file, META_OWNER_KEY) != null ? meta(file, META_OWNER_KEY) : meta(file, META_CONVERSATION_ID);
            retired.add(Map.entry(locator, ownerKey));
        }
        return true;
    }

    private void discardAll(List<Map.Entry<BlobLocator, String>> retired) {
        for (Map.Entry<BlobLocator, String> entry : retired) {
            discard(entry.getKey(), entry.getValue());
        }
        if (!retired.isEmpty()) {
            sweepTombstonesQuietly();
        }
    }

    @Override
    public byte[] load(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        GridFSFile file = findFileByRef(storageRef);
        if (file == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        authorize(file, storageRef, requestingConversationId);
        // On size, not on where the bytes are: an inline file above a guard lowered
        // later is refused too, and a located one within one raised later loads.
        long size = sizeOf(file);
        if (size > maxSizeBytes) {
            throw new AttachmentTooLargeForMemoryException(size, maxSizeBytes);
        }
        BlobLocator locator = locatorOf(file);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (locator == null) {
            reading(() -> {
                gridFSBucket.downloadToStream(file.getObjectId(), out);
                return out;
            });
        } else {
            try (InputStream in = BlobStreams.whole(openLocated(locator, 0, -1), size)) {
                in.transferTo(out);
            } catch (IOException e) {
                throw new AttachmentStoreException("Failed to read the attachment's bytes from its blob backend", e);
            }
        }
        if (Kind.PDF_SLICE.name().equals(meta(file, META_KIND))) {
            // Slices are a least-recently-used cache; nothing else is touched, so an
            // ordinary load stays a read. Best effort: the bytes are already read, and a
            // failed touch only makes this slice look older to the next eviction.
            try {
                filesCollection.updateOne(Filters.eq("_id", file.getObjectId()), Updates.set("metadata." + META_LAST_ACCESSED_AT, new Date()));
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not record the access to attachment slice %s: %s", sanitize(storageRef), sanitize(e.getMessage()));
            }
        }
        return out.toByteArray();
    }

    @Override
    public Attachment getMetadata(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        GridFSFile file = findFileByRef(storageRef);
        if (file == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        authorize(file, storageRef, requestingConversationId);
        return toAttachment(file, storageRef);
    }

    private static Attachment toAttachment(GridFSFile file, String fallbackRef) {
        Document metadata = file.getMetadata();
        String mime = metadata != null ? metadata.getString(META_MIME_TYPE) : null;
        String owner = metadata != null ? metadata.getString(META_CONVERSATION_ID) : null;
        String ref = metadata != null && metadata.getString(META_STORAGE_REF) != null
                ? metadata.getString(META_STORAGE_REF)
                : fallbackRef;
        return new Attachment(ref, file.getFilename(),
                mime != null ? mime : "application/octet-stream", sizeOf(file), owner);
    }

    @Override
    public void grantAccessIfOwnedBy(String storageRef, String conversationId, String expectedOwnerKey) throws AttachmentStoreException {
        Objects.requireNonNull(expectedOwnerKey, "expectedOwnerKey");
        GridFSFile found = primaryReadBucket.find(refFilter(storageRef)).first();
        if (found == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        String rootRef = meta(found, META_ROOT_REF) != null ? meta(found, META_ROOT_REF) : canonicalRef(found);
        // The root's source lock, which moveOwner holds while it rewrites the owner:
        // the owner read under it is the owner the grant is written under.
        List<String[]> held = new ArrayList<>();
        try {
            lockAll(List.of(new Lock(AttachmentLockOrder.Scope.SOURCE, rootRef)), held);
            GridFSFile root = primaryReadBucket.find(Filters.and(refFilter(rootRef), ROOTS_ONLY)).first();
            if (root == null || !expectedOwnerKey.equals(meta(root, META_OWNER_KEY))) {
                throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
            }
            requireHolding(held);
            // The lease can still lapse from here on and another node move the document,
            // so the grant's own write carries the owner condition.
            grant(rootRef, conversationId, expectedOwnerKey);
        } finally {
            releaseAll(held);
        }
    }

    @Override
    public void grantAccess(String storageRef, String conversationId) throws AttachmentStoreException {
        grant(storageRef, conversationId, null);
    }

    /**
     * @param expectedOwnerKey
     *            {@code null} for an unconditional grant; otherwise the grant is
     *            written only while the root belongs to this library
     */
    private void grant(String storageRef, String conversationId, String expectedOwnerKey) throws AttachmentStoreException {
        // From the PRIMARY: a grant follows the upload it shares by milliseconds, and
        // a lagging secondary would answer "not found".
        GridFSFile file = primaryReadBucket.find(refFilter(storageRef)).first();
        if (file == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        // Always on the root: a derived ref grants its root.
        String rootRef = meta(file, META_ROOT_REF);
        if (rootRef != null) {
            file = primaryReadBucket.find(Filters.and(refFilter(rootRef), ROOTS_ONLY)).first();
            if (file == null) {
                throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
            }
        }
        String canonicalRef = canonicalRef(file);
        Bson legacyGrant = Updates.addToSet("metadata." + META_GRANTS, conversationId);
        if (expectedOwnerKey == null) {
            upsertGrant(canonicalRef, conversationId);
            // The legacy shape too, for one release: a node of the previous release
            // reads only this array.
            filesCollection.updateOne(Filters.eq("_id", file.getObjectId()), legacyGrant);
        } else {
            // The fence: one write on the root that tests the owner and grants, so no
            // move fits between the two. Reads honour this array, so it is the grant;
            // the row follows. A release that drops the array has to keep a
            // conditional write on the root here.
            var fenced = filesCollection.updateOne(
                    Filters.and(Filters.eq("_id", file.getObjectId()), Filters.eq("metadata." + META_OWNER_KEY, expectedOwnerKey)), legacyGrant);
            if (fenced.getMatchedCount() == 0) {
                throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
            }
            upsertGrant(canonicalRef, conversationId);
        }
        // A delete that ran between the lookup and the grant row leaves a row with
        // no blob; take it back, so a grant never outlives its blob.
        GridFSFile current = primaryReadBucket.find(Filters.eq("_id", file.getObjectId())).first();
        if (current == null) {
            grantsCollection.deleteMany(Filters.eq(GRANT_STORAGE_REF, canonicalRef));
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        if (OwnerScope.fromStored(meta(current, META_OWNER_SCOPE)) != OwnerScope.CONVERSATION) {
            // A library document is opened by any number of conversations: past the cap
            // the oldest grant goes, never the one just written. Not serialized: two
            // concurrent grants may leave one too many, until the next.
            evictGrants(current, canonicalRef, conversationId);
        }
        LOGGER.debugf("Granted conversation '%s' access to attachment %s",
                sanitize(conversationId), storageRef);
    }

    /**
     * One grant row, idempotently: an upsert on the pair, and a duplicate key from
     * a concurrent upsert of the same pair counts as success.
     *
     * @return whether a row was added
     */
    private boolean upsertGrant(String canonicalRef, String conversationId) {
        try {
            var result = grantsCollection.updateOne(
                    Filters.and(Filters.eq(GRANT_STORAGE_REF, canonicalRef), Filters.eq(GRANT_CONVERSATION_ID, conversationId)),
                    Updates.setOnInsert(GRANT_CREATED_AT, new Date()), new UpdateOptions().upsert(true));
            return result.getUpsertedId() != null;
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public Page readLegacyGrants(String afterCursor, int limit) {
        // "grants.0 exists" = a non-empty array; blobs carry an empty one from birth.
        Bson hasGrants = Filters.exists("metadata." + META_GRANTS + ".0");
        Bson filter = afterCursor == null ? hasGrants : Filters.and(hasGrants, Filters.gt("_id", new ObjectId(afterCursor)));
        List<LegacyGrants> blobs = new ArrayList<>();
        ObjectId last = null;
        for (GridFSFile file : primaryReadBucket.find(filter).sort(Sorts.ascending("_id")).limit(limit)) {
            Document metadata = file.getMetadata();
            // As stored: a null or non-string element must not stop the page, or every
            // later start would fail on it again.
            List<Object> grants = metadata != null ? metadata.getList(META_GRANTS, Object.class) : null;
            List<String> grantees = grants == null ? List.of() : grants.stream().filter(Objects::nonNull).map(String::valueOf).toList();
            blobs.add(new LegacyGrants(canonicalRef(file), grantees));
            last = file.getObjectId();
        }
        return new Page(blobs, blobs.size() < limit || last == null ? null : last.toHexString());
    }

    /**
     * Writes the row, then makes sure the blob still exists: a delete that ran in
     * between would otherwise leave a row with no blob.
     */
    @Override
    public boolean copyGrant(String storageRef, String conversationId) {
        boolean added = upsertGrant(storageRef, conversationId);
        if (primaryReadBucket.find(refFilter(storageRef)).first() == null) {
            removeGrant(storageRef, conversationId);
            return false;
        }
        return added;
    }

    @Override
    public Map<String, Set<String>> existingGrants(Collection<String> storageRefs) {
        Map<String, Set<String>> existing = new HashMap<>();
        if (storageRefs.isEmpty()) {
            return existing;
        }
        for (Document grant : grantsCollection.find(Filters.in(GRANT_STORAGE_REF, storageRefs))
                .projection(Projections.include(GRANT_STORAGE_REF, GRANT_CONVERSATION_ID))) {
            String ref = grant.getString(GRANT_STORAGE_REF);
            String conversationId = grant.getString(GRANT_CONVERSATION_ID);
            if (ref != null && conversationId != null) {
                existing.computeIfAbsent(ref, k -> new HashSet<>()).add(conversationId);
            }
        }
        return existing;
    }

    @Override
    public void removeGrant(String storageRef, String conversationId) {
        grantsCollection.deleteMany(Filters.and(Filters.eq(GRANT_STORAGE_REF, storageRef), Filters.eq(GRANT_CONVERSATION_ID, conversationId)));
    }

    /**
     * One aggregation finds the rows whose {@code storageRef} matches no
     * {@code metadata.storageRef}; a row keyed by an ObjectId hex (a blob stored
     * before storageRef existed) is then checked by {@code _id} before it goes.
     */
    @Override
    public long pruneGrantsWithoutBlob() {
        List<Bson> pipeline = List.of(
                Aggregates.lookup(BUCKET_NAME + ".files", GRANT_STORAGE_REF, "metadata." + META_STORAGE_REF, "blob"),
                Aggregates.match(Filters.size("blob", 0)),
                Aggregates.project(Projections.include(GRANT_STORAGE_REF)));
        Set<String> candidates = new LinkedHashSet<>();
        for (Document row : grantsCollection.aggregate(pipeline)) {
            String ref = row.getString(GRANT_STORAGE_REF);
            if (ref != null) {
                candidates.add(ref);
            }
        }
        long removed = 0;
        for (String ref : candidates) {
            if (ObjectId.isValid(ref) && primaryReadBucket.find(Filters.eq("_id", new ObjectId(ref))).first() != null) {
                continue;
            }
            removed += grantsCollection.deleteMany(Filters.eq(GRANT_STORAGE_REF, ref)).getDeletedCount();
        }
        return removed;
    }

    @Override
    public void ensureGrantIndexes() {
        ensureGrantIndexes(grantsCollection, System.nanoTime() + TimeUnit.SECONDS.toNanos(INDEX_TIMEOUT_SECONDS), System::nanoTime);
    }

    @Override
    public String readBackfillCursor() {
        Document cursor = backfillCollection.find(Filters.eq("_id", BACKFILL_CURSOR)).first();
        return cursor != null ? cursor.getString("value") : null;
    }

    @Override
    public void writeBackfillCursor(String cursor) {
        if (cursor == null) {
            backfillCollection.deleteOne(Filters.eq("_id", BACKFILL_CURSOR));
        } else {
            backfillCollection.replaceOne(Filters.eq("_id", BACKFILL_CURSOR), new Document("_id", BACKFILL_CURSOR).append("value", cursor),
                    new ReplaceOptions().upsert(true));
        }
    }

    /**
     * Evicts the grants of a library document beyond
     * {@code eddi.documents.library.max-grants-per-document}, oldest first, in both
     * shapes, keeping {@code keep}'s.
     */
    private void evictGrants(GridFSFile root, String canonicalRef, String keep) {
        if (libraryMaxGrantsPerDocument <= 0) {
            return;
        }
        List<String> rows = new ArrayList<>();
        for (Document grant : grantsCollection.find(Filters.eq(GRANT_STORAGE_REF, canonicalRef))
                .sort(Sorts.ascending(GRANT_CREATED_AT, "_id")).projection(Projections.include(GRANT_CONVERSATION_ID))) {
            if (grant.getString(GRANT_CONVERSATION_ID) != null) {
                rows.add(grant.getString(GRANT_CONVERSATION_ID));
            }
        }
        Document metadata = root.getMetadata();
        // As stored: a null or non-string element must not stop the eviction.
        List<Object> stored = metadata != null ? metadata.getList(META_GRANTS, Object.class) : null;
        List<String> legacy = stored == null ? List.of() : stored.stream().filter(Objects::nonNull).map(String::valueOf).toList();
        List<String> evict = LibraryStoreSupport.grantsToEvict(legacy, rows, keep, libraryMaxGrantsPerDocument);
        if (evict.isEmpty()) {
            return;
        }
        grantsCollection.deleteMany(Filters.and(Filters.eq(GRANT_STORAGE_REF, canonicalRef), Filters.in(GRANT_CONVERSATION_ID, evict)));
        filesCollection.updateOne(Filters.eq("_id", root.getObjectId()), Updates.pullAll("metadata." + META_GRANTS, evict));
        LOGGER.debugf("Evicted %d grants of library document %s (cap %d)", (Object) evict.size(), canonicalRef, (Object) libraryMaxGrantsPerDocument);
    }

    /**
     * Deletes one blob for its owning conversation. The root's source lock is held
     * while the owner is read again and the files go, so a {@link #promote} — which
     * holds it too — either made the file a library document before (refused) or
     * finds it gone after.
     */
    @Override
    public boolean delete(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        GridFSFile found = findFileByRef(storageRef);
        if (found == null) {
            return false;
        }
        String lockRef = meta(found, META_ROOT_REF) != null ? meta(found, META_ROOT_REF) : canonicalRef(found);
        List<String[]> held = new ArrayList<>();
        try {
            lockAll(List.of(new Lock(AttachmentLockOrder.Scope.SOURCE, lockRef)), held);
            return deleteLocked(storageRef, requestingConversationId);
        } finally {
            releaseAll(held);
        }
    }

    /**
     * The delete itself, with the root's source lock already held; package-private
     * for the tests.
     */
    boolean deleteLocked(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        GridFSFile file = primaryReadBucket.find(refFilter(storageRef)).first();
        if (file == null) {
            return false;
        }
        GridFSFile lineageRoot = rootFileOf(file);
        // Whichever conversation asks — the one it came from included.
        if (OwnerScope.fromStored(meta(file, META_OWNER_SCOPE)) != OwnerScope.CONVERSATION
                || lineageRoot != null && OwnerScope.fromStored(meta(lineageRoot, META_OWNER_SCOPE)) != OwnerScope.CONVERSATION) {
            throw new AttachmentAccessDeniedException(LIBRARY_DELETE_DENIED);
        }
        Document metadata = file.getMetadata();
        String owner = metadata != null ? metadata.getString(META_CONVERSATION_ID) : null;
        // A blob that records no owner (a pre-ownership legacy blob) stays deletable,
        // unlike readable: deleting discloses nothing, and refusing it would leave
        // personal data that no erasure path could remove.
        if (owner != null && !owner.equals(requestingConversationId)) {
            if (meta(file, META_ROOT_REF) != null) {
                // A view is "not found" to anyone but its owner, as on the read path:
                // a denial would say that this reference exists.
                return false;
            }
            throw new AttachmentAccessDeniedException("Delete denied: requested from '%s'".formatted(requestingConversationId));
        }
        String canonicalRef = canonicalRef(file);
        // Bytes held in a blob backend are marked before their file goes and
        // discarded after it; a discard that fails stays a tombstone for a later sweep.
        List<Map.Entry<BlobLocator, String>> retired = new ArrayList<>();
        if (meta(file, META_ROOT_REF) != null) {
            boolean removed = deleteFile(file, retired);
            try {
                grantsCollection.deleteMany(Filters.eq(GRANT_STORAGE_REF, canonicalRef));
            } finally {
                // The file record is gone: its bytes are discarded even if the grant
                // clean-up failed, since a retry finds no record to reach them by.
                discardAll(retired);
            }
            return removed;
        }
        // A root: its lineage goes BEFORE it. A failure part way leaves the root in
        // place, so a retry with the same ref finds it and finishes the cascade; the
        // other order left views no retry could reach and no event announced.
        boolean removed = false;
        try {
            deleteLineage(List.of(canonicalRef), retired);
            // Only the call that removes the root's document announces it and reports
            // it deleted: two deletes that read the root together must not both fire.
            removed = deleteFile(file, retired);
            // The lineage once more: a view uploaded while the sweep above ran. A writer
            // re-checks its root after the upload and takes its view back, so what this
            // misses is not left behind. The losing call sweeps too, harmlessly.
            deleteLineage(List.of(canonicalRef), retired);
            grantsCollection.deleteMany(Filters.eq(GRANT_STORAGE_REF, canonicalRef));
        } finally {
            try {
                // Every record already removed has its bytes discarded, even when a later
                // step failed: a retry no longer finds those records to reach them by.
                discardAll(retired);
            } finally {
                // The root is gone: announce it even if the clean-up after it failed, since
                // a retry no longer finds it. A grant row left behind is pruned by
                // pruneGrantsWithoutBlob.
                if (removed) {
                    DerivedBlobs.fireRootDeleted(rootDeletedEvent, List.of(rootDeleted(file, canonicalRef)));
                }
            }
        }
        return removed;
    }

    /** Deletes every view stored under these roots, whatever stored it. */
    private void deleteLineage(List<String> rootRefs, List<Map.Entry<BlobLocator, String>> retired) {
        for (GridFSFile derived : primaryReadBucket.find(Filters.in("metadata." + META_ROOT_REF, rootRefs))) {
            deleteFile(derived, retired);
        }
    }

    /**
     * Deletes one GridFS file: its chunks first, then its document. One already
     * gone is not an error — its writer can take a view back (an evicted slice, a
     * view of a root deleted meanwhile) between a sweep reading it and deleting it,
     * and that must not stop the sweep before it removes the grants and announces
     * the roots it already deleted. Every other failure propagates.
     * <p>
     * The order is the reverse of the driver's {@code GridFSBucket.delete}, which
     * removes the document first: a chunk delete failing after it left bytes that
     * no retry could find, since every sweep finds files by their document. Here a
     * failure part way leaves the document, so a retry finds the file and finishes
     * it; a reader in between gets a read error instead of the bytes.
     *
     * @return whether this call removed the file's document — {@code false} if it
     *         was already gone, so of two concurrent deletes exactly one wins
     */
    boolean deleteIfPresent(ObjectId id) {
        chunksCollection.deleteMany(Filters.eq("files_id", id));
        boolean removed = filesCollection.deleteOne(Filters.eq("_id", id)).getDeletedCount() > 0;
        if (!removed) {
            LOGGER.debugf("GridFS file %s was already deleted", id);
        }
        return removed;
    }

    private static AttachmentRootDeleted rootDeleted(GridFSFile root, String canonicalRef) {
        String conversationId = meta(root, META_CONVERSATION_ID);
        String ownerKey = meta(root, META_OWNER_KEY);
        return new AttachmentRootDeleted(canonicalRef, OwnerScope.fromStoredOrNull(meta(root, META_OWNER_SCOPE)),
                ownerKey != null ? ownerKey : conversationId, meta(root, META_USER_ID));
    }

    /**
     * Deletes the conversation's files — its roots and the lineage stored under
     * them (a derived file carries its root owner's {@code conversationId}) — and
     * the grants on them and held by it, then announces each root.
     *
     * @return the number of roots deleted
     */
    @Override
    public long deleteByConversation(String conversationId) {
        List<String> deletedRefs = new ArrayList<>();
        List<AttachmentRootDeleted> roots = new ArrayList<>();
        try {
            return deleteByConversation(conversationId, deletedRefs, roots);
        } finally {
            // Every root already removed is announced, even when the sweep stopped part
            // way: a retry no longer finds it.
            DerivedBlobs.fireRootDeleted(rootDeletedEvent, roots);
        }
    }

    private long deleteByConversation(String conversationId, List<String> deletedRefs, List<AttachmentRootDeleted> roots) {
        List<String> rootRefs = new ArrayList<>();
        List<Map.Entry<BlobLocator, String>> retired = new ArrayList<>();
        try {
            for (GridFSFile file : deleteReservationsAndScan(conversationId)) {
                // A library document that came from this conversation keeps its
                // conversation id as origin; it is the library's, and stays. Each file is
                // deleted only while it is still conversation-owned: a promote that moved
                // it after the scan read it has made it the library's.
                boolean removed = deleteFileIfConversationOwned(file, retired);
                if (!removed) {
                    continue;
                }
                String ref = canonicalRef(file);
                deletedRefs.add(ref);
                if (meta(file, META_ROOT_REF) == null) {
                    rootRefs.add(ref);
                    // Announced and counted only by the call that removed it: a concurrent
                    // delete of the same root announces it itself.
                    roots.add(rootDeleted(file, ref));
                }
            }
            // The lineage once more: a view uploaded while the cursor above ran may not be
            // in it. storeDerived re-checks its root after the upload, so a view is either
            // seen here or deleted by its own writer.
            if (!rootRefs.isEmpty()) {
                deleteLineage(rootRefs, retired);
            }
        } finally {
            // The records already removed have their bytes discarded even when the scan
            // failed part way: a retry no longer finds them.
            discardAll(retired);
        }
        // The grants on the blobs just deleted, and the grants this conversation held
        // on other blobs — in both shapes, or they would grow without bound.
        if (!deletedRefs.isEmpty()) {
            grantsCollection.deleteMany(Filters.in(GRANT_STORAGE_REF, deletedRefs));
        }
        long held = grantsCollection.deleteMany(Filters.eq(GRANT_CONVERSATION_ID, conversationId)).getDeletedCount();
        filesCollection.updateMany(Filters.eq("metadata." + META_GRANTS, conversationId), Updates.pull("metadata." + META_GRANTS, conversationId));
        if (!deletedRefs.isEmpty() || held > 0) {
            LOGGER.debugf("Deleted %d attachments (%d roots) and %d held grants for conversation '%s'", deletedRefs.size(), roots.size(), held,
                    sanitize(conversationId));
        }
        requireNoPendingBlobs(conversationId);
        return roots.size();
    }

    /**
     * Deletes the conversation's reservations and lists its files as one step
     * against {@link #reserve} and {@link #convert}, which both take the
     * conversation's lock: under that lock, and again if its lease was lost on the
     * way. A reservation written before it is deleted here, so its write can no
     * longer convert and deletes its blob; one written after it belongs to a write
     * that began after the erasure. A blob a convert accepted was stored before
     * that convert, and so before this scan, which reads the primary. The files are
     * deleted after the lock is released: the lock orders the scan, and a lease
     * must not have to outlast a long delete.
     */
    private List<GridFSFile> deleteReservationsAndScan(String conversationId) {
        for (int attempt = 1;; attempt++) {
            List<String[]> held = new ArrayList<>();
            try {
                lockAll(bucketLocks(conversationId, null), held);
                reservationsCollection.deleteMany(Filters.eq(META_CONVERSATION_ID, conversationId));
                List<GridFSFile> files = new ArrayList<>();
                for (GridFSFile file : primaryReadBucket.find(Filters.eq("metadata." + META_CONVERSATION_ID, conversationId))) {
                    files.add(file);
                }
                // Lost the lease part way (a stall past it): a reserve may have taken the
                // lock over after the delete above, and been missed by it
                if (holdsAll(held)) {
                    return files;
                }
                if (attempt >= ERASURE_SCAN_ATTEMPTS) {
                    throw new IllegalStateException("Lost the attachment quota lock while erasing conversation '%s'. Please retry."
                            .formatted(sanitize(conversationId)));
                }
                LOGGER.warnf("Lost the attachment quota lock while erasing conversation '%s'; scanning again", sanitize(conversationId));
            } catch (AttachmentStoreException e) {
                throw new IllegalStateException("Could not erase the attachments of conversation '%s': %s"
                        .formatted(sanitize(conversationId), e.getMessage()), e);
            } finally {
                releaseAll(held);
            }
        }
    }

    @Override
    public List<Attachment> listByConversation(String conversationId) {
        // A library document keeps its origin conversation's id, but is not its own.
        return listMatching(Filters.and(Filters.eq("metadata." + META_CONVERSATION_ID, conversationId), CONVERSATION_OWNED, ROOTS_ONLY));
    }

    @Override
    public List<Attachment> listAccessible(String conversationId) {
        // Two round trips: the refs granted in the grants collection, then ONE files
        // query for owned OR legacy-granted OR granted — so a blob granted in both
        // shapes is listed once, and a grant row whose blob is gone lists nothing.
        // Filters.eq on the array field matches documents whose grants array
        // contains the value (Mongo semantics). Roots only.
        Set<String> grantedRefs = new LinkedHashSet<>();
        for (Document grant : grantsCollection.find(Filters.eq(GRANT_CONVERSATION_ID, conversationId))
                .projection(Projections.include(GRANT_STORAGE_REF))) {
            String ref = grant.getString(GRANT_STORAGE_REF);
            if (ref != null) {
                grantedRefs.add(ref);
            }
        }
        // A library document is listed through a grant only, and not while it is
        // soft-removed.
        List<Bson> clauses = new ArrayList<>(List.of(
                Filters.and(Filters.eq("metadata." + META_CONVERSATION_ID, conversationId), CONVERSATION_OWNED),
                Filters.eq("metadata." + META_GRANTS, conversationId)));
        if (!grantedRefs.isEmpty()) {
            clauses.add(Filters.in("metadata." + META_STORAGE_REF, grantedRefs));
            // A blob stored before storageRef existed is keyed by its ObjectId hex.
            List<ObjectId> legacyIds = grantedRefs.stream().filter(ObjectId::isValid).map(ObjectId::new).toList();
            if (!legacyIds.isEmpty()) {
                clauses.add(Filters.in("_id", legacyIds));
            }
        }
        return listMatching(Filters.and(Filters.or(clauses), ROOTS_ONLY, Filters.eq("metadata." + META_REMOVED_AT, null)));
    }

    private List<Attachment> listMatching(Bson filter) {
        List<Attachment> results = new ArrayList<>();
        for (GridFSFile file : gridFSBucket.find(filter)) {
            Document metadata = file.getMetadata();
            String ref = metadata != null && metadata.getString(META_STORAGE_REF) != null
                    ? metadata.getString(META_STORAGE_REF)
                    : file.getObjectId().toHexString();
            results.add(new Attachment(
                    ref,
                    file.getFilename(),
                    metadata != null && metadata.getString(META_MIME_TYPE) != null
                            ? metadata.getString(META_MIME_TYPE)
                            : "application/octet-stream",
                    sizeOf(file),
                    metadata != null ? metadata.getString(META_CONVERSATION_ID) : null));
        }
        return results;
    }

    /**
     * {count, totalBytes} of a bucket: the files whose {@code metadata.<field>} is
     * {@code value} plus the live reservations whose {@code <field>} is — the two
     * documents name the bucket fields alike. The count is of uploads (roots) only,
     * the bytes are the uploads' plus their media views' — the only derived bytes
     * that count toward an owner's quota. A reservation counts until it expires by
     * the database's clock ({@code $$NOW}).
     * <p>
     * The reservations are read <em>before</em> the files, and both from the
     * primary. A write against a reservation makes its blob visible before it
     * removes the reservation, so in this order a conversion that happens between
     * the two reads is seen at least once; the other order could see neither.
     * <p>
     * In the conversation's bucket the bytes of {@link QuotaMode#LARGE_PER_USER}
     * uploads and reservations do not count — they count in the user's — though
     * their files do.
     *
     * @param field
     *            {@link #META_CONVERSATION_ID} or {@link #META_USER_ID}
     */
    private long[] usage(String field, String value) {
        return usage(field, value, Set.of());
    }

    /**
     * {@link #usage(String, String)} without the files {@code without} names: the
     * views a write is about to replace. They are left out of the one scan rather
     * than subtracted from its total afterwards, so a view deleted between the
     * moment it was collected and this scan is credited once, not twice.
     */
    private long[] usage(String field, String value, Set<ObjectId> without) {
        boolean largeExempt = META_CONVERSATION_ID.equals(field);
        long count = 0;
        long totalBytes = 0;
        Object reservedBytes = largeExempt
                ? new Document("$cond", List.of(new Document("$eq", List.of("$" + RESERVATION_QUOTA_MODE, QuotaMode.LARGE_PER_USER.name())), 0,
                        "$" + RESERVATION_BYTES))
                : "$" + RESERVATION_BYTES;
        for (Document sum : reservationsCollection.aggregate(List.of(
                Aggregates.match(Filters.and(Filters.eq(field, value), LIVE_RESERVATION)),
                Aggregates.group(null, Accumulators.sum(RESERVATION_COUNT, "$" + RESERVATION_COUNT),
                        Accumulators.sum(RESERVATION_BYTES, reservedBytes))))) {
            count += ((Number) sum.get(RESERVATION_COUNT)).longValue();
            totalBytes += ((Number) sum.get(RESERVATION_BYTES)).longValue();
        }
        // A library document and its views count in the library's bucket only.
        for (GridFSFile file : primaryReadBucket.find(Filters.and(Filters.eq("metadata." + field, value), CONVERSATION_OWNED))) {
            if (!without.isEmpty() && without.contains(file.getObjectId())) {
                continue;
            }
            boolean bytesCount = !largeExempt || QuotaMode.fromStored(meta(file, META_QUOTA_MODE)) != QuotaMode.LARGE_PER_USER;
            if (meta(file, META_ROOT_REF) == null) {
                count++;
                totalBytes += bytesCount ? sizeOf(file) : 0;
            } else if (DerivedCaps.countsTowardOwnerQuota(knownKindOf(file))) {
                totalBytes += bytesCount ? sizeOf(file) : 0;
            }
        }
        return new long[]{count, totalBytes};
    }

    // ------------------------------------------------------------------ lineage

    @Override
    public Attachment storeDerived(byte[] bytes, String mimeType, String filename, Derivation derivation,
                                   String requestingConversationId)
            throws AttachmentStoreException {
        if (derivation == null) {
            throw new AttachmentStoreException("A derived blob needs its derivation");
        }
        if (bytes == null || bytes.length == 0) {
            throw new AttachmentStoreException("Attachment data is empty");
        }
        if (bytes.length > maxSizeBytes) {
            throw new AttachmentStoreException(
                    "Attachment exceeds max size: %d bytes (limit: %d)".formatted(bytes.length, maxSizeBytes));
        }
        if (!MimeValidator.isCompatibleContent(mimeType, bytes)) {
            throw new AttachmentStoreException(
                    "MIME type mismatch: declared='%s', detected='%s'".formatted(mimeType, MimeValidator.detectMime(bytes)));
        }
        String resolvedMime = MimeValidator.normalize(mimeType != null ? mimeType : MimeValidator.detectMime(bytes));
        String sha256 = DerivedBlobs.sha256Hex(bytes);
        // The owner is the root's at write time: when it changes between the read and
        // the lock (a promote), the write starts over with the new owner — its buckets
        // and locks — rather than failing.
        for (int attempt = 1;; attempt++) {
            try {
                return storeDerivedOnce(bytes, resolvedMime, filename, derivation, requestingConversationId, sha256);
            } catch (OwnerChangedException e) {
                if (attempt >= OWNER_CHANGE_ATTEMPTS) {
                    throw new AttachmentBusyException("The owner of this file changed while a view of it was being stored. Please retry.");
                }
            }
        }
    }

    /** A root's owner changed between reading it and locking it. */
    private static final class OwnerChangedException extends AttachmentStoreException {
        OwnerChangedException() {
            super("The owner of this file changed while a view of it was being stored");
        }
    }

    private Attachment storeDerivedOnce(byte[] bytes, String resolvedMime, String filename, Derivation derivation, String requestingConversationId,
                                        String sha256)
            throws AttachmentStoreException {
        Kind kind = derivation.kind();
        GridFSFile source = resolveSource(derivation, requestingConversationId);
        GridFSFile root = readableRootOf(source, requestingConversationId,
                derivation.parentRef() != null ? derivation.parentRef() : derivation.rootRef());
        String rootRef = canonicalRef(root);
        String parentRef = meta(source, META_ROOT_REF) != null ? canonicalRef(source) : null;
        String conversationId = meta(root, META_CONVERSATION_ID);
        String userId = meta(root, META_USER_ID);
        String ownerKey = meta(root, META_OWNER_KEY) != null ? meta(root, META_OWNER_KEY) : conversationId;
        if (ownerKey == null) {
            // A pre-ownership legacy root a grant made readable: a view is stored under
            // its root's owner, and this one records none to store it under.
            throw new AttachmentStoreException("This file records no owner, so no view of it can be stored.");
        }
        OwnerScope scope = OwnerScope.fromStored(meta(root, META_OWNER_SCOPE));
        boolean library = scope != OwnerScope.CONVERSATION;

        boolean media = DerivedCaps.countsTowardOwnerQuota(kind);
        boolean conversationQuota = media && !library && maxTotalBytesPerConversation > 0;
        boolean userQuota = media && !library && userId != null && maxTotalBytesPerUser > 0;
        boolean libraryQuota = media && library;
        // Lock order: conversation → user → team → source, as every writer takes them;
        // a library's bucket locks in its owner's place.
        List<Lock> locks = bucketLocks(conversationQuota ? conversationId : null, userQuota ? userId : null);
        if (libraryQuota) {
            locks.add(LibraryStoreSupport.bucketLock(scope, ownerKey));
        }
        locks.add(new Lock(AttachmentLockOrder.Scope.SOURCE, rootRef));
        List<String[]> held = new ArrayList<>();
        ObjectId uploaded;
        try {
            lockAll(locks, held);
            // The root again, under the lock and from the primary: it may have been
            // deleted, or have changed owner, since it was read.
            GridFSFile current = primaryReadBucket.find(Filters.eq("_id", root.getObjectId())).first();
            if (current == null) {
                throw new AttachmentNotFoundException("Attachment not found: " + rootRef);
            }
            String currentKey = meta(current, META_OWNER_KEY) != null ? meta(current, META_OWNER_KEY) : meta(current, META_CONVERSATION_ID);
            if (!ownerKey.equals(currentKey) || !Objects.equals(conversationId, meta(current, META_CONVERSATION_ID))
                    || OwnerScope.fromStored(meta(current, META_OWNER_SCOPE)) != scope) {
                throw new OwnerChangedException();
            }
            GridFSFile duplicate = primaryReadBucket.find(Filters.and(Filters.eq("metadata." + META_OWNER_KEY, ownerKey),
                    Filters.eq("metadata." + META_ROOT_REF, rootRef), Filters.eq("metadata." + META_SHA256, sha256)))
                    .sort(Sorts.ascending("uploadDate", "_id")).first();
            if (duplicate != null) {
                // Still the holder of every lock? A writer that stalled past its lease
                // may have been taken over by another, which replaced this view: nothing
                // is cleaned up or handed out on a claim that has lapsed.
                if (!holdsAll(held)) {
                    throw new AttachmentBusyException("A view of this file was being stored concurrently. Please retry.");
                }
                if (kind == Kind.PDF_SLICE) {
                    // Reused, so recently used: the slice just handed out is not the
                    // next eviction's victim.
                    filesCollection.updateOne(Filters.eq("_id", duplicate.getObjectId()),
                            Updates.set("metadata." + META_LAST_ACCESSED_AT, new Date()));
                }
                // A write that stored this view and stopped before it deleted the
                // versions it replaces is finished by its retry, which arrives here: the
                // versions of the key stored before this one go now, or they would stay
                // counted. Never a later one, which another writer stored to replace
                // this view. Only when the duplicate is this key's own view; the same
                // bytes stored under another key replace nothing.
                if (derivation.unitId() != null && kind.name().equals(meta(duplicate, META_KIND))
                        && derivation.unitId().equals(meta(duplicate, META_UNIT_ID))) {
                    List<GridFSFile> replaced = new ArrayList<>();
                    primaryReadBucket.find(Filters.and(Filters.eq("metadata." + META_ROOT_REF, rootRef),
                            Filters.eq("metadata." + META_KIND, kind.name()), Filters.eq("metadata." + META_UNIT_ID, derivation.unitId()),
                            Filters.or(Filters.lt("uploadDate", duplicate.getUploadDate()),
                                    Filters.and(Filters.eq("uploadDate", duplicate.getUploadDate()),
                                            Filters.lt("_id", duplicate.getObjectId())))))
                            .into(replaced);
                    for (GridFSFile old : replaced) {
                        deleteIfPresent(old.getObjectId());
                    }
                }
                finishSliceEviction(rootRef, duplicate);
                // Handed out only while it is still there and the claim still stands: a
                // writer that took the lock over meanwhile may have replaced it.
                if (!holdsAll(held) || primaryReadBucket.find(Filters.eq("_id", duplicate.getObjectId())).first() == null) {
                    throw new AttachmentBusyException("A view of this file was being stored concurrently. Please retry.");
                }
                return toAttachment(duplicate, canonicalRef(duplicate));
            }
            // Earlier versions of this view's key: the new one replaces them, so they
            // count toward no cap or quota, and are deleted once it is stored.
            List<GridFSFile> superseded = new ArrayList<>();
            if (derivation.unitId() != null) {
                primaryReadBucket.find(Filters.and(Filters.eq("metadata." + META_ROOT_REF, rootRef), Filters.eq("metadata." + META_KIND, kind.name()),
                        Filters.eq("metadata." + META_UNIT_ID, derivation.unitId()))).into(superseded);
            }
            Set<String> supersededRefs = new HashSet<>();
            Set<ObjectId> supersededIds = new HashSet<>();
            for (GridFSFile old : superseded) {
                supersededRefs.add(canonicalRef(old));
                supersededIds.add(old.getObjectId());
            }
            List<DerivedCaps.Existing> lineage = lineageOf(rootRef, null).stream()
                    .filter(existing -> !supersededRefs.contains(existing.storageRef())).toList();
            List<String> evict = DerivedCaps.check(kind, bytes.length, lineage, derivedLimits());
            if (conversationQuota) {
                AttachmentQuotas.check(AttachmentQuotaExceededException.SCOPE_CONVERSATION, 0,
                        usage(META_CONVERSATION_ID, conversationId, supersededIds)[1], bytes.length, 0, maxTotalBytesPerConversation);
            }
            if (userQuota) {
                AttachmentQuotas.check(AttachmentQuotaExceededException.SCOPE_USER, 0, usage(META_USER_ID, userId, supersededIds)[1],
                        bytes.length, 0, maxTotalBytesPerUser);
            }
            if (libraryQuota) {
                LibraryStoreSupport.checkQuota(0, libraryUsage(scope, ownerKey, supersededIds)[1], 0, bytes.length, libraryLimits(scope, ownerKey));
            }
            String storageRef = UUID.randomUUID().toString();
            Document metadata = new Document()
                    .append(META_CONVERSATION_ID, conversationId)
                    .append(META_TENANT_ID, meta(root, META_TENANT_ID))
                    .append(META_MIME_TYPE, resolvedMime)
                    .append("sizeBytes", (long) bytes.length)
                    .append(META_STORAGE_REF, storageRef)
                    .append(META_OWNER_SCOPE, OwnerScope.fromStored(meta(root, META_OWNER_SCOPE)).name())
                    .append(META_OWNER_KEY, ownerKey)
                    .append(META_ROOT_REF, rootRef)
                    .append(META_PARENT_REF, parentRef)
                    .append(META_KIND, kind.name())
                    .append(META_UNIT_ID, derivation.unitId())
                    .append(META_PAGE, derivation.page())
                    .append(META_SHA256, sha256)
                    .append(META_LAST_ACCESSED_AT, new Date());
            // As the root records it now, under the lock: an erasure may have cleared it
            // since the root was first read.
            String uploader = meta(current, META_USER_ID);
            if (uploader != null) {
                metadata.append(META_USER_ID, uploader);
            }
            uploaded = gridFSBucket.uploadFromStream(filename != null ? filename : "unnamed", new ByteArrayInputStream(bytes),
                    new GridFSUploadOptions().metadata(metadata));
            // A root deleted while this upload ran (only a conversation's own delete takes
            // the source lock) must not leave an orphan view: take it back.
            if (primaryReadBucket.find(Filters.eq("_id", root.getObjectId())).first() == null) {
                deleteIfPresent(uploaded);
                throw new AttachmentNotFoundException("Attachment not found: " + rootRef);
            }
            // Still the holder of every lock it checked the caps under? A writer that
            // stalled past its lease may have been taken over by another, which then
            // saw the same lineage and published its own view; this one must not stay
            // next to it. The check runs after the upload is visible, so a writer
            // that took a lock over before it saw this view, and one that took it over
            // later sees it in the lineage and counts it.
            if (!holdsAll(held)) {
                deleteIfPresent(uploaded);
                throw new AttachmentBusyException("A view of this file was being stored concurrently. Please retry.");
            }
            // Replaced only now that the new version is stored: a failed upload must not
            // cost the owner the view it had.
            for (GridFSFile old : superseded) {
                deleteIfPresent(old.getObjectId());
            }
            // Evicted only now that the replacement is stored: a failed upload must not
            // cost the owner the slices it was meant to join. An eviction that fails
            // here is finished by the retry, which finds this view as a duplicate.
            evictSlices(rootRef, evict);
            DerivedBlobs.recordStored(meterRegistry, kind, bytes.length);
            LOGGER.debugf("Stored derived %s (%d bytes) of attachment %s", kind, bytes.length, rootRef);
            return new Attachment(storageRef, filename, resolvedMime, bytes.length, conversationId);
        } finally {
            releaseAll(held);
        }
    }

    /** The root's lineage as the cap rule reads it, without {@code exceptRef}. */
    private List<DerivedCaps.Existing> lineageOf(String rootRef, String exceptRef) {
        List<DerivedCaps.Existing> lineage = new ArrayList<>();
        for (GridFSFile existing : primaryReadBucket.find(Filters.eq("metadata." + META_ROOT_REF, rootRef))) {
            String ref = canonicalRef(existing);
            if (exceptRef != null && exceptRef.equals(ref)) {
                continue;
            }
            Document metadata = existing.getMetadata();
            Date accessed = metadata != null ? metadata.getDate(META_LAST_ACCESSED_AT) : null;
            lineage.add(new DerivedCaps.Existing(ref, knownKindOf(existing), existing.getLength(), accessed != null ? accessed.toInstant() : null));
        }
        return lineage;
    }

    private void evictSlices(String rootRef, List<String> refs) {
        for (String ref : refs) {
            for (GridFSFile slice : primaryReadBucket.find(Filters.and(Filters.eq("metadata." + META_STORAGE_REF, ref),
                    Filters.eq("metadata." + META_ROOT_REF, rootRef)))) {
                deleteIfPresent(slice.getObjectId());
            }
        }
    }

    /**
     * A slice found as a duplicate may be the replacement of an earlier attempt
     * that was stored but stopped before it evicted what it replaced (GridFS has no
     * transaction to undo the upload with). The slice budget is checked again as if
     * the duplicate were being stored now, and what it should have evicted goes —
     * never the duplicate itself. Other kinds evict nothing.
     */
    private void finishSliceEviction(String rootRef, GridFSFile duplicate) throws AttachmentStoreException {
        Kind kind = knownKindOf(duplicate);
        if (kind == null || DerivedCaps.categoryOf(kind) != DerivedCaps.Category.SLICE) {
            return;
        }
        List<String> evict;
        try {
            evict = DerivedCaps.check(kind, duplicate.getLength(), lineageOf(rootRef, canonicalRef(duplicate)), derivedLimits());
        } catch (AttachmentDerivedCapException e) {
            // The duplicate alone exceeds a slice limit lowered since it was stored:
            // nothing to evict that would make it fit, and it is still a valid view.
            return;
        }
        evictSlices(rootRef, evict);
    }

    /**
     * What the new view is taken from: its parent when one is named, else the named
     * root; either may itself be derived. A root and a parent of different lineages
     * are refused.
     */
    private GridFSFile resolveSource(Derivation derivation, String requester) throws AttachmentStoreException {
        String named = derivation.parentRef() != null ? derivation.parentRef() : derivation.rootRef();
        if (named == null) {
            throw new AttachmentStoreException("A derived blob needs its root");
        }
        GridFSFile source = primaryReadBucket.find(refFilter(named)).first();
        if (source == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + named);
        }
        if (derivation.parentRef() != null && derivation.rootRef() != null) {
            GridFSFile parentRoot = readableRootOf(source, requester, named);
            GridFSFile named2 = primaryReadBucket.find(refFilter(derivation.rootRef())).first();
            if (named2 == null) {
                throw new AttachmentNotFoundException("Attachment not found: " + derivation.rootRef());
            }
            if (!canonicalRef(parentRoot).equals(canonicalRef(readableRootOf(named2, requester, derivation.rootRef())))) {
                throw new AttachmentStoreException("The parent of a derived blob belongs to another root");
            }
        }
        return source;
    }

    /**
     * The root of {@code file}'s lineage (the file itself for a root), if the
     * requester may read it; "not found" otherwise — a missing root, a missing blob
     * and a forbidden one are the same answer, so it is no oracle.
     */
    private GridFSFile readableRootOf(GridFSFile file, String requester, String askedFor) throws AttachmentStoreException {
        GridFSFile root = rootFileOf(file);
        if (root == null || !mayRead(root, requester)) {
            throw new AttachmentNotFoundException("Attachment not found: " + askedFor);
        }
        return root;
    }

    /** The root file of {@code file}'s lineage, or {@code null} if it is gone. */
    private GridFSFile rootFileOf(GridFSFile file) throws AttachmentStoreException {
        String rootRef = meta(file, META_ROOT_REF);
        if (rootRef == null) {
            return file;
        }
        return reading(() -> primaryReadBucket.find(Filters.and(refFilter(rootRef), ROOTS_ONLY)).first());
    }

    private GridFSFile readable(String storageRef, String requester) throws AttachmentStoreException {
        GridFSFile file = findFileByRef(storageRef);
        if (file == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        readableRootOf(file, requester, storageRef);
        return file;
    }

    /** The readable root of {@code storageRef}'s lineage. */
    private GridFSFile readableRoot(String storageRef, String requester) throws AttachmentStoreException {
        GridFSFile file = findFileByRef(storageRef);
        if (file == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        return readableRootOf(file, requester, storageRef);
    }

    DerivedCaps.Limits derivedLimits() {
        return new DerivedCaps.Limits(derivedMaxPerSource, derivedMaxTotalBytesPerSource, derivedMaxSlicesPerSource, derivedMaxSliceBytesPerSource,
                derivedMaxTextBytesPerSource);
    }

    @Override
    public Optional<Derivation> getDerivation(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        GridFSFile file = readable(storageRef, requestingConversationId);
        String rootRef = meta(file, META_ROOT_REF);
        if (rootRef == null) {
            return Optional.empty();
        }
        Document metadata = file.getMetadata();
        return Optional.of(new Derivation(rootRef, metadata.getString(META_PARENT_REF), kindOf(file), metadata.getString(META_UNIT_ID),
                metadata.getInteger(META_PAGE), metadata.getString(META_SHA256)));
    }

    @Override
    public List<Attachment> listDerived(String rootRef, Kind kind, String requestingConversationId) throws AttachmentStoreException {
        GridFSFile root = readableRoot(rootRef, requestingConversationId);
        Bson filter = Filters.eq("metadata." + META_ROOT_REF, canonicalRef(root));
        if (kind != null) {
            filter = Filters.and(filter, Filters.eq("metadata." + META_KIND, kind.name()));
        }
        List<Attachment> results = new ArrayList<>();
        Bson lineage = filter;
        for (GridFSFile file : reading(() -> primaryReadBucket.find(lineage).sort(Sorts.ascending("uploadDate", "_id")).into(new ArrayList<>()))) {
            results.add(toAttachment(file, canonicalRef(file)));
        }
        stillReadable(root, requestingConversationId, rootRef);
        return results;
    }

    @Override
    public Optional<Attachment> findDerived(String rootRef, Kind kind, String unitId, String requestingConversationId)
            throws AttachmentStoreException {
        GridFSFile root = readableRoot(rootRef, requestingConversationId);
        GridFSFile match = reading(() -> primaryReadBucket.find(Filters.and(Filters.eq("metadata." + META_ROOT_REF, canonicalRef(root)),
                Filters.eq("metadata." + META_KIND, kind.name()), Filters.eq("metadata." + META_UNIT_ID, unitId)))
                .sort(Sorts.descending("uploadDate", "_id")).first());
        stillReadable(root, requestingConversationId, rootRef);
        return match == null ? Optional.empty() : Optional.of(toAttachment(match, canonicalRef(match)));
    }

    /**
     * The access check again, after a lineage query: MongoDB cannot check the root
     * and read its views in one statement, and a grant revoked in between (its
     * conversation deleted) would otherwise let the views read after it — possibly
     * created after it — through. Passing here means the requester could read the
     * root after the views were read, so it could have read them then.
     */
    private void stillReadable(GridFSFile root, String requester, String askedFor) throws AttachmentStoreException {
        GridFSFile current = reading(() -> primaryReadBucket.find(Filters.eq("_id", root.getObjectId())).first());
        if (current == null || !mayRead(current, requester)) {
            throw new AttachmentNotFoundException("Attachment not found: " + askedFor);
        }
    }

    @Override
    public String rootOf(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        GridFSFile file = findFileByRef(storageRef);
        if (file == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        return canonicalRef(readableRootOf(file, requestingConversationId, storageRef));
    }

    @Override
    public OwnerRef ownerOf(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        GridFSFile root = readableRoot(storageRef, requestingConversationId);
        String conversationId = meta(root, META_CONVERSATION_ID);
        String ownerKey = meta(root, META_OWNER_KEY);
        return new OwnerRef(OwnerScope.fromStored(meta(root, META_OWNER_SCOPE)), ownerKey != null ? ownerKey : conversationId,
                meta(root, META_USER_ID));
    }

    @Override
    public Map<String, OwnerRef> currentOwners(Collection<String> rootRefs) {
        Map<String, OwnerRef> owners = new HashMap<>();
        if (rootRefs.isEmpty()) {
            return owners;
        }
        List<ObjectId> legacy = rootRefs.stream().filter(ObjectId::isValid).map(ObjectId::new).toList();
        Bson named = Filters.or(Filters.in("metadata." + META_STORAGE_REF, rootRefs), Filters.in("_id", legacy));
        for (GridFSFile root : primaryReadBucket.find(Filters.and(named, ROOTS_ONLY))) {
            String ownerKey = meta(root, META_OWNER_KEY);
            OwnerRef owner = new OwnerRef(OwnerScope.fromStoredOrNull(meta(root, META_OWNER_SCOPE)),
                    ownerKey != null ? ownerKey : meta(root, META_CONVERSATION_ID), meta(root, META_USER_ID));
            // Under both of its references: the caller may hold either.
            owners.put(canonicalRef(root), owner);
            owners.put(root.getObjectId().toHexString(), owner);
        }
        owners.keySet().retainAll(new HashSet<>(rootRefs));
        return owners;
    }

    @Override
    public Integer pageCount(String rootRef, String requestingConversationId) throws AttachmentStoreException {
        GridFSFile root = readableRoot(rootRef, requestingConversationId);
        // From the primary, whichever ref was asked: a root ref may have been read from
        // a lagging secondary that does not have the count setPageCount just wrote,
        // while a derived ref resolves its root on the primary.
        GridFSFile current = reading(() -> primaryReadBucket.find(Filters.eq("_id", root.getObjectId())).first());
        if (current == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + rootRef);
        }
        Document metadata = current.getMetadata();
        return metadata != null ? metadata.getInteger(META_PAGE_COUNT) : null;
    }

    @Override
    public void setPageCount(String rootRef, int pages) {
        filesCollection.updateOne(Filters.and(refFilter(rootRef), ROOTS_ONLY), Updates.set("metadata." + META_PAGE_COUNT, pages));
    }

    private static String meta(GridFSFile file, String field) {
        Document metadata = file.getMetadata();
        return metadata != null ? metadata.getString(field) : null;
    }

    /**
     * The kind for accounting: {@code null} for a name this release does not know,
     * so such a view counts in no category instead of failing every upload.
     */
    private static Kind knownKindOf(GridFSFile file) {
        return Kind.fromStoredOrNull(meta(file, META_KIND));
    }

    private static Kind kindOf(GridFSFile file) {
        return Kind.fromStored(meta(file, META_KIND));
    }

    // ------------------------------------------------------------------ library

    /**
     * The limits of the library {@code ownerKey}: a personal library's are the
     * per-user properties, a team library's the per-team ones, tightened by the
     * team's settings.
     */
    private LibraryStoreSupport.Limits libraryLimits(OwnerScope scope, String ownerKey) {
        TeamLibraryPolicy policy = teamLibraryPolicy != null && teamLibraryPolicy.isResolvable() ? teamLibraryPolicy.get() : null;
        return LibraryStoreSupport.limitsFor(scope, ownerKey,
                new LibraryStoreSupport.Limits(libraryMaxPerUser, libraryMaxTotalBytesPerUser, libraryRetentionDays, libraryMaxGrantsPerDocument),
                new LibraryStoreSupport.Limits(teamLibraryMaxPerTeam, teamLibraryMaxTotalBytesPerTeam, libraryRetentionDays,
                        libraryMaxGrantsPerDocument),
                policy);
    }

    /** The roots a library owns, soft-removed ones included. */
    private static Bson libraryRoots(String ownerKey) {
        // savedAt is set on every library root; naming it lets the partial library
        // indexes serve the query.
        return Filters.and(Filters.eq("metadata." + META_OWNER_KEY, ownerKey), LIBRARY_OWNED, ROOTS_ONLY,
                Filters.exists("metadata." + META_SAVED_AT));
    }

    /**
     * {count, totalBytes} of a library's bucket: its documents (soft-removed ones
     * included) and the bytes of them and their media views — two queries, each on
     * an index: the roots by owner key, their views by root.
     */
    private long[] libraryUsage(OwnerScope scope, String ownerKey) {
        return libraryUsage(scope, ownerKey, Set.of());
    }

    /**
     * {@link #libraryUsage(OwnerScope, String)} without the views {@code without}
     * names: the ones a write is about to replace, which must not be charged twice.
     */
    private long[] libraryUsage(OwnerScope scope, String ownerKey, Set<ObjectId> without) {
        long count = 0;
        long totalBytes = 0;
        List<String> refs = new ArrayList<>();
        for (GridFSFile root : primaryReadBucket
                .find(Filters.and(libraryRoots(ownerKey), Filters.eq("metadata." + META_OWNER_SCOPE, scope.name())))) {
            count++;
            totalBytes += sizeOf(root);
            refs.add(canonicalRef(root));
        }
        if (!refs.isEmpty()) {
            for (GridFSFile view : primaryReadBucket.find(Filters.and(Filters.in("metadata." + META_ROOT_REF, refs), MEDIA_KINDS))) {
                if (!without.contains(view.getObjectId())) {
                    totalBytes += sizeOf(view);
                }
            }
        }
        return new long[]{count, totalBytes};
    }

    /** The derived kinds whose bytes count toward the owner's byte quota. */
    private static final Bson MEDIA_KINDS = Filters.in("metadata." + META_KIND,
            Arrays.stream(Kind.values()).filter(DerivedCaps::countsTowardOwnerQuota).map(Kind::name).toList());

    /** The bytes of a root's media views, which move with it into a library. */
    private long mediaBytesOfLineage(String rootRef) {
        long bytes = 0;
        for (GridFSFile view : primaryReadBucket.find(Filters.and(Filters.eq("metadata." + META_ROOT_REF, rootRef), MEDIA_KINDS))) {
            bytes += sizeOf(view);
        }
        return bytes;
    }

    private boolean slugTaken(String ownerKey, String slug) {
        return primaryReadBucket.find(Filters.and(libraryRoots(ownerKey), Filters.eq("metadata." + META_LIBRARY_SLUG, slug))).first() != null;
    }

    private void rekeyLineage(String rootRef, OwnerRef newOwner) {
        filesCollection.updateMany(Filters.eq("metadata." + META_ROOT_REF, rootRef), Updates.combine(
                Updates.set("metadata." + META_OWNER_SCOPE, newOwner.scope().name()),
                Updates.set("metadata." + META_OWNER_KEY, newOwner.ownerKey())));
    }

    /**
     * Under the library's bucket lock and the root's source lock: no view of the
     * old owner can be stored once they are held, and a conversation's own
     * {@link #delete} waits for them. The lineage is re-keyed first and the root
     * last, so a node that stops in between leaves a root its conversation still
     * owns, whose cascade still reaches every view; promoting it again finishes the
     * move.
     */
    @Override
    public LibraryEntry promote(String storageRef, String owningConversationId, OwnerRef newOwner, LibraryMeta meta)
            throws AttachmentStoreException {
        LibraryStoreSupport.requirePromotionOwner(newOwner);
        if (meta == null) {
            throw new IllegalArgumentException("A library document needs its title and slug");
        }
        GridFSFile found = primaryReadBucket.find(refFilter(storageRef)).first();
        if (found == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        if (meta(found, META_ROOT_REF) != null) {
            throw new AttachmentStoreException("Only an uploaded file can be put into a library, not a view of one");
        }
        String rootRef = canonicalRef(found);
        String oldOwnerKey;
        LibraryEntry entry;
        // Read before the locks, as moveOwner does.
        LibraryStoreSupport.Limits limits = libraryLimits(newOwner.scope(), newOwner.ownerKey());
        List<String[]> held = new ArrayList<>();
        try {
            lockAll(List.of(LibraryStoreSupport.bucketLock(newOwner.scope(), newOwner.ownerKey()),
                    new Lock(AttachmentLockOrder.Scope.SOURCE, rootRef)), held);
            GridFSFile root = primaryReadBucket.find(Filters.eq("_id", found.getObjectId())).first();
            if (root == null) {
                throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
            }
            if (OwnerScope.fromStored(meta(root, META_OWNER_SCOPE)) != OwnerScope.CONVERSATION) {
                oldOwnerKey = unfinishedAddFrom(root, owningConversationId, newOwner);
                if (oldOwnerKey == null) {
                    throw new AttachmentAccessDeniedException("This file is in a library already");
                }
                // No rekey: the views were rekeyed before the move that set the marker.
                requireHolding(held);
            } else {
                oldOwnerKey = moveIntoLibrary(root, rootRef, storageRef, owningConversationId, newOwner, meta, limits, held);
            }
            // The rest of the move, safe to run again when an earlier attempt failed here.
            // The lease can lapse and the document be moved or removed: the write on the
            // root carries that test, and nothing follows when it matches no document.
            Bson stillThisOwner = Filters.and(Filters.eq("_id", root.getObjectId()),
                    Filters.eq("metadata." + META_OWNER_KEY, newOwner.ownerKey()));
            Bson stillThisAdd = newOwner.scope() == OwnerScope.TEAM
                    ? Filters.and(stillThisOwner, Filters.ne("metadata." + META_UNFINISHED_ADD_FROM, null))
                    : stillThisOwner;
            var fenced = filesCollection.updateOne(stillThisAdd, Updates.addToSet("metadata." + META_GRANTS, owningConversationId));
            if (fenced.getMatchedCount() == 0) {
                throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
            }
            upsertGrant(rootRef, owningConversationId);
            GridFSFile promoted = primaryReadBucket.find(Filters.eq("_id", root.getObjectId())).first();
            if (promoted == null) {
                grantsCollection.deleteMany(Filters.eq(GRANT_STORAGE_REF, rootRef));
                throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
            }
            if (!newOwner.ownerKey().equals(meta(promoted, META_OWNER_KEY))) {
                // Moved since the write above: its grants are the new owner's to cap.
                throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
            }
            evictGrants(promoted, rootRef, owningConversationId);
            entry = readEntry(newOwner.ownerKey(), rootRef)
                    .orElseThrow(() -> new AttachmentStoreException("A promoted library document could not be read back"));
            // Last: whatever failed before leaves the add open to be finished.
            filesCollection.updateOne(stillThisOwner, Updates.unset("metadata." + META_UNFINISHED_ADD_FROM));
        } finally {
            releaseAll(held);
        }
        DerivedBlobs.fireOwnerChanged(ownerChangedEvent, new AttachmentOwnerChanged(rootRef, oldOwnerKey, newOwner.ownerKey(), newOwner.scope()));
        LOGGER.debugf("Put attachment %s into a %s library", rootRef, newOwner.scope());
        return entry;
    }

    /**
     * The checks and writes that move a conversation-owned root into a library,
     * under the locks {@code held}; returns the owner key it moved from.
     */
    private String moveIntoLibrary(GridFSFile root, String rootRef, String storageRef, String owningConversationId, OwnerRef newOwner,
                                   LibraryMeta meta, LibraryStoreSupport.Limits limits, List<String[]> held)
            throws AttachmentStoreException {
        String conversationId = meta(root, META_CONVERSATION_ID);
        if (conversationId == null || !conversationId.equals(owningConversationId)) {
            throw new AttachmentAccessDeniedException("Only the conversation a file was uploaded to can put it into a library");
        }
        String oldOwnerKey = meta(root, META_OWNER_KEY) != null ? meta(root, META_OWNER_KEY) : conversationId;
        long[] usage = libraryUsage(newOwner.scope(), newOwner.ownerKey());
        LibraryStoreSupport.checkQuota(usage[0], usage[1], 1, sizeOf(root) + mediaBytesOfLineage(rootRef), limits);
        String slug = LibraryStoreSupport.uniqueSlug(meta.slug(), candidate -> slugTaken(newOwner.ownerKey(), candidate));
        requireHolding(held);
        rekeyLineage(rootRef, newOwner);
        requireHolding(held);
        Date now = new Date();
        var moved = filesCollection.updateOne(Filters.and(Filters.eq("_id", root.getObjectId()), CONVERSATION_OWNED), Updates.combine(
                Updates.set("metadata." + META_OWNER_SCOPE, newOwner.scope().name()),
                Updates.set("metadata." + META_OWNER_KEY, newOwner.ownerKey()),
                Updates.set("metadata." + META_LIBRARY_TITLE, meta.title()),
                Updates.set("metadata." + META_LIBRARY_SLUG, slug),
                Updates.set("metadata." + META_AGENT_SCOPE, meta.agentScope()),
                Updates.set("metadata." + META_CONTRIBUTED_BY, newOwner.ownerUserId()),
                Updates.set("metadata." + META_RETENTION_DAYS, meta.retentionDays()),
                Updates.set("metadata." + META_APPROVED_BY, meta.approvedBy()),
                Updates.set("metadata." + META_ON_BEHALF_OF, meta.onBehalfOf()),
                Updates.set("metadata." + META_SAVED_AT, now),
                Updates.set("metadata." + META_LAST_ACCESSED_AT, now),
                Updates.unset("metadata." + META_REMOVED_AT),
                newOwner.scope() == OwnerScope.TEAM
                        ? Updates.set("metadata." + META_UNFINISHED_ADD_FROM, oldOwnerKey)
                        : Updates.unset("metadata." + META_UNFINISHED_ADD_FROM),
                // The promoting conversation reads it through a grant from now on, in
                // both shapes, like any grantee.
                Updates.addToSet("metadata." + META_GRANTS, owningConversationId)));
        if (moved.getMatchedCount() == 0) {
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        return oldOwnerKey;
    }

    @Override
    public LibraryEntry moveOwner(String storageRef, String oldOwnerKey, OwnerRef newOwner) throws AttachmentStoreException {
        LibraryStoreSupport.requireLibraryOwner(newOwner);
        if (newOwner.ownerKey().equals(oldOwnerKey)) {
            throw new IllegalArgumentException("A document moves to another owner, not to its own");
        }
        GridFSFile found = primaryReadBucket.find(Filters.and(refFilter(storageRef), libraryRoots(oldOwnerKey))).first();
        if (found == null) {
            throw new AttachmentNotFoundException("Library document not found: " + storageRef);
        }
        String rootRef = canonicalRef(found);
        LibraryEntry entry;
        // The team's settings come from another store: read before the locks, so a slow
        // read does not eat into the lease the writes below depend on.
        LibraryStoreSupport.Limits limits = libraryLimits(newOwner.scope(), newOwner.ownerKey());
        List<String[]> held = new ArrayList<>();
        try {
            lockAll(List.of(LibraryStoreSupport.bucketLock(newOwner.scope(), newOwner.ownerKey()),
                    new Lock(AttachmentLockOrder.Scope.SOURCE, rootRef)), held);
            GridFSFile root = primaryReadBucket.find(Filters.and(Filters.eq("_id", found.getObjectId()), libraryRoots(oldOwnerKey))).first();
            if (root == null) {
                throw new AttachmentNotFoundException("Library document not found: " + storageRef);
            }
            long[] usage = libraryUsage(newOwner.scope(), newOwner.ownerKey());
            LibraryStoreSupport.checkQuota(usage[0], usage[1], 1, sizeOf(root) + mediaBytesOfLineage(rootRef), limits);
            String slug = LibraryStoreSupport.uniqueSlug(meta(root, META_LIBRARY_SLUG), candidate -> slugTaken(newOwner.ownerKey(), candidate));
            // Still the holder of both locks? The usage above is only true while they are
            // held: a mover that stalled past its lease may have been taken over by one
            // that filled the team since. Checked again before the root is rewritten, so
            // neither the lineage rekey nor the root update runs on a lapsed claim.
            requireHolding(held);
            rekeyLineage(rootRef, newOwner);
            requireHolding(held);
            var moved = filesCollection.updateOne(Filters.and(Filters.eq("_id", root.getObjectId()), libraryRoots(oldOwnerKey)), Updates.combine(
                    Updates.set("metadata." + META_OWNER_SCOPE, newOwner.scope().name()),
                    Updates.set("metadata." + META_OWNER_KEY, newOwner.ownerKey()),
                    Updates.set("metadata." + META_LIBRARY_SLUG, slug),
                    Updates.set("metadata." + META_SAVED_AT, new Date()),
                    // A document that moved on is nobody's half-done add any more.
                    Updates.unset("metadata." + META_UNFINISHED_ADD_FROM)));
            if (moved.getMatchedCount() == 0) {
                throw new AttachmentNotFoundException("Library document not found: " + storageRef);
            }
            entry = readEntry(newOwner.ownerKey(), rootRef)
                    .orElseThrow(() -> new AttachmentStoreException("A moved library document could not be read back"));
        } finally {
            releaseAll(held);
        }
        DerivedBlobs.fireOwnerChanged(ownerChangedEvent, new AttachmentOwnerChanged(rootRef, oldOwnerKey, newOwner.ownerKey(), newOwner.scope()));
        return entry;
    }

    @Override
    public Optional<Attachment> unfinishedTeamAdd(String storageRef, String conversationId, OwnerRef newOwner) {
        GridFSFile root = primaryReadBucket.find(Filters.and(refFilter(storageRef), ROOTS_ONLY)).first();
        return root != null && unfinishedAddFrom(root, conversationId, newOwner) != null
                ? Optional.of(toAttachment(root, storageRef))
                : Optional.empty();
    }

    /**
     * The owner key the root moved from, when it is the half-done team add of
     * exactly this conversation, team and adding user, and not removed; else
     * {@code null}.
     */
    private static String unfinishedAddFrom(GridFSFile root, String conversationId, OwnerRef newOwner) {
        Document metadata = root.getMetadata();
        if (metadata == null || newOwner.scope() != OwnerScope.TEAM || newOwner.ownerUserId() == null || conversationId == null) {
            return null;
        }
        boolean same = OwnerScope.fromStored(metadata.getString(META_OWNER_SCOPE)) == OwnerScope.TEAM
                && newOwner.ownerKey().equals(metadata.getString(META_OWNER_KEY))
                && newOwner.ownerUserId().equals(metadata.getString(META_CONTRIBUTED_BY))
                && conversationId.equals(metadata.getString(META_CONVERSATION_ID))
                && metadata.get(META_REMOVED_AT) == null;
        return same ? metadata.getString(META_UNFINISHED_ADD_FROM) : null;
    }

    private Optional<LibraryEntry> readEntry(String ownerKey, String storageRef) {
        GridFSFile file = primaryReadBucket.find(Filters.and(refFilter(storageRef), libraryRoots(ownerKey))).first();
        return file != null ? Optional.of(entry(file)) : Optional.empty();
    }

    private static LibraryEntry entry(GridFSFile file) {
        Document metadata = file.getMetadata() != null ? file.getMetadata() : new Document();
        return new LibraryEntry(canonicalRef(file), metadata.getString(META_LIBRARY_TITLE), metadata.getString(META_LIBRARY_SLUG),
                OwnerScope.fromStored(metadata.getString(META_OWNER_SCOPE)), metadata.getString(META_OWNER_KEY), metadata.getString(META_AGENT_SCOPE),
                metadata.getString(META_CONTRIBUTED_BY), file.getFilename(),
                metadata.getString(META_MIME_TYPE) != null ? metadata.getString(META_MIME_TYPE) : "application/octet-stream", sizeOf(file),
                metadata.getInteger(META_PAGE_COUNT), instant(metadata, META_SAVED_AT), instant(metadata, META_LAST_ACCESSED_AT),
                instant(metadata, META_REMOVED_AT), metadata.getInteger(META_RETENTION_DAYS), metadata.getString(META_APPROVED_BY),
                metadata.getString(META_ON_BEHALF_OF));
    }

    private static Instant instant(Document metadata, String field) {
        Date value = metadata.getDate(field);
        return value != null ? value.toInstant() : null;
    }

    private List<LibraryEntry> entries(Bson filter, Bson sort, int offset, int limit) {
        List<LibraryEntry> entries = new ArrayList<>();
        for (GridFSFile file : primaryReadBucket.find(filter).sort(sort).skip(LibraryStoreSupport.pageOffset(offset))
                .limit(LibraryStoreSupport.pageLimit(limit))) {
            entries.add(entry(file));
        }
        return entries;
    }

    @Override
    public List<LibraryEntry> listByOwner(String ownerKey, String agentScopeOrNull, boolean includeRemoved, int offset, int limit) {
        if (ownerKey == null) {
            return List.of();
        }
        List<Bson> filters = new ArrayList<>(List.of(libraryRoots(ownerKey)));
        if (agentScopeOrNull != null) {
            filters.add(Filters.or(Filters.eq("metadata." + META_AGENT_SCOPE, agentScopeOrNull), Filters.eq("metadata." + META_AGENT_SCOPE, null)));
        }
        if (!includeRemoved) {
            filters.add(Filters.eq("metadata." + META_REMOVED_AT, null));
        }
        return entries(Filters.and(filters), Sorts.orderBy(Sorts.descending("metadata." + META_LAST_ACCESSED_AT),
                Sorts.ascending("metadata." + META_STORAGE_REF)), offset, limit);
    }

    @Override
    public List<LibraryEntry> pageOfLibrary(String ownerKey, String afterStorageRefOrNull, int limit) {
        if (ownerKey == null) {
            return List.of();
        }
        String ref = "metadata." + META_STORAGE_REF;
        Bson filter = libraryRoots(ownerKey);
        if (afterStorageRefOrNull != null) {
            // A file stored before metadata.storageRef existed is named by its _id. Those
            // sort first (a missing field), among themselves by _id.
            filter = Filters.and(filter, ObjectId.isValid(afterStorageRefOrNull)
                    ? Filters.or(Filters.and(Filters.eq(ref, null), Filters.gt("_id", new ObjectId(afterStorageRefOrNull))), Filters.ne(ref, null))
                    : Filters.gt(ref, afterStorageRefOrNull));
        }
        return entries(filter, Sorts.ascending(ref, "_id"), 0, limit);
    }

    @Override
    public Optional<LibraryEntry> getLibraryEntry(String ownerKey, String storageRef) {
        if (ownerKey == null || storageRef == null) {
            return Optional.empty();
        }
        return readEntry(ownerKey, storageRef);
    }

    @Override
    public void touchAccess(String storageRef) {
        filesCollection.updateOne(Filters.and(refFilter(storageRef), LIBRARY_OWNED, ROOTS_ONLY),
                Updates.set("metadata." + META_LAST_ACCESSED_AT, new Date()));
    }

    @Override
    public boolean softRemove(String ownerKey, String storageRef, Instant when) {
        if (when == null) {
            throw new IllegalArgumentException("A soft removal needs its time");
        }
        if (ownerKey == null) {
            return false;
        }
        return filesCollection.updateOne(Filters.and(refFilter(storageRef), libraryRoots(ownerKey), Filters.eq("metadata." + META_REMOVED_AT, null)),
                // A removal ends a half-done add: restoring does not bring it back.
                Updates.combine(Updates.set("metadata." + META_REMOVED_AT, Date.from(when)),
                        Updates.unset("metadata." + META_UNFINISHED_ADD_FROM)))
                .getModifiedCount() > 0;
    }

    @Override
    public boolean restore(String ownerKey, String storageRef) {
        if (ownerKey == null) {
            return false;
        }
        return filesCollection.updateOne(Filters.and(refFilter(storageRef), libraryRoots(ownerKey), Filters.ne("metadata." + META_REMOVED_AT, null)),
                Updates.unset("metadata." + META_REMOVED_AT)).getModifiedCount() > 0;
    }

    @Override
    public long deleteByOwner(String ownerKey) {
        return deleteLibraryRoots(ownerKey, null);
    }

    @Override
    public boolean deleteLibraryDocumentSavedBy(String ownerKey, String storageRef, Instant savedNotAfter) {
        if (savedNotAfter == null) {
            throw new IllegalArgumentException("The purge needs the start of the grace period");
        }
        return storageRef != null && deleteLibraryRoots(ownerKey, storageRef, Filters.lte("metadata." + META_SAVED_AT, Date.from(savedNotAfter))) > 0;
    }

    @Override
    public boolean deleteLibraryDocument(String ownerKey, String storageRef) {
        return storageRef != null && deleteLibraryRoots(ownerKey, storageRef) > 0;
    }

    /**
     * Deletes the library roots of {@code ownerKey} — one, or all of them with
     * {@code storageRef} {@code null} (and then the owner's reservations too) —
     * with their lineage and the grants on them, then their located bytes and one
     * announcement per root. A view stored while this runs is taken back by its
     * writer, which checks its root after the upload.
     */
    private long deleteLibraryRoots(String ownerKey, String storageRef) {
        return deleteLibraryRoots(ownerKey, storageRef, Filters.empty());
    }

    /** With {@code only}, which each root must still match when it is deleted. */
    private long deleteLibraryRoots(String ownerKey, String storageRef, Bson only) {
        if (ownerKey == null) {
            return 0;
        }
        if (storageRef == null) {
            // The library's own reservations; a conversation's (whose owner key is its
            // id) are never the library's, whatever key was passed.
            reservationsCollection.deleteMany(Filters.and(Filters.eq(RESERVATION_OWNER_KEY, ownerKey), Filters.ne(META_CONVERSATION_ID, ownerKey)));
        }
        Bson filter = storageRef != null ? Filters.and(refFilter(storageRef), libraryRoots(ownerKey)) : libraryRoots(ownerKey);
        List<AttachmentRootDeleted> roots = new ArrayList<>();
        List<Map.Entry<BlobLocator, String>> retired = new ArrayList<>();
        // The candidates are read without a lock; each is then deleted under its own
        // source lock — the one moveOwner and promote hold — and read again with the
        // owner condition, so a document moved to another owner meanwhile is skipped,
        // not deleted by the old owner's sweep. One lock at a time: no ordering to
        // keep.
        try {
            for (GridFSFile candidate : primaryReadBucket.find(filter)) {
                List<String[]> held = new ArrayList<>();
                try {
                    lockAll(List.of(new Lock(AttachmentLockOrder.Scope.SOURCE, canonicalRef(candidate))), held);
                    GridFSFile root = primaryReadBucket
                            .find(Filters.and(Filters.eq("_id", candidate.getObjectId()), libraryRoots(ownerKey), only)).first();
                    if (root == null) {
                        continue;
                    }
                    // As a move does before its write: a lapsed lease lets one move this
                    // document while it is deleted here.
                    requireHolding(held);
                    String ref = canonicalRef(root);
                    // The views first, the root last: a view that fails to delete leaves the
                    // root, which this sweep and the reaper still find, instead of views
                    // nothing points to.
                    for (GridFSFile derived : primaryReadBucket.find(Filters.eq("metadata." + META_ROOT_REF, ref))) {
                        deleteFile(derived, retired);
                    }
                    deleteFile(root, retired);
                    // Recorded before the grants go: with the root gone a retry no longer
                    // finds it, so a failure there must not lose the announcement.
                    roots.add(rootDeleted(root, ref));
                    grantsCollection.deleteMany(Filters.eq(GRANT_STORAGE_REF, ref));
                } catch (AttachmentStoreException e) {
                    throw new RuntimeException("Failed to delete library documents", e);
                } finally {
                    releaseAll(held);
                }
            }
        } finally {
            // Also when a later document failed: what was already deleted still gets its
            // blobs discarded and its memory cards and views told, so an erasure that
            // stops part way leaves nothing behind for the documents it did remove.
            if (!roots.isEmpty()) {
                LOGGER.debugf("Deleted %d library documents", roots.size());
            }
            discardAll(retired);
            DerivedBlobs.fireRootDeleted(rootDeletedEvent, roots);
            // A retry of an erasure whose blobs a backend could not delete yet reaches its
            // own tombstones here, so the bytes do not wait for another write to sweep
            // them on an otherwise idle deployment.
            try {
                if (storageRef == null) {
                    sweepOwnerTombstones(ownerKey);
                }
            } catch (RuntimeException e) {
                LOGGER.debugf("Sweeping the library owner's tombstones failed: %s", e.getClass().getSimpleName());
            }
        }
        return roots.size();
    }

    @Override
    public List<LibraryEntry> expired(Instant now, int offset, int limit) {
        if (now == null) {
            throw new IllegalArgumentException("Expiry is decided at a given time");
        }
        // Retention counts from the last access; a document without its own retention
        // has the deployment's, and zero (its own or the default) never runs out. The
        // arithmetic runs on the server, so no document is read to decide.
        Document retention = new Document("$ifNull", List.of("$metadata." + META_RETENTION_DAYS, Math.max(0, libraryRetentionDays)));
        Document expiresAt = new Document("$add",
                List.of("$metadata." + META_LAST_ACCESSED_AT, new Document("$multiply", List.of(retention, 86_400_000L))));
        Bson due = Filters.expr(new Document("$and", List.of(new Document("$gt", List.of(retention, 0)),
                new Document("$lte", List.of(expiresAt, Date.from(now))))));
        // A soft-removed document is the purge's (removedBefore): its grace period
        // keeps it restorable whatever its retention. A team's document is not expired
        // here: its retention is the team's (expiredOfTeam).
        Bson userOwned = Filters.eq("metadata." + META_OWNER_SCOPE, OwnerScope.USER.name());
        return entries(Filters.and(userOwned, ROOTS_ONLY, Filters.exists("metadata." + META_SAVED_AT),
                Filters.eq("metadata." + META_REMOVED_AT, null), due),
                Sorts.orderBy(Sorts.ascending("metadata." + META_LAST_ACCESSED_AT), Sorts.ascending("metadata." + META_STORAGE_REF)), offset, limit);
    }

    private static final Bson TEAM_OWNED = Filters.eq("metadata." + META_OWNER_SCOPE, OwnerScope.TEAM.name());

    @Override
    public List<LibraryEntry> expiredOfTeam(String ownerKey, int teamRetentionDays, Instant now, int offset, int limit) {
        if (now == null) {
            throw new IllegalArgumentException("Expiry is decided at a given time");
        }
        if (ownerKey == null) {
            return List.of();
        }
        // The shorter of the two bounds that are set; null when neither is. $min
        // ignores null.
        Document own = new Document("$cond", List.of(new Document("$gt", List.of("$metadata." + META_RETENTION_DAYS, 0)),
                "$metadata." + META_RETENTION_DAYS, new BsonNull()));
        Document retention = new Document("$min", Arrays.asList(own, teamRetentionDays > 0 ? teamRetentionDays : new BsonNull()));
        Document expiresAt = new Document("$add",
                List.of("$metadata." + META_LAST_ACCESSED_AT, new Document("$multiply", List.of(retention, 86_400_000L))));
        Bson due = Filters.expr(new Document("$and", List.of(new Document("$gt", List.of(retention, 0)),
                new Document("$lte", List.of(expiresAt, Date.from(now))))));
        return entries(Filters.and(libraryRoots(ownerKey), TEAM_OWNED, Filters.eq("metadata." + META_REMOVED_AT, null), due),
                Sorts.orderBy(Sorts.ascending("metadata." + META_LAST_ACCESSED_AT), Sorts.ascending("metadata." + META_STORAGE_REF)), offset, limit);
    }

    @Override
    public List<LibraryEntry> teamDocumentsContributedBy(String contributor, int offset, int limit) {
        if (contributor == null) {
            return List.of();
        }
        return entries(Filters.and(TEAM_OWNED, ROOTS_ONLY, Filters.eq("metadata." + META_CONTRIBUTED_BY, contributor)),
                Sorts.ascending("_id"), offset, limit);
    }

    @Override
    public long pseudonymizeTeamReferences(String userId, String pseudonym, boolean contributions) {
        LibraryStoreSupport.requirePseudonym(userId, pseudonym);
        replaceTeamReference(META_APPROVED_BY, userId, pseudonym);
        replaceTeamReference(META_ON_BEHALF_OF, userId, pseudonym);
        clearTeamUploader(userId);
        // Last: it is what a retry finds the documents by.
        return contributions
                ? filesCollection.updateMany(Filters.and(TEAM_OWNED, Filters.eq("metadata." + META_CONTRIBUTED_BY, userId)),
                        Updates.combine(Updates.set("metadata." + META_CONTRIBUTED_BY, pseudonym),
                                Updates.unset("metadata." + META_UNFINISHED_ADD_FROM)))
                        .getModifiedCount()
                : 0;
    }

    /**
     * Removes the uploader from the person's files in team libraries, one lineage
     * at a time under its source lock: {@code storeDerived} holds it while it
     * copies the root's uploader onto a view.
     */
    private void clearTeamUploader(String userId) {
        Bson uploadedByThem = Filters.and(TEAM_OWNED, Filters.eq("metadata." + META_USER_ID, userId));
        Set<String> lineages = new LinkedHashSet<>();
        for (GridFSFile file : primaryReadBucket.find(uploadedByThem)) {
            lineages.add(meta(file, META_ROOT_REF) != null ? meta(file, META_ROOT_REF) : canonicalRef(file));
        }
        for (String rootRef : lineages) {
            List<String[]> held = new ArrayList<>();
            try {
                lockAll(List.of(new Lock(AttachmentLockOrder.Scope.SOURCE, rootRef)), held);
                filesCollection.updateMany(
                        Filters.and(uploadedByThem, Filters.or(Filters.eq("metadata." + META_ROOT_REF, rootRef), refFilter(rootRef))),
                        Updates.unset("metadata." + META_USER_ID));
            } catch (AttachmentStoreException e) {
                throw new IllegalStateException("Could not remove the uploader from team documents; retry", e);
            } finally {
                releaseAll(held);
            }
        }
    }

    private void replaceTeamReference(String field, String userId, String pseudonym) {
        filesCollection.updateMany(Filters.and(TEAM_OWNED, Filters.eq("metadata." + field, userId)), Updates.set("metadata." + field, pseudonym));
    }

    @Override
    public long revokeTeamGrants(String conversationId, Collection<String> keptOwnerKeys) {
        if (conversationId == null) {
            return 0;
        }
        Set<String> held = new LinkedHashSet<>();
        for (Document grant : grantsCollection.find(Filters.eq(GRANT_CONVERSATION_ID, conversationId))
                .projection(Projections.include(GRANT_STORAGE_REF))) {
            if (grant.getString(GRANT_STORAGE_REF) != null) {
                held.add(grant.getString(GRANT_STORAGE_REF));
            }
        }
        List<ObjectId> heldIds = held.stream().filter(ObjectId::isValid).map(ObjectId::new).toList();
        Bson notKept = Filters.nin("metadata." + META_OWNER_KEY, keptOwnerKeys == null ? List.of() : keptOwnerKeys);
        Bson teamRoots = Filters.and(TEAM_OWNED, ROOTS_ONLY, notKept,
                Filters.or(Filters.eq("metadata." + META_GRANTS, conversationId), Filters.in("metadata." + META_STORAGE_REF, held),
                        Filters.in("_id", heldIds)));
        long withdrawn = 0;
        for (GridFSFile root : primaryReadBucket.find(teamRoots)) {
            // With the owner condition: moved to a kept team since it was listed, it
            // keeps its grant.
            if (filesCollection.updateOne(Filters.and(Filters.eq("_id", root.getObjectId()), notKept),
                    Updates.pull("metadata." + META_GRANTS, conversationId)).getMatchedCount() == 0) {
                continue;
            }
            removeGrant(canonicalRef(root), conversationId);
            withdrawn++;
        }
        return withdrawn;
    }

    @Override
    public long revokeGrantsOfTeam(String ownerKey) {
        if (ownerKey == null) {
            return 0;
        }
        long withdrawn = 0;
        for (GridFSFile root : primaryReadBucket.find(Filters.and(libraryRoots(ownerKey), TEAM_OWNED))) {
            // Moved to another team since it was listed: that team's grants now.
            if (primaryReadBucket.find(Filters.and(Filters.eq("_id", root.getObjectId()), libraryRoots(ownerKey))).first() == null) {
                continue;
            }
            // An empty array, as a file is born with.
            long legacy = filesCollection
                    .updateOne(Filters.and(Filters.eq("_id", root.getObjectId()), libraryRoots(ownerKey),
                            Filters.exists("metadata." + META_GRANTS + ".0")),
                            Updates.set("metadata." + META_GRANTS, List.of()))
                    .getModifiedCount();
            long rows = grantsCollection.deleteMany(Filters.eq(GRANT_STORAGE_REF, canonicalRef(root))).getDeletedCount();
            if (legacy + rows > 0) {
                withdrawn++;
            }
        }
        return withdrawn;
    }

    @Override
    public List<LibraryEntry> removedBefore(Instant cutoff, int offset, int limit) {
        if (cutoff == null) {
            throw new IllegalArgumentException("A purge needs its cutoff");
        }
        return entries(Filters.and(LIBRARY_OWNED, ROOTS_ONLY, Filters.lt("metadata." + META_REMOVED_AT, Date.from(cutoff))),
                Sorts.orderBy(Sorts.ascending("metadata." + META_REMOVED_AT), Sorts.ascending("metadata." + META_STORAGE_REF)), offset, limit);
    }

    @Override
    public InputStream openLibraryRange(String ownerKey, String storageRef, long offset, long length) throws AttachmentStoreException {
        BlobStreams.requireValidRange(offset, length);
        if (ownerKey == null || storageRef == null) {
            throw new AttachmentNotFoundException("Attachment not found");
        }
        // The owner predicate is the authorization: a library root of this owner key,
        // nothing else.
        GridFSFile file = primaryReadBucket.find(Filters.and(refFilter(storageRef), libraryRoots(ownerKey))).first();
        if (file == null) {
            throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
        }
        BlobLocator locator = locatorOf(file);
        try {
            if (locator == null) {
                InputStream in = gridFSBucket.openDownloadStream(file.getObjectId());
                try {
                    in.skipNBytes(Math.min(offset, file.getLength()));
                } catch (IOException | RuntimeException e) {
                    in.close();
                    throw e;
                }
                return BlobStreams.limit(in, length);
            }
            return BlobStreams.wholeRange(openLocated(locator, offset, length), sizeOf(file), offset, length);
        } catch (IOException e) {
            throw new AttachmentStoreException("Failed to open the attachment's bytes", e);
        }
    }

    @Override
    public List<ViewSummary> libraryViews(String ownerKey, String storageRef) {
        if (ownerKey == null || storageRef == null) {
            return List.of();
        }
        Optional<LibraryEntry> entry = readEntry(ownerKey, storageRef);
        if (entry.isEmpty()) {
            return List.of();
        }
        Map<String, long[]> byKind = new TreeMap<>();
        for (GridFSFile view : primaryReadBucket.find(Filters.eq("metadata." + META_ROOT_REF, entry.get().storageRef()))) {
            String kind = meta(view, META_KIND);
            long[] sums = byKind.computeIfAbsent(kind != null ? kind : "UNKNOWN", k -> new long[2]);
            sums[0]++;
            sums[1] += sizeOf(view);
        }
        List<ViewSummary> views = new ArrayList<>();
        byKind.forEach((kind, sums) -> views.add(new ViewSummary(kind, sums[0], sums[1])));
        return views;
    }

    @Override
    public Optional<LibraryEntry> libraryEntryBySlug(String ownerKey, String agentScopeOrNull, String slug) {
        if (ownerKey == null || slug == null) {
            return Optional.empty();
        }
        List<Bson> filters = new ArrayList<>(List.of(libraryRoots(ownerKey), Filters.eq("metadata." + META_LIBRARY_SLUG, slug),
                Filters.eq("metadata." + META_REMOVED_AT, null)));
        if (agentScopeOrNull != null) {
            filters.add(Filters.in("metadata." + META_AGENT_SCOPE, agentScopeOrNull, null));
        }
        return Optional.ofNullable(primaryReadBucket.find(Filters.and(filters)).first()).map(GridFsAttachmentStore::entry);
    }

    // ------------------------------------------------------- quota reservations

    @Override
    public QuotaReservation reserve(
                                    OwnerRef owner, String conversationId, String userId, long bytes, int count, Duration ttl,
                                    QuotaMode mode)
            throws AttachmentStoreException {
        QuotaReservation.validateRequest(owner, conversationId, userId, bytes, count, ttl, mode);
        // A large upload's bytes are the user's to carry, not the conversation's.
        long conversationBytes = mode == QuotaMode.LARGE_PER_USER ? 0 : bytes;
        // The conversation's byte limit is not this upload's to enforce either: a
        // conversation already over a lowered cap would refuse a large upload that adds
        // nothing to it. The file count and both user checks still apply.
        long conversationBytesLimit = mode == QuotaMode.LARGE_PER_USER ? 0 : maxTotalBytesPerConversation;
        boolean conversationQuota = maxPerConversation > 0 || maxTotalBytesPerConversation > 0;
        boolean userQuota = userId != null && (maxPerUser > 0 || maxTotalBytesPerUser > 0);
        String id = UUID.randomUUID().toString();
        List<String[]> held = new ArrayList<>();
        try {
            // The conversation lock even with its quota off: it is what orders a
            // reservation against the conversation's erasure (deleteByConversation)
            lockAll(bucketLocks(conversationId, userQuota ? userId : null), held);
            // Every reserve sweeps, whether quotas are on or not; the TTL index is only
            // the backstop, as its monitor runs once a minute. Expired reservations no
            // longer count, so this keeps the collection small, not the quota right.
            reservationsCollection.deleteMany(EXPIRED_RESERVATION);
            if (conversationQuota) {
                long[] usage = usage(META_CONVERSATION_ID, conversationId);
                AttachmentQuotas.check(AttachmentQuotaExceededException.SCOPE_CONVERSATION, usage[0], usage[1], count, conversationBytes,
                        maxPerConversation, conversationBytesLimit);
            }
            if (userQuota) {
                long[] usage = usage(META_USER_ID, userId);
                AttachmentQuotas.check(AttachmentQuotaExceededException.SCOPE_USER, usage[0], usage[1], count, bytes, maxPerUser,
                        maxTotalBytesPerUser);
            }
            // The expiry from the server's clock ($$NOW), in a pipeline update: no node's
            // clock decides how long a reservation counts. Values go in as $literal, so
            // nothing a caller passes is read as a field path.
            Document fields = new Document(RESERVATION_OWNER_KEY, literal(owner.ownerKey()))
                    .append(META_CONVERSATION_ID, literal(conversationId))
                    .append(META_USER_ID, literal(userId))
                    .append(RESERVATION_BYTES, literal(bytes))
                    .append(RESERVATION_COUNT, literal(count))
                    .append(RESERVATION_QUOTA_MODE, literal(mode.stored()))
                    .append(RESERVATION_CREATED_AT, "$$NOW")
                    .append(RESERVATION_EXPIRES_AT, new Document("$add", List.of("$$NOW", ttl.toMillis())));
            // One operation writes it and returns it with its server-stamped expiry: a
            // separate read that failed would lose the id, and with it the release.
            Document stored = reservationsCollection.findOneAndUpdate(Filters.eq("_id", id), List.of(new Document("$set", fields)),
                    new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
            if (stored == null) {
                throw new AttachmentStoreException("Failed to reserve attachment quota");
            }
            // Still the holder of every lock it checked the quotas under? One that
            // stalled past its lease may have been taken over by another writer, which
            // then checked the quotas without this reservation; it must not stay. The
            // check runs after the write is visible, so a writer that took a lock over
            // before it saw this reservation, and one that took it over later counts it.
            if (!holdsAll(held)) {
                reservationsCollection.deleteOne(Filters.eq("_id", id));
                throw new AttachmentBusyException("Too many concurrent uploads for this conversation. Please retry.");
            }
            return new QuotaReservation(id, owner.ownerKey(), bytes, count, stored.getDate(RESERVATION_EXPIRES_AT).toInstant());
        } finally {
            releaseAll(held);
        }
    }

    private static Document literal(Object value) {
        return new Document("$literal", value);
    }

    @Override
    public void release(String reservationId) {
        reservationsCollection.deleteOne(Filters.eq("_id", reservationId));
    }

    /**
     * Under the reservation's bucket locks (conversation → user): the blob must be
     * visible in its buckets and fit, then the reservation goes. The blob is never
     * removed here; a refused conversion leaves it to its writer.
     */
    @Override
    public void convert(String reservationId, String storageRef) throws AttachmentStoreException {
        Document reservation = reservationsCollection.find(Filters.eq("_id", reservationId)).first();
        if (reservation == null) {
            throw reservationGone();
        }
        String conversationId = reservation.getString(META_CONVERSATION_ID);
        String userId = reservation.getString(META_USER_ID);
        List<String[]> held = new ArrayList<>();
        try {
            lockAll(bucketLocks(conversationId, userId), held);
            Document live = reservationsCollection.find(Filters.and(Filters.eq("_id", reservationId), LIVE_RESERVATION)).first();
            if (live == null) {
                throw reservationGone();
            }
            GridFSFile blob = primaryReadBucket.find(Filters.and(refFilter(storageRef), ROOTS_ONLY,
                    Filters.eq("metadata." + META_CONVERSATION_ID, conversationId), Filters.eq("metadata." + META_USER_ID, userId))).first();
            if (blob == null) {
                throw new AttachmentNotFoundException("No upload " + storageRef + " in the buckets of this quota reservation");
            }
            if (((Number) live.get(RESERVATION_COUNT)).intValue() < 1) {
                throw noFileReserved();
            }
            long reserved = ((Number) live.get(RESERVATION_BYTES)).longValue();
            if (sizeOf(blob) > reserved) {
                throw new AttachmentQuotaExceededException(AttachmentQuotaExceededException.SCOPE_RESERVATION,
                        "The upload (%d bytes) is larger than the %d bytes reserved for it".formatted(sizeOf(blob), reserved));
            }
            // Released, swept or expired since the check above: neither a release nor a
            // sweep takes the bucket locks, and expiry needs none, so the delete is what
            // tells whether the reservation was still there, and still live, to convert
            if (reservationsCollection.deleteOne(Filters.and(Filters.eq("_id", reservationId), LIVE_RESERVATION)).getDeletedCount() == 0) {
                throw reservationGone();
            }
        } finally {
            releaseAll(held);
        }
    }

    private static AttachmentQuotaExceededException noFileReserved() {
        return new AttachmentQuotaExceededException(AttachmentQuotaExceededException.SCOPE_RESERVATION,
                "The quota reservation for this upload holds no file, so it cannot cover an upload");
    }

    private static AttachmentQuotaExceededException reservationGone() {
        return new AttachmentQuotaExceededException(AttachmentQuotaExceededException.SCOPE_RESERVATION,
                "The quota reservation for this upload expired or was released before the upload completed. Please retry.");
    }

    /** The bucket locks of a write; a {@code null} id is a bucket not locked. */
    private static List<Lock> bucketLocks(String conversationId, String userId) {
        List<Lock> locks = new ArrayList<>();
        locks.add(new Lock(AttachmentLockOrder.Scope.CONVERSATION, conversationId));
        locks.add(new Lock(AttachmentLockOrder.Scope.USER, userId));
        return locks;
    }

    /**
     * Takes the lease locks {@code wanted} needs, in the one order every writer
     * uses ({@link AttachmentLockOrder}), recording each in {@code held} for
     * {@link #releaseAll}. The keys are the ones this store has always used, so a
     * node of an older release serializes on the same locks.
     */
    private void lockAll(List<Lock> wanted, List<String[]> held) throws AttachmentStoreException {
        for (Lock lock : AttachmentLockOrder.ordered(wanted)) {
            String key = lockKey(lock);
            held.add(new String[]{key, acquireLock(key)});
        }
    }

    static String lockKey(Lock lock) {
        return lock.scope() == AttachmentLockOrder.Scope.SOURCE
                ? SOURCE_LOCK_KEY_PREFIX + lock.id()
                : lock.scope().name().toLowerCase(Locale.ROOT) + ":" + lock.id();
    }

    /**
     * Take the quota lock {@code key}, waiting up to {@link #LOCK_WAIT_MILLIS}.
     *
     * @return the holder token that releases it
     */
    String acquireLock(String key) throws AttachmentStoreException {
        String token = UUID.randomUUID().toString();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LOCK_WAIT_MILLIS);
        while (true) {
            long now = System.currentTimeMillis();
            try {
                locksCollection.insertOne(new Document("_id", key).append("owner", token)
                        .append("expiresAt", new Date(now + LOCK_LEASE_MILLIS)));
                return token;
            } catch (MongoWriteException e) {
                if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                    throw new AttachmentStoreException("Could not take the attachment quota lock", e);
                }
            }
            // Held. Take it over only if its lease has run out — its holder died.
            Document stale = locksCollection.findOneAndUpdate(
                    Filters.and(Filters.eq("_id", key), Filters.lt("expiresAt", new Date(now))),
                    Updates.combine(Updates.set("owner", token), Updates.set("expiresAt", new Date(now + LOCK_LEASE_MILLIS))));
            if (stale != null) {
                LOGGER.warnf("Took over an expired attachment quota lock for %s", sanitize(key));
                return token;
            }
            if (System.nanoTime() > deadline) {
                throw new AttachmentBusyException("Too many concurrent uploads for this " + key.substring(0, key.indexOf(':'))
                        + ". Please retry.");
            }
            try {
                Thread.sleep(LOCK_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AttachmentStoreException("Interrupted while waiting for the attachment quota lock", e);
            }
        }
    }

    /**
     * Refuses a write whose locks have lapsed: another writer may have taken them
     * over.
     */
    private void requireHolding(List<String[]> held) throws AttachmentStoreException {
        if (!holdsAll(held)) {
            throw new AttachmentBusyException("The library was being changed concurrently. Please retry.");
        }
    }

    /** Whether every one of these locks is still held by the token that took it. */
    boolean holdsAll(List<String[]> held) {
        for (String[] lock : held) {
            if (locksCollection.find(Filters.and(Filters.eq("_id", lock[0]), Filters.eq("owner", lock[1]))).first() == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * Release a lock this holder still owns; a lease taken over by another is left
     * alone.
     */
    void releaseLock(String key, String token) {
        try {
            locksCollection.deleteOne(Filters.and(Filters.eq("_id", key), Filters.eq("owner", token)));
        } catch (RuntimeException e) {
            // Its lease expires on its own; the next upload takes it over then.
            LOGGER.warnf("Could not release the attachment quota lock for %s: %s", sanitize(key), sanitize(e.getMessage()));
        }
    }

    /**
     * Reads where the deployment's read preference says, and asks the primary again
     * on a miss: a ref just returned by {@code findDerived}, {@code
     * listDerived} or a store (all of which read the primary) may not have reached
     * a lagging secondary yet, and must not be reported as not found.
     */
    private GridFSFile findFileByRef(String storageRef) throws AttachmentStoreException {
        Bson filter = refFilter(storageRef);
        return reading(() -> {
            GridFSFile file = gridFSBucket.find(filter).first();
            return file != null || primaryReadBucket == gridFSBucket ? file : primaryReadBucket.find(filter).first();
        });
    }

    /**
     * What {@code query} answers; the driver's failure is the store's, as in the
     * PostgreSQL store: a caller tells a database that is away from another error
     * by the cause.
     */
    private static <R> R reading(Supplier<R> query) throws AttachmentStoreException {
        try {
            return query.get();
        } catch (MongoException e) {
            throw new AttachmentStoreException("Could not read an attachment", e);
        }
    }

    private Bson refFilter(String storageRef) {
        if (ObjectId.isValid(storageRef)) {
            // Match the modern UUID metadata ref or a legacy plain-ObjectId ref.
            return Filters.or(
                    Filters.eq("metadata." + META_STORAGE_REF, storageRef),
                    Filters.eq("_id", new ObjectId(storageRef)));
        }
        return Filters.eq("metadata." + META_STORAGE_REF, storageRef);
    }

    /**
     * The reference grant rows are keyed by: {@code metadata.storageRef}, or the
     * ObjectId hex of a blob stored before it existed.
     */
    private static String canonicalRef(GridFSFile file) {
        Document metadata = file.getMetadata();
        String ref = metadata != null ? metadata.getString(META_STORAGE_REF) : null;
        if (ref != null) {
            return ref;
        }
        return file.getObjectId() != null ? file.getObjectId().toHexString() : null;
    }

    /**
     * Owner-or-grant on the root. A stranger asking for a root is denied (the
     * established answer); one asking for a derived blob — or for a blob whose root
     * is gone — is told it does not exist, so a view's reference is no oracle.
     */
    private void authorize(GridFSFile file, String storageRef, String requester) throws AttachmentStoreException {
        if (meta(file, META_ROOT_REF) != null) {
            readableRootOf(file, requester, storageRef);
            return;
        }
        if (mayRead(file, requester)) {
            return;
        }
        if (OwnerScope.fromStored(meta(file, META_OWNER_SCOPE)) != OwnerScope.CONVERSATION) {
            if (isRemovedLibraryRoot(file)) {
                // Hidden while removed, from the conversations that opened it too.
                throw new AttachmentNotFoundException("Attachment not found: " + storageRef);
            }
            throw new AttachmentAccessDeniedException("Access denied: this library document has not been opened in this conversation");
        }
        // The owner is deliberately not named: this text reaches clients, and an owning
        // conversation id would tell a prober who holds a legacy blob. The requester is
        // the caller's own id.
        throw new AttachmentAccessDeniedException("Cross-conversation access denied: requested from '%s'".formatted(requester));
    }

    /** A soft-removed library document: no grant reads it until it is restored. */
    private static boolean isRemovedLibraryRoot(GridFSFile root) {
        Document metadata = root.getMetadata();
        return metadata != null && metadata.get(META_REMOVED_AT) != null
                && OwnerScope.fromStored(metadata.getString(META_OWNER_SCOPE)) != OwnerScope.CONVERSATION;
    }

    /**
     * Owner or grantee of a root file, in either grant shape. A soft-removed
     * library document is read by nobody through its grants, which stay, so a
     * restore gives the conversations that opened it their access back.
     */
    private boolean mayRead(GridFSFile root, String requester) {
        if (isRemovedLibraryRoot(root)) {
            return false;
        }
        Document metadata = root.getMetadata();
        // Fails closed, as the PostgreSQL store does: a blob with no recorded owner
        // (a pre-ownership legacy blob) used to be readable by any conversation that
        // knew its reference. Ownership that cannot be established is not ownership.
        // And only a conversation-owned root is its conversation's own: a library
        // document is read through a grant, even by the conversation it came from.
        String owner = metadata != null ? metadata.getString(META_CONVERSATION_ID) : null;
        if (owner != null && owner.equals(requester) && OwnerScope.fromStored(meta(root, META_OWNER_SCOPE)) == OwnerScope.CONVERSATION) {
            return true;
        }
        List<String> grants = metadata != null ? metadata.getList(META_GRANTS, String.class) : null;
        if (grants != null && grants.contains(requester)) {
            return true;
        }
        String ref = canonicalRef(root);
        return requester != null && ref != null && grantsCollection.countDocuments(
                Filters.and(Filters.eq(GRANT_STORAGE_REF, ref), Filters.eq(GRANT_CONVERSATION_ID, requester))) > 0;
    }

    @Override
    public Optional<LibraryEntry> teamDocument(String storageRef) {
        if (storageRef == null) {
            return Optional.empty();
        }
        return entries(Filters.and(TEAM_OWNED, ROOTS_ONLY, refFilter(storageRef)), Sorts.ascending("_id"), 0, 1).stream().findFirst();
    }
}
