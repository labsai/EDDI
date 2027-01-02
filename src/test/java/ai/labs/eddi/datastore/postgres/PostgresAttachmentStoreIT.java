/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.mongo.GroupConversationStore;
import ai.labs.eddi.configs.migration.IMigrationLogStore;
import ai.labs.eddi.engine.attachments.AttachmentGrantBackfill;
import ai.labs.eddi.engine.attachments.AttachmentLockOrder;
import ai.labs.eddi.engine.attachments.AttachmentLockOrder.Lock;
import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.LibraryStoreContract;
import ai.labs.eddi.engine.attachments.LibraryStoreSupport;
import ai.labs.eddi.engine.attachments.AttachmentStoreContract;
import ai.labs.eddi.engine.attachments.DerivedCaps;
import ai.labs.eddi.engine.attachments.RecordingEvent;
import ai.labs.eddi.engine.attachments.IAttachmentGrantMigration;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDamagedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.PdfLikeStream;
import ai.labs.eddi.engine.attachments.QuotaMode;
import ai.labs.eddi.engine.attachments.QuotaReservation;
import ai.labs.eddi.engine.attachments.QuotaReservationContract;
import ai.labs.eddi.engine.attachments.StreamingAttachmentStoreContract;
import ai.labs.eddi.engine.attachments.TeamLibraryPolicy;
import ai.labs.eddi.engine.attachments.blob.BlobBackendSelector;
import ai.labs.eddi.engine.attachments.blob.FaultInjectingBlobBackend;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;
import jakarta.enterprise.inject.Instance;

import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PostgresAttachmentStore} against a real PostgreSQL (Testcontainers):
 * the shared {@link AttachmentStoreContract}, plus the grant table's schema.
 */
@DisplayName("Attachment store (PostgreSQL)")
class PostgresAttachmentStoreIT extends PostgresTestBase
        implements
            AttachmentStoreContract,
            QuotaReservationContract,
            StreamingAttachmentStoreContract,
            LibraryStoreContract {

    private static final DataSource DATA_SOURCE = createDataSource();

    private PostgresAttachmentStore store;

    @BeforeEach
    void setUp() throws Exception {
        store = new PostgresAttachmentStore(createDataSourceInstance());
        store.maxSizeBytes = 1_048_576;
        setQuotas(0, 0, 0, 0);
        rootDeleted = new RecordingEvent<>();
        store.rootDeletedEvent = rootDeleted;
        ownerChanged = new RecordingEvent<>();
        store.ownerChangedEvent = ownerChanged;
        setLibraryLimits(LibraryStoreSupport.Limits.defaults());
        setTeamLibraryLimits(LibraryStoreSupport.DEFAULT_MAX_PER_TEAM, LibraryStoreSupport.DEFAULT_MAX_TOTAL_BYTES_PER_TEAM);
        setTeamLibraryPolicy(null);
        // The first calls create the schemas; then start from empty tables.
        store.listByConversation(OWNER);
        store.ensureGrantIndexes();
        migrationLog = new PostgresMigrationLogStore(createDataSourceInstance());
        migrationLog.readMigrationLog("schema");
        // The real pg-chunks backend, with 256 KiB chunks so a large test file spans
        // several; its first call creates its table.
        blobBackend = new FaultInjectingBlobBackend(new PgChunksBlobBackend(() -> DATA_SOURCE, 256 * 1024));
        blobBackend.keyCount();
        store.blobBackends = BlobBackendSelector.of(blobBackend);
        truncateTables(DATA_SOURCE, "attachments", "attachment_grants", "attachment_grants_backfill", "attachment_reservations", "migration_log",
                "attachment_blob_tombstones", "attachment_chunks");
        json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));
        groupConversations = new GroupConversationStore(new PostgresResourceStorageFactory(createDataSourceInstance(), json), null);
    }

    private PostgresMigrationLogStore migrationLog;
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
        execute("UPDATE attachment_blob_tombstones SET not_before = NOW() - INTERVAL '1 second'");
    }

    @Override
    public void seedDueTombstone(String key, String ownerKey) {
        execute("INSERT INTO attachment_blob_tombstones (backend, blob_key, owner_key, not_before) VALUES (?, ?, ?, NOW() - INTERVAL '1 second')",
                PgChunksBlobBackend.NAME, key, ownerKey);
    }

    @Override
    public List<String> heapProbeArgs() {
        PGSimpleDataSource pg = (PGSimpleDataSource) DATA_SOURCE;
        return List.of("postgres", pg.getUrl(), pg.getUser(), pg.getPassword());
    }

    private JsonSerialization json;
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
        try (Connection conn = DATA_SOURCE.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT user_id FROM attachments WHERE storage_ref = ?")) {
            ps.setString(1, storageRef);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "no row " + storageRef);
                return rs.getString(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void setLastAccessed(String storageRef, Instant when) {
        try (Connection conn = DATA_SOURCE.getConnection();
                PreparedStatement ps = conn.prepareStatement("UPDATE attachments SET last_accessed_at = ? WHERE storage_ref = ?")) {
            ps.setTimestamp(1, Timestamp.from(when));
            ps.setString(2, storageRef);
            assertEquals(1, ps.executeUpdate(), "no row " + storageRef);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void seedReservation(String ownerKey, String conversationId) {
        execute("INSERT INTO attachment_reservations (id, owner_key, conversation_id, bytes, count, expires_at) "
                + "VALUES (gen_random_uuid()::text, ?, ?, 1, 1, NOW() + INTERVAL '1 hour')", ownerKey, conversationId);
    }

    @Override
    public AutoCloseable holdConversationQuotaLock(String conversationId) throws Exception {
        Connection conn = DATA_SOURCE.getConnection();
        conn.setAutoCommit(false);
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
            ps.setString(1, PostgresAttachmentStore.lockKey(new Lock(AttachmentLockOrder.Scope.CONVERSATION, conversationId)));
            ps.executeQuery().close();
        }
        AtomicBoolean released = new AtomicBoolean();
        return () -> {
            if (released.compareAndSet(false, true)) {
                conn.rollback();
                conn.close();
            }
        };
    }

    @Override
    public long reservationsOf(String ownerKey) {
        return count("SELECT COUNT(*) FROM attachment_reservations WHERE owner_key = ?", ownerKey);
    }

    @Override
    public void setDerivedLimits(DerivedCaps.Limits limits) {
        store.derivedMaxPerSource = limits.maxPerSource();
        store.derivedMaxTotalBytesPerSource = limits.maxTotalBytesPerSource();
        store.derivedMaxSlicesPerSource = limits.maxSlicesPerSource();
        store.derivedMaxSliceBytesPerSource = limits.maxSliceBytesPerSource();
        store.derivedMaxTextBytesPerSource = limits.maxTextBytesPerSource();
    }

    /**
     * Refusals and failures are told apart by type: what the upload endpoint
     * answers 400 or 500 for.
     */
    @Test
    void anUploadWhileTheTableIsAwayIsAStoreFailureAndNoRefusal() throws Exception {
        byte[] text = "hello".getBytes(StandardCharsets.UTF_8);
        execute("ALTER TABLE attachments RENAME TO attachments_away");
        try {
            IAttachmentStore.AttachmentStoreException loaded = assertThrows(IAttachmentStore.AttachmentStoreException.class,
                    () -> store.store(text, "text/plain", "a.txt", OWNER, "default", "user-1"));
            IAttachmentStore.AttachmentStoreException streamed = assertThrows(IAttachmentStore.AttachmentStoreException.class,
                    () -> store.store(new ByteArrayInputStream(text), text.length, "text/plain", "a.txt", OWNER, "default", "user-1", null,
                            QuotaMode.STANDARD));
            assertEquals(IAttachmentStore.AttachmentStoreException.class, loaded.getClass());
            assertEquals(IAttachmentStore.AttachmentStoreException.class, streamed.getClass());
            assertThrows(IAttachmentStore.AttachmentRejectedException.class,
                    () -> store.store(new byte[0], "text/plain", "a.txt", OWNER, "default", "user-1"));
        } finally {
            execute("ALTER TABLE attachments_away RENAME TO attachments");
        }
    }

    @Override
    public List<AttachmentRootDeleted> rootDeletions() {
        return rootDeleted.fired();
    }

    @Override
    public long lineageRows(String rootRef) {
        return count("SELECT COUNT(*) FROM attachments WHERE root_ref = ?", rootRef);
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
        return new AttachmentGrantBackfill(store, migrationLog, new PostgresConversationMemoryStore(createDataSourceInstance(), json),
                groupConversations);
    }

    @Override
    public void seedGrantRow(String storageRef, String conversationId) {
        execute("INSERT INTO attachment_grants (storage_ref, conversation_id) VALUES (?, ?)", storageRef, conversationId);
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
        execute("UPDATE attachment_reservations SET expires_at = NOW() - INTERVAL '1 second'");
    }

    @Override
    public Duration storedLifetime(String reservationId) {
        try (Connection conn = DATA_SOURCE.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT (EXTRACT(EPOCH FROM (expires_at - created_at)) * 1000)::bigint FROM attachment_reservations WHERE id = ?")) {
            ps.setString(1, reservationId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "no reservation " + reservationId);
                return Duration.ofMillis(rs.getLong(1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public long reservationRows() {
        try {
            return countAll("SELECT COUNT(*) FROM attachment_reservations");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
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

    private static long countAll(String sql) throws SQLException {
        try (Connection conn = DATA_SOURCE.getConnection(); Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static long count(String sql, String param) {
        try (Connection conn = DATA_SOURCE.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void execute(String sql, String... params) {
        try (Connection conn = DATA_SOURCE.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public long grantRowsOn(String storageRef) {
        return count("SELECT COUNT(*) FROM attachment_grants WHERE storage_ref = ?", storageRef);
    }

    @Override
    public long grantRowsHeldBy(String conversationId) {
        return count("SELECT COUNT(*) FROM attachment_grants WHERE conversation_id = ?", conversationId);
    }

    @Override
    public List<String> legacyGrantees(String storageRef) {
        try (Connection conn = DATA_SOURCE.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT grants FROM attachments WHERE storage_ref = ?")) {
            ps.setString(1, storageRef);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> grantees = new ArrayList<>();
                if (rs.next()) {
                    Array arr = rs.getArray(1);
                    if (arr != null) {
                        for (Object element : (Object[]) arr.getArray()) {
                            grantees.add(String.valueOf(element));
                        }
                    }
                }
                return grantees;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public long legacyGrantsHeldBy(String conversationId) {
        return count("SELECT COUNT(*) FROM attachments WHERE ? = ANY(grants)", conversationId);
    }

    @Override
    public void seedLegacyGrant(String storageRef, String conversationId) {
        execute("UPDATE attachments SET grants = array_append(grants, ?) WHERE storage_ref = ?", conversationId, storageRef);
    }

    @Override
    public void dropGrantRows() {
        execute("DELETE FROM attachment_grants");
    }

    @Test
    void createsTheGrantTableWithItsKeyAndTheGranteeIndex() throws Exception {
        List<String> indexes = new ArrayList<>();
        try (Connection conn = DATA_SOURCE.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery("SELECT indexname FROM pg_indexes WHERE tablename IN ('attachment_grants', 'attachments')")) {
            while (rs.next()) {
                indexes.add(rs.getString(1));
            }
        }
        assertTrue(indexes.containsAll(List.of("attachment_grants_pkey", "idx_attach_grants_conv", "idx_attach_grants")), indexes.toString());
    }

    @Override
    public void makePreUpgradeRoot(String storageRef) {
        // owner_scope is NOT NULL DEFAULT 'CONVERSATION': the ALTER gave every old row
        // that value; owner_key stayed NULL.
        execute("UPDATE attachments SET owner_key = NULL WHERE storage_ref = ?", storageRef);
    }

    /**
     * A storeDerived that holds the root FOR SHARE while a delete starts: the
     * delete waits, and must still remove the view committed meanwhile. Played with
     * a raw connection standing in for storeDerived, so the interleaving is fixed
     * rather than left to timing.
     */
    private void assertADeleteWaitingOnTheRootRemovesAViewCommittedMeanwhile(String root, Runnable delete) throws Exception {
        try (Connection writer = DATA_SOURCE.getConnection()) {
            writer.setAutoCommit(false);
            int writerPid;
            try (Statement stmt = writer.createStatement(); ResultSet rs = stmt.executeQuery("SELECT pg_backend_pid()")) {
                rs.next();
                writerPid = rs.getInt(1);
            }
            try (PreparedStatement ps = writer.prepareStatement("SELECT 1 FROM attachments WHERE storage_ref = ? FOR SHARE")) {
                ps.setString(1, root);
                ps.executeQuery().close();
            }
            // A FutureTask, so an assertion or exception inside the callback fails this
            // test instead of only ending the thread it ran on.
            FutureTask<Void> deleter = new FutureTask<>(delete, null);
            Thread.ofVirtual().start(deleter);
            awaitBlockedBy(writerPid);
            try (PreparedStatement ps = writer.prepareStatement("INSERT INTO attachments (storage_ref, conversation_id, mime_type, size_bytes, "
                    + "data, owner_key, root_ref, kind) VALUES ('8d4f6f1e-0000-4000-8000-0000000000ff', ?, 'text/plain', 1, 'x', ?, ?, 'TEXT_PART')")) {
                ps.setString(1, OWNER);
                ps.setString(2, OWNER);
                ps.setString(3, root);
                ps.executeUpdate();
            }
            writer.commit();
            deleter.get(30, TimeUnit.SECONDS);
        }
        assertEquals(0, lineageRows(root), "no view outlives its root");
    }

    /**
     * Waits until a backend running a delete on {@code attachments} is blocked by
     * the writer's backend, i.e. the delete waits on the root the writer holds. A
     * lock wait anywhere else does not count.
     */
    private static void awaitBlockedBy(int writerPid) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            try (Connection conn = DATA_SOURCE.getConnection();
                    PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)) "
                            + "AND query ILIKE '%attachments%'")) {
                ps.setInt(1, writerPid);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    if (rs.getLong(1) > 0) {
                        return;
                    }
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("the delete never waited on the root the writer holds");
    }

    @Test
    void deletingARootWaitsForAViewBeingStoredAndRemovesIt() throws Exception {
        String root = store.store("root".getBytes(StandardCharsets.UTF_8), "text/plain", "r.txt", OWNER, "default", null).storageRef();
        assertADeleteWaitingOnTheRootRemovesAViewCommittedMeanwhile(root, () -> {
            try {
                assertTrue(store.delete(root, OWNER));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"substring(data FROM 1 FOR 3)", "''::bytea", "NULL"})
    @DisplayName("a small file that has lost its bytes, or a part of them, is reported as damaged, never handed on short")
    void inlineBytesLost(String left) throws Exception {
        String root = store.store("the annual report".getBytes(StandardCharsets.UTF_8), "text/plain", "r.txt", OWNER, "default", null).storageRef();
        assertEquals("annual", new String(store.openRange(root, OWNER, 4, 6).readAllBytes(), StandardCharsets.UTF_8));
        execute("UPDATE attachments SET data = " + left + " WHERE storage_ref = ?", root);

        assertThrows(AttachmentDamagedException.class, () -> store.load(root, OWNER));
        assertThrows(AttachmentDamagedException.class, () -> store.open(root, OWNER));
        assertThrows(AttachmentDamagedException.class, () -> store.openRange(root, OWNER, 0, 2));
        store.maxSizeBytes = 5;
        assertThrows(AttachmentDamagedException.class, () -> store.open(root, OWNER), "above a guard lowered since");
        assertThrows(AttachmentDamagedException.class, () -> store.openRange(root, OWNER, 0, 2));
        store.maxSizeBytes = 1_048_576;

        execute("UPDATE attachments SET owner_scope = 'USER', owner_key = 'space-lost', library_slug = 'lost' WHERE storage_ref = ?", root);
        assertThrows(AttachmentDamagedException.class, () -> store.openLibraryRange("space-lost", root, 0, 2));
        assertThrows(AttachmentDamagedException.class, () -> store.openLibraryRange("space-lost", root, 0, 1_000));
    }

    @Test
    void deletingAConversationWaitsForAViewBeingStoredAndRemovesIt() throws Exception {
        String root = store.store("root".getBytes(StandardCharsets.UTF_8), "text/plain", "r.txt", OWNER, "default", null).storageRef();
        assertADeleteWaitingOnTheRootRemovesAViewCommittedMeanwhile(root, () -> assertEquals(1, store.deleteByConversation(OWNER)));
    }

    @Test
    void createsThePartialLineageIndexes() throws Exception {
        List<String> definitions = new ArrayList<>();
        try (Connection conn = DATA_SOURCE.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(
                        "SELECT indexdef FROM pg_indexes WHERE tablename = 'attachments' AND indexname IN ('idx_attach_lineage', 'idx_attach_dedup')")) {
            while (rs.next()) {
                definitions.add(rs.getString(1));
            }
        }
        assertTrue(definitions.size() == 2 && definitions.stream().allMatch(d -> d.contains("WHERE (root_ref IS NOT NULL)")), definitions.toString());
        assertTrue(definitions.stream().anyMatch(d -> d.startsWith("CREATE UNIQUE INDEX idx_attach_dedup")), definitions.toString());
    }

    @Test
    @DisplayName("a record whose commit applied but reported failure keeps its object")
    void aCommitThatFailsAfterApplyingKeepsTheObject() throws Exception {
        AtomicBoolean failNextCommit = new AtomicBoolean();
        DataSource flaky = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object result = invoke(method, DATA_SOURCE, args);
                    if (!(result instanceof Connection conn)) {
                        return result;
                    }
                    // Only the commit of the transaction that records the row: a chunk of
                    // the upload commits on its own before it.
                    AtomicBoolean recordsTheRow = new AtomicBoolean();
                    return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class}, (p, m, a) -> {
                        Object r = invoke(m, conn, a);
                        if (m.getName().equals("prepareStatement") && a[0] instanceof String sql && sql.startsWith("INSERT INTO attachments ")) {
                            recordsTheRow.set(true);
                        }
                        if (m.getName().equals("commit") && recordsTheRow.get() && failNextCommit.getAndSet(false)) {
                            throw new SQLException("connection lost while committing");
                        }
                        return r;
                    });
                });
        PostgresAttachmentStore original = store;
        store = new PostgresAttachmentStore(instanceOf(flaky));
        store.maxSizeBytes = original.maxSizeBytes;
        store.blobBackends = original.blobBackends;
        store.rootDeletedEvent = rootDeleted;
        setQuotas(0, 0, 0, 0);
        QuotaReservation reservation = store.reserve(
                new OwnerRef(OwnerScope.CONVERSATION, StreamingAttachmentStoreContract.CONVERSATION, STREAM_USER),
                StreamingAttachmentStoreContract.CONVERSATION,
                STREAM_USER, LARGE, 1, Duration.ofMinutes(10), QuotaMode.LARGE_PER_USER);
        failNextCommit.set(true);

        assertThrows(IAttachmentStore.AttachmentStoreException.class, () -> store.store(new PdfLikeStream(SEED, LARGE), LARGE,
                "application/pdf", "large.pdf", StreamingAttachmentStoreContract.CONVERSATION, "default", STREAM_USER, reservation.id(),
                QuotaMode.LARGE_PER_USER));
        assertFalse(failNextCommit.get(), "the record's commit was the one that failed");

        String storageRef = storageRefOf(StreamingAttachmentStoreContract.CONVERSATION);
        store.sweepTombstones(10);
        assertEquals(1, blobBackend.keyCount(), "the row the commit applied still has its bytes");
        assertEquals(0, store.pendingTombstones(null), "the sweep found the object referenced and dropped its tombstone");
        try (InputStream in = store.open(storageRef, StreamingAttachmentStoreContract.CONVERSATION)) {
            assertEquals(PdfLikeStream.sha256(SEED, LARGE), PdfLikeStream.sha256(in));
        }
    }

    @Test
    @DisplayName("a sweep of an unreferenced pg-chunks object needs one pooled connection at a time")
    void aSweepNeedsOnlyOneConnectionAtATime() throws Exception {
        Semaphore oneConnection = new Semaphore(1);
        DataSource single = limitedTo(oneConnection);
        PostgresAttachmentStore original = store;
        store = new PostgresAttachmentStore(instanceOf(single));
        store.maxSizeBytes = original.maxSizeBytes;
        store.rootDeletedEvent = rootDeleted;
        // The backend borrows its connections from the same one-connection pool.
        FaultInjectingBlobBackend limitedBackend = new FaultInjectingBlobBackend(new PgChunksBlobBackend(() -> single, 256 * 1024));
        store.blobBackends = BlobBackendSelector.of(limitedBackend);
        String orphan = "0123456789abcdef0123456789abcdef";
        limitedBackend.put(orphan, new PdfLikeStream(SEED, 1_000), 1_000, 1_000);
        seedDueTombstone(orphan, StreamingAttachmentStoreContract.CONVERSATION);

        assertEquals(1, store.sweepTombstones(10), "a sweep that held a connection while the backend borrowed another would time out");

        assertEquals(0, limitedBackend.keyCount());
        assertEquals(0, store.pendingTombstones(null));
    }

    @Test
    @DisplayName("once a sweep has taken an upload's intent, the rest of that upload's chunks are not written")
    void aSweepThatTookTheIntentFencesTheRestOfTheUpload() throws Exception {
        PdfLikeStream source = new PdfLikeStream(SEED, LARGE, LARGE / 2, () -> {
            makeTombstonesDue();
            assertEquals(1, store.sweepTombstones(10), "the sweep takes the intent mid-upload");
            // So the writer's own clean-up cannot hide a chunk written after the sweep.
            blobBackend.failDeletes(true);
        });

        assertThrows(IAttachmentStore.AttachmentStoreException.class, () -> store.store(source, LARGE, "application/pdf", "large.pdf",
                StreamingAttachmentStoreContract.CONVERSATION, "default", STREAM_USER, null, QuotaMode.LARGE_PER_USER));

        blobBackend.failDeletes(false);
        assertEquals(0, blobBackend.keyCount(), "no chunk was committed after the sweep took the tombstone");
        assertTrue(store.listByConversation(StreamingAttachmentStoreContract.CONVERSATION).isEmpty());
    }

    @Test
    @DisplayName("a writer cannot record its upload under a tombstone a sweep has claimed")
    void aClaimedIntentRefusesTheWritersRecord() throws Exception {
        AtomicBoolean claimed = new AtomicBoolean();
        PostgresAttachmentStore original = store;
        // A sweep claims the intent after every chunk is written, as the writer begins
        // to record its upload.
        store = new PostgresAttachmentStore(instanceOf(recording(sql -> {
            if (sql.startsWith("DELETE FROM attachment_blob_tombstones") && claimed.compareAndSet(false, true)) {
                execute("UPDATE attachment_blob_tombstones SET claimed_until = NOW() + INTERVAL '5 minutes'");
            }
        })));
        store.maxSizeBytes = original.maxSizeBytes;
        store.rootDeletedEvent = rootDeleted;
        store.blobBackends = original.blobBackends;

        assertThrows(IAttachmentStore.AttachmentStoreException.class, () -> store.store(new PdfLikeStream(SEED, LARGE), LARGE,
                "application/pdf", "large.pdf", StreamingAttachmentStoreContract.CONVERSATION, "default", STREAM_USER, null,
                QuotaMode.LARGE_PER_USER));

        assertTrue(claimed.get(), "the claim was made before the record");
        assertTrue(store.listByConversation(StreamingAttachmentStoreContract.CONVERSATION).isEmpty(), "no row names the object");
        assertEquals(0, blobBackend.keyCount(), "and no object is left");
    }

    @Test
    @DisplayName("an inline row above a lowered guard is read in bounded SQL slices, never whole")
    void anInlineRowAboveALoweredGuardIsReadInBoundedSlices() throws Exception {
        List<String> statements = new ArrayList<>();
        PostgresAttachmentStore original = store;
        store = new PostgresAttachmentStore(instanceOf(recording(statements::add)));
        store.maxSizeBytes = original.maxSizeBytes;
        store.rootDeletedEvent = rootDeleted;
        store.blobBackends = original.blobBackends;
        store.inlineSliceBytes = 64 * 1024;
        IAttachmentStore.Attachment inline = store.store(new PdfLikeStream(SEED, 900_000), 900_000, "application/pdf", "small.pdf",
                StreamingAttachmentStoreContract.CONVERSATION, "default", STREAM_USER, null, QuotaMode.STANDARD);
        store.maxSizeBytes = 500_000;
        statements.clear();

        try (InputStream in = store.open(inline.storageRef(), StreamingAttachmentStoreContract.CONVERSATION)) {
            assertEquals(PdfLikeStream.sha256(SEED, 900_000), PdfLikeStream.sha256(in));
        }
        assertEquals(14, statements.stream().filter(sql -> sql.contains("substring(data FROM")).count(), "ceil(900000 / 65536) slices");
        try (InputStream in = store.openRange(inline.storageRef(), StreamingAttachmentStoreContract.CONVERSATION, 700_000, 100_000)) {
            assertArrayEquals(PdfLikeStream.bytes(SEED, 700_000, 100_000), in.readAllBytes());
        }
        assertEquals(14 + 2, statements.stream().filter(sql -> sql.contains("substring(data FROM")).count(), "the range took two slices");
        assertTrue(statements.stream().noneMatch(sql -> sql.matches("(?s).*SELECT\\s+data\\s+FROM attachments.*")),
                "the whole value is never selected: " + statements);
    }

    /** A pool of one connection: a second checkout waits, then fails. */
    private static DataSource limitedTo(Semaphore permits) {
        return (DataSource) Proxy.newProxyInstance(PostgresAttachmentStoreIT.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("getConnection")) {
                        return invoke(method, DATA_SOURCE, args);
                    }
                    if (!permits.tryAcquire(3, TimeUnit.SECONDS)) {
                        throw new SQLException("pool exhausted: a connection is held while another is wanted");
                    }
                    Connection conn = DATA_SOURCE.getConnection();
                    AtomicBoolean released = new AtomicBoolean();
                    return Proxy.newProxyInstance(PostgresAttachmentStoreIT.class.getClassLoader(), new Class<?>[]{Connection.class},
                            (p, m, a) -> {
                                if (m.getName().equals("close") && released.compareAndSet(false, true)) {
                                    try {
                                        return invoke(m, conn, a);
                                    } finally {
                                        permits.release();
                                    }
                                }
                                return invoke(m, conn, a);
                            });
                });
    }

    /**
     * A data source that tells {@code onPrepare} the SQL of every prepared
     * statement.
     */
    private static DataSource recording(Consumer<String> onPrepare) {
        return (DataSource) Proxy.newProxyInstance(PostgresAttachmentStoreIT.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object result = invoke(method, DATA_SOURCE, args);
                    if (!(result instanceof Connection conn)) {
                        return result;
                    }
                    return Proxy.newProxyInstance(PostgresAttachmentStoreIT.class.getClassLoader(), new Class<?>[]{Connection.class},
                            (p, m, a) -> {
                                if (m.getName().equals("prepareStatement") && a[0] instanceof String sql) {
                                    onPrepare.accept(sql);
                                }
                                return invoke(m, conn, a);
                            });
                });
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static String storageRefOf(String conversationId) throws SQLException {
        try (Connection conn = DATA_SOURCE.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT storage_ref FROM attachments WHERE conversation_id = ?")) {
            ps.setString(1, conversationId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "the commit applied: the row is there");
                return rs.getString(1);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("a grant committed while a withdrawal waits for its document does not survive it")
    void aGrantCommittedWhileAWithdrawalWaits(boolean wholeTeam) throws Exception {
        String ref = store.store("team doc".getBytes(StandardCharsets.UTF_8), "text/plain", "a.txt", "conv-owner", "default", null).storageRef();
        try (Connection conn = DATA_SOURCE.getConnection(); Statement st = conn.createStatement()) {
            st.executeUpdate("UPDATE attachments SET owner_scope = 'TEAM', owner_key = 'team-key', grants = ARRAY['conv-1'] "
                    + "WHERE storage_ref = '" + ref + "'");
            conn.setAutoCommit(false);
            // What grant() does, not yet committed: the root's row, then the grant's.
            st.executeUpdate("UPDATE attachments SET grants = grants WHERE storage_ref = '" + ref + "'");
            st.executeUpdate("INSERT INTO attachment_grants (storage_ref, conversation_id) VALUES ('" + ref + "', 'conv-1')");
            var withdrawal = CompletableFuture
                    .supplyAsync(() -> wholeTeam ? store.revokeGrantsOfTeam("team-key") : store.revokeTeamGrants("conv-1", List.of()));
            Thread.sleep(1500);
            assertFalse(withdrawal.isDone(), "waits for the document");
            conn.commit();
            assertEquals(1L, withdrawal.get(30, TimeUnit.SECONDS));
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM attachment_grants WHERE storage_ref = '" + ref + "'")) {
                rs.next();
                assertEquals(0, rs.getInt(1), "no grant row survives the withdrawal");
            }
        }
    }

    @Test
    @DisplayName("pruning a deleted conversation's legacy grants locks the rows in storage_ref order")
    void theLegacyGrantPruneDoesNotDeadlockWithAnOrderedLocker() throws Exception {
        String[] refs = twoRootsStoredBackwards("grants = ARRAY['conv-gone']");

        assertEquals(0L, (long) runAgainstAnOrderedLocker(refs, () -> store.deleteByConversation("conv-gone")));

        assertEquals(0, countAll("SELECT COUNT(*) FROM attachments WHERE cardinality(grants) > 0"));
    }

    @Test
    @DisplayName("erasing a library locks its documents in storage_ref order")
    void aLibraryErasureDoesNotDeadlockWithAnOrderedLocker() throws Exception {
        String[] refs = twoRootsStoredBackwards("owner_scope = 'USER', owner_key = 'library-owner', saved_at = NOW()");

        assertEquals(2L, (long) runAgainstAnOrderedLocker(refs, () -> store.deleteByOwner("library-owner")));
    }

    @Test
    @DisplayName("pseudonymising team references locks the documents in storage_ref order")
    void pseudonymisingDoesNotDeadlockWithAnOrderedLocker() throws Exception {
        for (String column : List.of("approved_by", "on_behalf_of", "user_id", "contributed_by")) {
            truncateTables(DATA_SOURCE, "attachments");
            String[] refs = twoRootsStoredBackwards("owner_scope = 'TEAM', owner_key = 'team-key', " + column + " = 'leaver'");

            runAgainstAnOrderedLocker(refs, () -> store.pseudonymizeTeamReferences("leaver", "gdpr-erased:0123456789abcdef", true));

            assertEquals(0, count("SELECT COUNT(*) FROM attachments WHERE " + column + " = ?", "leaver"), column);
        }
    }

    /**
     * Two uploaded files with {@code assignments} applied, returned in storage_ref
     * order and stored the other way round, so that a statement which locks rows as
     * it scans them takes the second one first.
     */
    private String[] twoRootsStoredBackwards(String assignments) throws Exception {
        String[] refs = new String[2];
        for (int i = 0; i < 2; i++) {
            refs[i] = store.store(("doc " + i).getBytes(StandardCharsets.UTF_8), "text/plain", "a.txt", "conv-owner", "default", null)
                    .storageRef();
        }
        Arrays.sort(refs);
        execute("UPDATE attachments SET " + assignments + " WHERE storage_ref = ?", refs[1]);
        execute("UPDATE attachments SET " + assignments + " WHERE storage_ref = ?", refs[0]);
        try (Connection conn = DATA_SOURCE.getConnection();
                Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("SELECT storage_ref FROM attachments ORDER BY ctid")) {
            assertTrue(rs.next());
            assertEquals(refs[1], rs.getString(1), "precondition: the second ref is stored first");
        }
        return refs;
    }

    /**
     * Runs {@code action} while another transaction locks the two rows one after
     * the other in storage_ref order, as a conversation's deletion does: the first
     * before {@code action} starts, the second once {@code action} waits.
     * PostgreSQL ends a lock cycle between the two by failing one of them.
     */
    private static <T> T runAgainstAnOrderedLocker(String[] refs, Callable<T> action) throws Exception {
        String lock = "SELECT 1 FROM attachments WHERE storage_ref = ? FOR UPDATE";
        FutureTask<T> task = new FutureTask<>(action);
        try (Connection conn = DATA_SOURCE.getConnection(); PreparedStatement ps = conn.prepareStatement(lock)) {
            conn.setAutoCommit(false);
            ps.setString(1, refs[0]);
            ps.execute();
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            thread.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (countAll("SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'") == 0) {
                assertFalse(task.isDone(), "the action must wait for the locked row");
                assertTrue(System.nanoTime() < deadline, "the action never waited for the locked row");
                Thread.sleep(20);
            }
            ps.setString(1, refs[1]);
            ps.execute();
            conn.commit();
        }
        return task.get(30, TimeUnit.SECONDS);
    }
}
