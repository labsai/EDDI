/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.configs.groups.mongo.GroupConversationStore;
import ai.labs.eddi.configs.migration.IMigrationLogStore;
import ai.labs.eddi.configs.migration.MigrationLogStore;
import ai.labs.eddi.engine.attachments.AttachmentGrantBackfill;
import ai.labs.eddi.engine.attachments.AttachmentLockOrder;
import ai.labs.eddi.engine.attachments.AttachmentLockOrder.Lock;
import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.LibraryStoreContract;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.attachments.LibraryStoreSupport;
import ai.labs.eddi.engine.attachments.AttachmentStoreContract;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.DerivedCaps;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.RecordingEvent;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.attachments.IAttachmentGrantMigration;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.PdfLikeStream;
import ai.labs.eddi.engine.attachments.QuotaMode;
import ai.labs.eddi.engine.attachments.QuotaReservationContract;
import ai.labs.eddi.engine.attachments.StreamingAttachmentStoreContract;
import ai.labs.eddi.engine.attachments.TeamLibraryPolicy;
import ai.labs.eddi.engine.attachments.blob.BlobBackendSelector;
import ai.labs.eddi.engine.attachments.blob.FaultInjectingBlobBackend;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.codecs.configuration.CodecRegistries;
import org.bson.codecs.pojo.PojoCodecProvider;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import jakarta.enterprise.inject.Instance;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Set;

import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link GridFsAttachmentStore} against a real MongoDB (Testcontainers): the
 * shared {@link AttachmentStoreContract}, plus the grant indexes and a blob
 * stored before {@code storageRef} existed.
 */
@DisplayName("Attachment store (MongoDB GridFS)")
class GridFsAttachmentStoreIT extends MongoTestBase
        implements
            AttachmentStoreContract,
            QuotaReservationContract,
            StreamingAttachmentStoreContract,
            LibraryStoreContract {

    private GridFsAttachmentStore store;

    @BeforeEach
    void setUp() {
        dropCollections("attachments.files", "attachments.chunks", GridFsAttachmentStore.LOCKS_COLLECTION,
                GridFsAttachmentStore.GRANTS_COLLECTION, GridFsAttachmentStore.BACKFILL_COLLECTION, GridFsAttachmentStore.RESERVATIONS_COLLECTION,
                GridFsAttachmentStore.TOMBSTONES_COLLECTION, GridFsBlobBackend.BUCKET_NAME + ".files", GridFsBlobBackend.BUCKET_NAME + ".chunks",
                "migrationlog",
                "groupconversations");
        store = new GridFsAttachmentStore(getDatabase());
        store.maxSizeBytes = 1_048_576;
        setQuotas(0, 0, 0, 0);
        rootDeleted = new RecordingEvent<>();
        store.rootDeletedEvent = rootDeleted;
        ownerChanged = new RecordingEvent<>();
        store.ownerChangedEvent = ownerChanged;
        setLibraryLimits(LibraryStoreSupport.Limits.defaults());
        setTeamLibraryLimits(LibraryStoreSupport.DEFAULT_MAX_PER_TEAM, LibraryStoreSupport.DEFAULT_MAX_TOTAL_BYTES_PER_TEAM);
        setTeamLibraryPolicy(null);
        store.ensureIndexes();
        store.ensureLineageIndexes();
        store.ensureLibraryIndexes();
        // The real GridFS backend, with 255 KiB chunks so a large test file spans
        // several.
        blobBackend = new FaultInjectingBlobBackend(new GridFsBlobBackend(getDatabase(), 255 * 1024));
        store.blobBackends = BlobBackendSelector.of(blobBackend);
        // Production reads MigrationLog through its POJO codec; the bare test client
        // has none.
        migrationLog = new MigrationLogStore(getDatabase().withCodecRegistry(CodecRegistries.fromRegistries(getDatabase().getCodecRegistry(),
                CodecRegistries.fromProviders(PojoCodecProvider.builder().automatic(true).build()))));
        groupConversations = new GroupConversationStore(new MongoResourceStorageFactory(getDatabase()), documentBuilder);
    }

    private MigrationLogStore migrationLog;
    private FaultInjectingBlobBackend blobBackend;

    @Override
    public FaultInjectingBlobBackend blobBackend() {
        return blobBackend;
    }

    @Override
    public void setMaxSizeBytes(long maxSizeBytes) {
        store.maxSizeBytes = maxSizeBytes;
    }

    @Override
    public void makeTombstonesDue() {
        tombstones().updateMany(new Document(), List.of(new Document("$set",
                new Document(GridFsAttachmentStore.TOMBSTONE_NOT_BEFORE, new Document("$subtract", List.of("$$NOW", 1000L))))));
    }

    @Override
    public void seedDueTombstone(String key, String ownerKey) {
        tombstones().insertOne(new Document("_id", GridFsBlobBackend.NAME + "/" + key).append(GridFsAttachmentStore.TOMBSTONE_BACKEND,
                GridFsBlobBackend.NAME).append(GridFsAttachmentStore.TOMBSTONE_KEY, key).append(GridFsAttachmentStore.TOMBSTONE_OWNER_KEY, ownerKey)
                .append(GridFsAttachmentStore.TOMBSTONE_ATTEMPTS, 0).append(GridFsAttachmentStore.TOMBSTONE_NOT_BEFORE, new Date(0)));
    }

    @Override
    public List<String> heapProbeArgs() {
        return List.of("mongodb", MONGO.getConnectionString(), getDatabase().getName());
    }

    private static MongoCollection<Document> tombstones() {
        return getDatabase().getCollection(GridFsAttachmentStore.TOMBSTONES_COLLECTION);
    }

    private GroupConversationStore groupConversations;
    private RecordingEvent<AttachmentRootDeleted> rootDeleted;
    private RecordingEvent<AttachmentOwnerChanged> ownerChanged;

    @Override
    @SuppressWarnings("unchecked")
    public void setTeamLibraryPolicy(TeamLibraryPolicy policy) {
        Instance<TeamLibraryPolicy> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(policy != null);
        when(instance.get()).thenReturn(policy);
        store.teamLibraryPolicy = instance;
    }

    @Override
    public void setTeamLibraryLimits(long maxPerTeam, long maxTotalBytesPerTeam) {
        store.teamLibraryMaxPerTeam = maxPerTeam;
        store.teamLibraryMaxTotalBytesPerTeam = maxTotalBytesPerTeam;
    }

    @Override
    public void setLibraryLimits(LibraryStoreSupport.Limits limits) {
        store.libraryMaxPerUser = limits.maxPerOwner();
        store.libraryMaxTotalBytesPerUser = limits.maxTotalBytesPerOwner();
        store.libraryRetentionDays = limits.defaultRetentionDays();
        store.libraryMaxGrantsPerDocument = limits.maxGrantsPerDocument();
    }

    @Override
    public List<AttachmentOwnerChanged> ownerChanges() {
        return ownerChanged.fired();
    }

    @Override
    public String storedUploader(String storageRef) {
        return getDatabase().getCollection("attachments.files").find(Filters.eq("metadata.storageRef", storageRef)).first()
                .get("metadata", Document.class).getString("userId");
    }

    @Override
    public void setLastAccessed(String storageRef, Instant when) {
        assertEquals(1, getDatabase().getCollection("attachments.files")
                .updateOne(Filters.eq("metadata.storageRef", storageRef), Updates.set("metadata.lastAccessedAt", Date.from(when))).getMatchedCount(),
                "no file " + storageRef);
    }

    @Override
    public void seedReservation(String ownerKey, String conversationId) {
        getDatabase().getCollection(GridFsAttachmentStore.RESERVATIONS_COLLECTION).insertOne(new Document("_id", new ObjectId().toHexString())
                .append(GridFsAttachmentStore.RESERVATION_OWNER_KEY, ownerKey).append("conversationId", conversationId)
                .append(GridFsAttachmentStore.RESERVATION_BYTES, 1L).append(GridFsAttachmentStore.RESERVATION_COUNT, 1)
                .append(GridFsAttachmentStore.RESERVATION_EXPIRES_AT, new Date(System.currentTimeMillis() + 3_600_000L)));
    }

    @Override
    public AutoCloseable holdConversationQuotaLock(String conversationId) {
        String key = GridFsAttachmentStore.lockKey(new Lock(AttachmentLockOrder.Scope.CONVERSATION, conversationId));
        MongoCollection<Document> locks = getDatabase().getCollection(GridFsAttachmentStore.LOCKS_COLLECTION);
        locks.insertOne(new Document("_id", key).append("owner", "test").append("expiresAt", new Date(System.currentTimeMillis() + 60_000L)));
        return () -> locks.deleteOne(Filters.and(Filters.eq("_id", key), Filters.eq("owner", "test")));
    }

    @Test
    @DisplayName("an upload that waits too long for another writer's lock is told apart from a store that failed")
    void aHeldLockIsBusy() throws Exception {
        String conversation = new ObjectId().toHexString();
        setQuotas(1_000_000, 0, 0, 0);
        try (AutoCloseable held = holdConversationQuotaLock(conversation)) {
            assertThrows(IAttachmentStore.AttachmentBusyException.class,
                    () -> store.store(new byte[]{1}, "text/plain", "a.txt", conversation, null));
        }
    }

    @Override
    public long reservationsOf(String ownerKey) {
        return getDatabase().getCollection(GridFsAttachmentStore.RESERVATIONS_COLLECTION)
                .countDocuments(Filters.eq(GridFsAttachmentStore.RESERVATION_OWNER_KEY, ownerKey));
    }

    @Override
    public IMigrationLogStore migrationLog() {
        return migrationLog;
    }

    @Override
    public String createGroupConversation() throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setGroupId("g-1");
        gc.setState(GroupConversation.GroupConversationState.CREATED);
        return groupConversations.create(gc);
    }

    @Override
    public AttachmentGrantBackfill backfillWithRealStores() {
        return new AttachmentGrantBackfill(store, migrationLog, new ConversationMemoryStore(getDatabase()), groupConversations);
    }

    @Override
    public void seedGrantRow(String storageRef, String conversationId) {
        grants().insertOne(new Document("storageRef", storageRef).append("conversationId", conversationId).append("createdAt", new Date()));
    }

    @Override
    public IAttachmentStore store() {
        return store;
    }

    @Override
    public IAttachmentGrantMigration migration() {
        return store;
    }

    @Override
    public void setQuotas(long perConversation, long bytesPerConversation, long perUser, long bytesPerUser) {
        store.maxPerConversation = perConversation;
        store.maxTotalBytesPerConversation = bytesPerConversation;
        store.maxPerUser = perUser;
        store.maxTotalBytesPerUser = bytesPerUser;
    }

    @Override
    public void expireReservations() {
        // The server's clock, as the store reads it.
        reservations().updateMany(new Document(), List.of(new Document("$set",
                new Document(GridFsAttachmentStore.RESERVATION_EXPIRES_AT, new Document("$subtract", List.of("$$NOW", 1000L))))));
    }

    @Override
    public Duration storedLifetime(String reservationId) {
        Document stored = reservations().find(new Document("_id", reservationId)).first();
        assertTrue(stored != null, "no reservation " + reservationId);
        return Duration.ofMillis(stored.getDate(GridFsAttachmentStore.RESERVATION_EXPIRES_AT).getTime()
                - stored.getDate(GridFsAttachmentStore.RESERVATION_CREATED_AT).getTime());
    }

    @Override
    public long reservationRows() {
        return reservations().countDocuments();
    }

    @Override
    public String storeUncharged(String conversationId, String userId, byte[] bytes) {
        long[] quotas = {store.maxPerConversation, store.maxTotalBytesPerConversation, store.maxPerUser, store.maxTotalBytesPerUser};
        setQuotas(0, 0, 0, 0);
        try {
            return store.store(bytes, "text/plain", "uncharged.txt", conversationId, "default", userId).storageRef();
        } catch (IAttachmentStore.AttachmentStoreException e) {
            throw new IllegalStateException(e);
        } finally {
            setQuotas(quotas[0], quotas[1], quotas[2], quotas[3]);
        }
    }

    private static MongoCollection<Document> reservations() {
        return getDatabase().getCollection(GridFsAttachmentStore.RESERVATIONS_COLLECTION);
    }

    @Test
    void theReservationIndexesIncludeATtlBackstopOnTheExpiry() {
        store.ensureReservationIndexes();

        List<Document> indexes = reservations().listIndexes().into(new ArrayList<>());
        assertTrue(indexes.stream().anyMatch(index -> index.get("key", Document.class).containsKey(GridFsAttachmentStore.RESERVATION_EXPIRES_AT)
                && Long.valueOf(0).equals(((Number) index.get("expireAfterSeconds")).longValue())), indexes.toString());
    }

    @Override
    public void setDerivedLimits(DerivedCaps.Limits limits) {
        store.derivedMaxPerSource = limits.maxPerSource();
        store.derivedMaxTotalBytesPerSource = limits.maxTotalBytesPerSource();
        store.derivedMaxSlicesPerSource = limits.maxSlicesPerSource();
        store.derivedMaxSliceBytesPerSource = limits.maxSliceBytesPerSource();
        store.derivedMaxTextBytesPerSource = limits.maxTextBytesPerSource();
    }

    @Override
    public List<AttachmentRootDeleted> rootDeletions() {
        return rootDeleted.fired();
    }

    @Override
    public long lineageRows(String rootRef) {
        return files().countDocuments(Filters.eq("metadata.rootRef", rootRef));
    }

    private static MongoCollection<Document> grants() {
        return getDatabase().getCollection(GridFsAttachmentStore.GRANTS_COLLECTION);
    }

    private static MongoCollection<Document> files() {
        return getDatabase().getCollection("attachments.files");
    }

    @Override
    public long grantRowsOn(String storageRef) {
        return grants().countDocuments(Filters.eq("storageRef", storageRef));
    }

    @Override
    public long grantRowsHeldBy(String conversationId) {
        return grants().countDocuments(Filters.eq("conversationId", conversationId));
    }

    @Override
    public List<String> legacyGrantees(String storageRef) {
        Document file = files().find(Filters.eq("metadata.storageRef", storageRef)).first();
        List<String> grants = file == null ? null : file.get("metadata", Document.class).getList("grants", String.class);
        return grants == null ? List.of() : grants;
    }

    @Override
    public long legacyGrantsHeldBy(String conversationId) {
        return files().countDocuments(Filters.eq("metadata.grants", conversationId));
    }

    @Override
    public void seedLegacyGrant(String storageRef, String conversationId) {
        files().updateOne(Filters.eq("metadata.storageRef", storageRef), Updates.addToSet("metadata.grants", conversationId));
    }

    @Override
    public void dropGrantRows() {
        grants().deleteMany(new Document());
    }

    @Test
    void createsTheUniqueGrantIndexAndTheGranteeIndex() {
        List<Document> indexes = grants().listIndexes().into(new ArrayList<>());
        Document pair = indexes.stream().filter(index -> index.get("key", Document.class).keySet().equals(
                Set.of("storageRef", "conversationId"))).findFirst().orElseThrow(() -> new AssertionError(indexes.toString()));
        assertTrue(pair.getBoolean("unique", false), pair.toJson());
        assertTrue(indexes.stream().anyMatch(index -> index.get("key", Document.class).keySet().equals(Set.of("conversationId"))),
                indexes.toString());
    }

    @Test
    void aNullOrNonStringLegacyGranteeDoesNotStopTheBackfill() throws Exception {
        String ref = store.store("odd".getBytes(StandardCharsets.UTF_8), "text/plain", "odd.txt", OWNER, "default", null).storageRef();
        // Legacy data as it may be stored: a null and a non-string next to a real
        // grantee.
        files().updateOne(Filters.eq("metadata.storageRef", ref),
                Updates.set("metadata.grants", Arrays.asList(null, 42, GRANTEE)));

        AttachmentGrantBackfill.Result result = new AttachmentGrantBackfill(store, migrationLog, null, null).run(id -> GRANTEE.equals(id), 500,
                10);

        assertTrue(result.complete(), result.toString());
        assertEquals(1, grantRowsHeldBy(GRANTEE));
    }

    @Test
    void theCompletionMarkerIsWrittenOnceAcrossStarts() throws Exception {
        // The MongoDB migration log has no unique key, and every start runs a pass.
        String ref = store.store("marked".getBytes(StandardCharsets.UTF_8), "text/plain", "m.txt", OWNER, "default", null).storageRef();
        seedLegacyGrant(ref, GRANTEE);
        AttachmentGrantBackfill backfill = new AttachmentGrantBackfill(store, migrationLog, null, null);

        assertTrue(backfill.run(id -> true, 500, 10).complete());
        assertTrue(backfill.run(id -> true, 500, 10).complete());

        assertEquals(1, getDatabase().getCollection("migrationlog").countDocuments(Filters.eq("name", "attachment-grants-backfill-complete")));
    }

    @Test
    void libraryDocumentsStoredBeforeStorageRefExistedArePagedAndTheirOwnersRead() throws Exception {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String ref = store.store(("doc " + i).getBytes(StandardCharsets.UTF_8), "text/plain", "d.txt", OWNER, "default", LIB_USER).storageRef();
            store.promote(ref, OWNER, LIB_MINE, new LibraryMeta("Doc", "doc-" + i, null, null));
            if (i < 3) {
                String hex = files().find(Filters.eq("metadata.storageRef", ref)).first().getObjectId("_id").toHexString();
                files().updateOne(Filters.eq("metadata.storageRef", ref), Updates.unset("metadata.storageRef"));
                expected.add(hex);
            } else {
                expected.add(ref);
            }
        }

        List<String> seen = new ArrayList<>();
        List<LibraryEntry> page = store.pageOfLibrary(LIB_KEY, null, 2);
        while (!page.isEmpty() && seen.size() < 10) {
            page.forEach(entry -> seen.add(entry.storageRef()));
            page = store.pageOfLibrary(LIB_KEY, page.getLast().storageRef(), 2);
        }

        assertEquals(5, seen.size(), "each once: " + seen);
        assertEquals(Set.copyOf(expected), Set.copyOf(seen));
        assertEquals(Set.copyOf(expected), store.currentOwners(expected).keySet());
        assertEquals(LIB_MINE, store.currentOwners(expected).get(expected.getFirst()));
    }

    @Test
    void aBlobStoredBeforeStorageRefExistedIsGrantedListedAndPrunedByItsObjectId() throws Exception {
        IAttachmentStore.Attachment stored = store.store("old blob".getBytes(StandardCharsets.UTF_8), "text/plain", "old.txt", OWNER, "default",
                null);
        // Make it look like a blob from before storageRef: no metadata.storageRef.
        files().updateOne(Filters.eq("metadata.storageRef", stored.storageRef()), Updates.unset("metadata.storageRef"));
        String hex = files().find(Filters.eq("metadata.conversationId", OWNER)).first().getObjectId("_id").toHexString();

        store.grantAccess(hex, GRANTEE);

        assertEquals(1, grantRowsOn(hex), "keyed by the ObjectId hex, the blob's only reference");
        assertArrayEquals("old blob".getBytes(StandardCharsets.UTF_8), store.load(hex, GRANTEE));
        dropGrantRows();
        assertEquals(List.of(hex), store.listAccessible(GRANTEE).stream().map(IAttachmentStore.Attachment::storageRef).toList(),
                "the legacy array still lists it");
        store.grantAccess(hex, GRANTEE);
        files().updateOne(Filters.eq("_id", new ObjectId(hex)), Updates.set("metadata.grants", List.of()));
        assertEquals(List.of(hex), store.listAccessible(GRANTEE).stream().map(IAttachmentStore.Attachment::storageRef).toList(),
                "and so does the grant row, by _id");

        assertEquals(1, store.deleteByConversation(OWNER));
        assertEquals(0, grantRowsOn(hex));
    }

    @Test
    void aViewOfABlobKnownOnlyByItsObjectIdKeepsThatAsItsRootAndDiesWithIt() throws Exception {
        IAttachmentStore.Attachment stored = store.store("old pdf".getBytes(StandardCharsets.UTF_8), "text/plain", "old.txt", OWNER, "default",
                null);
        files().updateOne(Filters.eq("metadata.storageRef", stored.storageRef()),
                Updates.combine(Updates.unset("metadata.storageRef"), Updates.unset("metadata.ownerKey"), Updates.unset("metadata.ownerScope")));
        String hex = files().find(Filters.eq("metadata.conversationId", OWNER)).first().getObjectId("_id").toHexString();
        store.grantAccess(hex, GRANTEE);

        IAttachmentStore.Attachment view = store.storeDerived("text".getBytes(StandardCharsets.UTF_8), "text/plain", "u1.txt",
                Derivation.of(hex, Derivation.Kind.TEXT_PART, "u1"), GRANTEE);

        assertEquals(hex, store.rootOf(view.storageRef(), GRANTEE));
        assertEquals(1, lineageRows(hex));
        assertTrue(store.delete(hex, OWNER));
        assertEquals(0, lineageRows(hex));
        assertEquals(List.of(new AttachmentRootDeleted(hex, OwnerScope.CONVERSATION, OWNER, null)), rootDeletions());
    }

    @Test
    @DisplayName("a slice retried after its eviction never ran finishes the eviction instead of returning it as is")
    void aSliceFoundAsADuplicateFinishesTheEvictionItsFirstAttemptLeft() throws Exception {
        String root = store.store("root".getBytes(StandardCharsets.UTF_8), "text/plain", "r.txt", OWNER, "default", null).storageRef();
        byte[] older = "%PDF-1.4 older".getBytes(StandardCharsets.UTF_8);
        byte[] replacement = "%PDF-1.4 replacement".getBytes(StandardCharsets.UTF_8);
        String olderRef = store.storeDerived(older, "application/pdf", "a.pdf", Derivation.of(root, Derivation.Kind.PDF_SLICE, "p1"), OWNER)
                .storageRef();
        Thread.sleep(20);
        // The state a first attempt leaves when it stored the replacement and stopped
        // before evicting: both slices, over a one-slice budget.
        setDerivedLimits(new DerivedCaps.Limits(0, 0, 2, 0, 0));
        String replacementRef = store.storeDerived(replacement, "application/pdf", "b.pdf", Derivation.of(root, Derivation.Kind.PDF_SLICE, "p2"),
                OWNER).storageRef();
        setDerivedLimits(new DerivedCaps.Limits(0, 0, 1, 0, 0));

        String retried = store.storeDerived(replacement, "application/pdf", "b.pdf", Derivation.of(root, Derivation.Kind.PDF_SLICE, "p2"), OWNER)
                .storageRef();

        assertEquals(replacementRef, retried, "the stored replacement is returned");
        assertEquals(List.of(replacementRef),
                store.listDerived(root, Derivation.Kind.PDF_SLICE, OWNER).stream().map(IAttachmentStore.Attachment::storageRef).toList(),
                "and the slice it replaces is gone: " + olderRef);
    }

    @Test
    @DisplayName("a rewrite retried after it stored the new version and stopped deletes the version it replaces")
    void aRewriteFoundAsADuplicateDeletesTheVersionItsFirstAttemptLeft() throws Exception {
        String root = store.store("root".getBytes(StandardCharsets.UTF_8), "text/plain", "r.txt", OWNER, "default", null).storageRef();
        String olderRef = store.storeDerived("older text".getBytes(StandardCharsets.UTF_8), "text/plain", "u1.txt",
                Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"), OWNER).storageRef();
        Document olderFile = files().find(Filters.eq("metadata.storageRef", olderRef)).first();
        byte[] rewritten = "rewritten text".getBytes(StandardCharsets.UTF_8);
        String rewrittenRef = store.storeDerived(rewritten, "text/plain", "u1.txt", Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"), OWNER)
                .storageRef();
        // The state a first attempt leaves when it stored the new version and stopped
        // before deleting the one it replaces: both, under one key.
        files().insertOne(olderFile);
        assertEquals(2, lineageRows(root));

        String retried = store.storeDerived(rewritten, "text/plain", "u1.txt", Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"), OWNER)
                .storageRef();

        assertEquals(rewrittenRef, retried, "the stored version is returned");
        assertEquals(List.of(rewrittenRef),
                store.listDerived(root, Derivation.Kind.TEXT_PART, OWNER).stream().map(IAttachmentStore.Attachment::storageRef).toList(),
                "and the version it replaces is gone: " + olderRef);
        assertEquals(1, lineageRows(root));
    }

    @Test
    @DisplayName("a retry that finds an older version of its key as the duplicate leaves the newer version in place")
    void aDuplicateNeverDeletesAVersionStoredAfterIt() throws Exception {
        String root = store.store("root".getBytes(StandardCharsets.UTF_8), "text/plain", "r.txt", OWNER, "default", null).storageRef();
        byte[] older = "older text".getBytes(StandardCharsets.UTF_8);
        String olderRef = store.storeDerived(older, "text/plain", "u1.txt", Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"), OWNER)
                .storageRef();
        Document olderFile = files().find(Filters.eq("metadata.storageRef", olderRef)).first();
        Thread.sleep(20);
        String newerRef = store.storeDerived("newer text".getBytes(StandardCharsets.UTF_8), "text/plain", "u1.txt",
                Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"), OWNER).storageRef();
        // Both versions under one key again, the older one with its own upload date.
        files().insertOne(olderFile);

        String retried = store.storeDerived(older, "text/plain", "u1.txt", Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"), OWNER)
                .storageRef();

        assertEquals(olderRef, retried, "the bytes are those of the older version");
        assertTrue(store.listDerived(root, Derivation.Kind.TEXT_PART, OWNER).stream().map(IAttachmentStore.Attachment::storageRef).toList()
                .contains(newerRef), "the version stored after it is not this call's to delete");
    }

    @Test
    @DisplayName("a grant that stalled past its lease does not land on a document another node has moved meanwhile")
    void aGrantIsNotWrittenAfterATakeoverMovedTheDocument() throws Exception {
        String root = fileOf("team secret");
        store.promote(root, ORIGIN, LIB_MINE, library("handbook"));
        store.moveOwner(root, LIB_KEY, new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, null));
        boolean[] takenOver = new boolean[1];
        GridFsAttachmentStore stalled = new GridFsAttachmentStore(getDatabase()) {
            @Override
            boolean holdsAll(List<String[]> held) {
                boolean holds = super.holdsAll(held);
                if (!takenOver[0]) {
                    takenOver[0] = true;
                    // The lease runs out after the check, and another node moves the document.
                    getDatabase().getCollection(GridFsAttachmentStore.LOCKS_COLLECTION).updateMany(new Document(),
                            Updates.set("expiresAt", new Date(0)));
                    try {
                        store.moveOwner(root, LIB_TEAM_KEY, new OwnerRef(OwnerScope.TEAM, LIB_OTHER_TEAM_KEY, null));
                    } catch (IAttachmentStore.AttachmentStoreException e) {
                        throw new AssertionError(e);
                    }
                }
                return holds;
            }
        };

        assertThrows(IAttachmentStore.AttachmentNotFoundException.class,
                () -> stalled.grantAccessIfOwnedBy(root, LIB_GRANTEE, LIB_TEAM_KEY));

        assertTrue(takenOver[0], "the move ran inside the grant");
        assertThrows(IAttachmentStore.AttachmentStoreException.class, () -> store.load(root, LIB_GRANTEE), "no grant was written");
        assertEquals(0, getDatabase().getCollection(GridFsAttachmentStore.GRANTS_COLLECTION)
                .countDocuments(Filters.eq("conversationId", LIB_GRANTEE)));
    }

    @Test
    @DisplayName("a repeated team add that stalled past its lease writes nothing on a document moved meanwhile")
    void aRepeatedAddDoesNotWriteToADocumentThatMovedOn() throws Exception {
        String root = fileOf("for the team");
        store.storeDerived("page".getBytes(StandardCharsets.UTF_8), "text/plain", "u1.txt",
                Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"), ORIGIN);
        rejectGrantRows(true);
        try {
            assertThrows(RuntimeException.class,
                    () -> store.promote(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "alice"), library("handbook")));
        } finally {
            rejectGrantRows(false);
        }
        boolean[] takenOver = new boolean[1];
        var grants = getDatabase().getCollection(GridFsAttachmentStore.GRANTS_COLLECTION);
        GridFsAttachmentStore stalled = new GridFsAttachmentStore(getDatabase()) {
            @Override
            boolean holdsAll(List<String[]> held) {
                boolean holds = super.holdsAll(held);
                if (!takenOver[0]) {
                    takenOver[0] = true;
                    getDatabase().getCollection(GridFsAttachmentStore.LOCKS_COLLECTION).updateMany(new Document(),
                            Updates.set("expiresAt", new Date(0)));
                    try {
                        store.moveOwner(root, LIB_TEAM_KEY, new OwnerRef(OwnerScope.TEAM, LIB_OTHER_TEAM_KEY, null));
                    } catch (IAttachmentStore.AttachmentStoreException e) {
                        throw new AssertionError(e);
                    }
                    grants.deleteMany(new Document());
                }
                return holds;
            }
        };

        assertThrows(IAttachmentStore.AttachmentNotFoundException.class,
                () -> stalled.promote(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "alice"), library("x")));

        assertTrue(takenOver[0], "the move ran inside the repeated add");
        assertEquals(0, grants.countDocuments(), "no grant row was written");
        assertEquals(0, getDatabase().getCollection("attachments.files").countDocuments(
                Filters.and(Filters.exists("metadata.rootRef"), Filters.ne("metadata.ownerKey", LIB_OTHER_TEAM_KEY))),
                "the views stay with the new owner");
    }

    /** Every insert of a grant row fails while {@code reject} is on. */
    private static void rejectGrantRows(boolean reject) {
        var database = getDatabase();
        if (!database.listCollectionNames().into(new ArrayList<>()).contains(GridFsAttachmentStore.GRANTS_COLLECTION)) {
            database.createCollection(GridFsAttachmentStore.GRANTS_COLLECTION);
        }
        database.runCommand(new Document("collMod", GridFsAttachmentStore.GRANTS_COLLECTION).append("validator",
                reject ? new Document("never", new Document("$exists", true)) : new Document()));
    }

    private String fileOf(String content) throws Exception {
        return store.store(content.getBytes(StandardCharsets.UTF_8), "text/plain", "f.txt", ORIGIN, "default", null).storageRef();
    }

    private static LibraryMeta library(String slug) {
        return new LibraryMeta(slug, slug, null, null);
    }

    private static OwnerRef teamAdd(String teamKey, String contributor) {
        return new OwnerRef(OwnerScope.TEAM, teamKey, contributor);
    }

    @Test
    @DisplayName("a team add that moved the file and then failed is finished by the same add again, and by no other")
    void aHalfDoneTeamAddIsFinishedByTheSameAdd() throws Exception {
        String root = fileOf("for the team");
        rejectGrantRows(true);
        try {
            assertThrows(RuntimeException.class,
                    () -> store.promote(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "alice"), library("handbook")));
        } finally {
            rejectGrantRows(false);
        }
        assertTrue(store.getLibraryEntry(LIB_TEAM_KEY, root).isPresent(), "the move happened");
        int changesBefore = ownerChanges().size();

        for (Object[] other : new Object[][]{{ORIGIN, teamAdd(LIB_TEAM_KEY, "bob")}, {LIB_STRANGER, teamAdd(LIB_TEAM_KEY, "alice")},
                {ORIGIN, teamAdd(LIB_OTHER_TEAM_KEY, "alice")}, {ORIGIN, LIB_MINE}}) {
            var refused = assertThrows(IAttachmentStore.AttachmentAccessDeniedException.class,
                    () -> store.promote(root, (String) other[0], (OwnerRef) other[1], library("x")));
            assertTrue(refused.getMessage().contains("in a library already"), refused.getMessage());
        }

        assertTrue(store.unfinishedTeamAdd(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "alice")).isPresent());
        assertTrue(store.unfinishedTeamAdd(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "bob")).isEmpty());
        assertTrue(store.unfinishedTeamAdd(root, LIB_STRANGER, teamAdd(LIB_TEAM_KEY, "alice")).isEmpty());
        var added = store.promote(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "alice"), library("another"));

        assertEquals("handbook", added.slug(), "what the first attempt stored");
        assertArrayEquals("for the team".getBytes(StandardCharsets.UTF_8), store.load(root, ORIGIN));
        assertEquals(1, getDatabase().getCollection(GridFsAttachmentStore.GRANTS_COLLECTION)
                .countDocuments(Filters.eq("conversationId", ORIGIN)), "the grant row");
        assertEquals(changesBefore + 1, ownerChanges().size(), "the owner change is announced");
        assertThrows(IAttachmentStore.AttachmentAccessDeniedException.class,
                () -> store.promote(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "alice"), library("x")), "a finished add is not repeated");
        assertTrue(store.unfinishedTeamAdd(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "alice")).isEmpty());
    }

    @Test
    @DisplayName("a half-done team add of a document removed or moved since is not finished")
    void aHalfDoneTeamAddOfARemovedDocumentStaysRefused() throws Exception {
        String root = fileOf("for the team");
        rejectGrantRows(true);
        try {
            assertThrows(RuntimeException.class,
                    () -> store.promote(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "alice"), library("handbook")));
        } finally {
            rejectGrantRows(false);
        }
        store.softRemove(LIB_TEAM_KEY, root, Instant.now());
        assertThrows(IAttachmentStore.AttachmentAccessDeniedException.class,
                () -> store.promote(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "alice"), library("x")), "removed");
        store.restore(LIB_TEAM_KEY, root);
        assertThrows(IAttachmentStore.AttachmentAccessDeniedException.class,
                () -> store.promote(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "alice"), library("x")), "removed and restored");
        store.moveOwner(root, LIB_TEAM_KEY, new OwnerRef(OwnerScope.TEAM, LIB_OTHER_TEAM_KEY, null));
        store.moveOwner(root, LIB_OTHER_TEAM_KEY, new OwnerRef(OwnerScope.TEAM, LIB_TEAM_KEY, null));
        assertThrows(IAttachmentStore.AttachmentAccessDeniedException.class,
                () -> store.promote(root, ORIGIN, teamAdd(LIB_TEAM_KEY, "alice"), library("x")), "moved away and back");
    }

    @Test
    @DisplayName("a writer whose lock was taken over neither cleans up behind a duplicate nor returns it")
    void aDuplicateFoundWithoutTheLockIsARetry() throws Exception {
        String root = store.store("root".getBytes(StandardCharsets.UTF_8), "text/plain", "r.txt", OWNER, "default", null).storageRef();
        String olderRef = store.storeDerived("older text".getBytes(StandardCharsets.UTF_8), "text/plain", "u1.txt",
                Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"), OWNER).storageRef();
        Document olderFile = files().find(Filters.eq("metadata.storageRef", olderRef)).first();
        Thread.sleep(20);
        byte[] rewritten = "rewritten text".getBytes(StandardCharsets.UTF_8);
        store.storeDerived(rewritten, "text/plain", "u1.txt", Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"), OWNER);
        files().insertOne(olderFile);
        // A writer that finds its lease gone whenever it looks.
        GridFsAttachmentStore stalled = new GridFsAttachmentStore(getDatabase()) {
            @Override
            boolean holdsAll(List<String[]> held) {
                return false;
            }
        };
        stalled.maxSizeBytes = 1_048_576;

        var e = assertThrows(IAttachmentStore.AttachmentStoreException.class, () -> stalled.storeDerived(rewritten, "text/plain", "u1.txt",
                Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"), OWNER));

        assertTrue(e.getMessage().contains("retry"), e.getMessage());
        assertEquals(2, lineageRows(root), "nothing was deleted on a claim that had lapsed");
    }

    @Test
    @DisplayName("a view deleted while its replacement is being admitted is credited once, so the quota still holds")
    void aViewDeletedDuringItsReplacementIsCreditedOnce() throws Exception {
        String[] deleteOnce = new String[1];
        // Deletes the view between the moment the replacement collected it and the
        // moment the usage is read, as a delete that got in ahead of it would. A real
        // delete() now waits for the root's source lock the replacement holds (it would
        // wait for itself here), so the lock-held step is called directly.
        GridFsAttachmentStore racing = new GridFsAttachmentStore(getDatabase()) {
            @Override
            DerivedCaps.Limits derivedLimits() {
                String ref = deleteOnce[0];
                if (ref != null) {
                    deleteOnce[0] = null;
                    try {
                        deleteLocked(ref, OWNER);
                    } catch (IAttachmentStore.AttachmentStoreException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return super.derivedLimits();
            }
        };
        racing.maxSizeBytes = 1_048_576;
        String root = racing.store(sized("a", 40), "text/plain", "r.txt", OWNER, "default", null).storageRef();
        String view = racing.storeDerived(image("b", 60), "image/png", "i1.png", Derivation.of(root, Derivation.Kind.IMAGE, "i1"), OWNER)
                .storageRef();
        // 40 + 60 fill the quota; the 100-byte replacement of the view fits only if
        // the view's 60 bytes are given back twice.
        racing.maxTotalBytesPerConversation = 100;
        deleteOnce[0] = view;

        assertThrows(IAttachmentStore.AttachmentQuotaExceededException.class, () -> racing.storeDerived(image("c", 100), "image/png", "i1.png",
                Derivation.of(root, Derivation.Kind.IMAGE, "i1"), OWNER));
        assertEquals(0, lineageRows(root), "the view is gone and no replacement was stored");
    }

    @Test
    @DisplayName("an owner's sweep skips a library document that moved to another owner while it waited for the document's lock")
    void aSweepSkipsADocumentThatMovedOwnerMeanwhile() throws Exception {
        String root = store.store(sized("m", 40), "text/plain", "r.txt", ORIGIN, "default", LIB_USER).storageRef();
        store.promote(root, ORIGIN, LIB_MINE, new LibraryMeta("Report", "report", null, null));
        String lock = GridFsAttachmentStore.lockKey(new Lock(AttachmentLockOrder.Scope.SOURCE, root));
        String token = store.acquireLock(lock);
        long[] deleted = {-1};
        Throwable[] failure = new Throwable[1];
        Thread sweep = new Thread(() -> {
            try {
                deleted[0] = store.deleteByOwner(LIB_KEY);
            } catch (Throwable t) {
                failure[0] = t;
            }
        });
        try {
            sweep.start();
            // The sweep has read its candidate and waits for the lock moveOwner holds;
            // the move commits, then releases.
            Thread.sleep(500);
            assertTrue(sweep.isAlive(), "the sweep waits for the document's lock");
            files().updateOne(Filters.eq("metadata.storageRef", root), Updates.set("metadata.ownerKey", LIB_OTHER_KEY));
        } finally {
            store.releaseLock(lock, token);
        }
        sweep.join(30_000);

        assertEquals(null, failure[0]);
        assertEquals(0, deleted[0], "a document that moved is not the old owner's to delete");
        assertEquals(1, store.listByOwner(LIB_OTHER_KEY, null, true, 0, 10).size(), "it is still there, under its new owner");
    }

    private static byte[] sized(String letter, int length) {
        return letter.repeat(length).getBytes(StandardCharsets.UTF_8);
    }

    /** {@code length} bytes that start with a PNG signature. */
    private static byte[] image(String letter, int length) {
        byte[] bytes = sized(letter, length);
        byte[] signature = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
        System.arraycopy(signature, 0, bytes, 0, signature.length);
        return bytes;
    }

    @Test
    @DisplayName("deleting a root leaves no chunk of it or of its lineage behind")
    void deletingARootLeavesNoChunks() throws Exception {
        String root = store.store("root".getBytes(StandardCharsets.UTF_8), "text/plain", "r.txt", OWNER, "default", null).storageRef();
        store.storeDerived("view".getBytes(StandardCharsets.UTF_8), "text/plain", "v.txt", Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"),
                OWNER);
        MongoCollection<Document> chunks = getDatabase().getCollection("attachments.chunks");
        assertEquals(2, chunks.countDocuments());

        assertTrue(store.delete(root, OWNER));
        assertFalse(store.delete(root, OWNER), "a second delete finds nothing to remove");

        assertEquals(0, chunks.countDocuments());
        assertEquals(0, files().countDocuments());
        assertEquals(1, rootDeletions().size(), "announced once");
    }

    @Test
    @DisplayName("a granted legacy root that records no owner is readable but gets no view, and holds no lock")
    void aRootThatRecordsNoOwnerGetsNoView() throws Exception {
        String root = store.store("legacy".getBytes(StandardCharsets.UTF_8), "text/plain", "l.txt", OWNER, "default", null).storageRef();
        files().updateOne(Filters.eq("metadata.storageRef", root),
                Updates.combine(Updates.unset("metadata.conversationId"), Updates.unset("metadata.ownerKey")));
        store.grantAccess(root, GRANTEE);
        assertArrayEquals("legacy".getBytes(StandardCharsets.UTF_8), store.load(root, GRANTEE));

        var e = assertThrows(IAttachmentStore.AttachmentStoreException.class, () -> store.storeDerived("v".getBytes(StandardCharsets.UTF_8),
                "text/plain", "v.txt", Derivation.of(root, Derivation.Kind.TEXT_PART, "u1"), GRANTEE));

        assertTrue(e.getMessage().contains("records no owner"), e.getMessage());
        assertEquals(0, lineageRows(root));
        assertEquals(0, getDatabase().getCollection(GridFsAttachmentStore.LOCKS_COLLECTION).countDocuments());
    }

    @Test
    @DisplayName("a retirement mark outlives the sweep while its file exists, and finds the bytes once the file is gone")
    void aRetirementMarkStaysUntilTheFileIsGoneAndTheBytesAreDeleted() throws Exception {
        store.store(new PdfLikeStream(SEED, LARGE), LARGE, "application/pdf", "large.pdf", StreamingAttachmentStoreContract.CONVERSATION, "default",
                STREAM_USER, null,
                QuotaMode.LARGE_PER_USER);
        String key = blobBackend.onlyKey();
        // What a deleter writes before it removes the file, due now: the sweep comes
        // in between the mark and the removal.
        seedDueTombstone(key, StreamingAttachmentStoreContract.CONVERSATION);
        tombstones().updateOne(Filters.eq("_id", GridFsBlobBackend.NAME + "/" + key),
                Updates.set(GridFsAttachmentStore.TOMBSTONE_KIND, GridFsAttachmentStore.KIND_RETIREMENT));

        assertEquals(0, store.sweepTombstones(10), "the file still references the object");
        assertEquals(1, store.pendingTombstones(null), "the mark is kept");
        assertEquals(1, blobBackend.keyCount(), "and the bytes");

        // The deleter removed the file and its node stopped before it discarded.
        files().deleteMany(Filters.eq("metadata." + GridFsAttachmentStore.META_BLOB_KEY, key));
        assertEquals(0, store.sweepTombstones(10), "deferred again: not due yet");
        makeTombstonesDue();
        assertEquals(1, store.sweepTombstones(10));
        assertEquals(0, blobBackend.keyCount(), "the bytes are found and deleted");
        assertEquals(0, store.pendingTombstones(null));
    }

    @Test
    @DisplayName("an upload's intent mark is still dropped once a file references its object")
    void anIntentMarkIsDroppedWhenAFileReferencesTheObject() throws Exception {
        store.store(new PdfLikeStream(SEED, LARGE), LARGE, "application/pdf", "large.pdf", StreamingAttachmentStoreContract.CONVERSATION, "default",
                STREAM_USER, null,
                QuotaMode.LARGE_PER_USER);
        seedDueTombstone(blobBackend.onlyKey(), StreamingAttachmentStoreContract.CONVERSATION);

        assertEquals(1, store.sweepTombstones(10));
        assertEquals(1, blobBackend.keyCount());
        assertEquals(0, store.pendingTombstones(null));
    }

    @Override
    public void makePreUpgradeRoot(String storageRef) {
        files().updateOne(Filters.eq("metadata.storageRef", storageRef),
                Updates.combine(Updates.unset("metadata.ownerKey"), Updates.unset("metadata.ownerScope")));
    }
}
