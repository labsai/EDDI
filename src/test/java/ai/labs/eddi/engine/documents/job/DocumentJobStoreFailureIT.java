/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.datastore.mongo.GridFsAttachmentStore;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresAttachmentStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.attachments.LibraryStoreContract;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.QuotaMode;
import ai.labs.eddi.engine.documents.DocumentWorkDir;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobRecoveryIT.MutableClock;
import ai.labs.eddi.engine.documents.job.DocumentJobRecoveryIT.Stores;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndDeleteOptions;
import jakarta.enterprise.inject.Instance;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a document job makes of an attachment store that really failed, on
 * MongoDB and PostgreSQL: a database that is not there, a large file whose
 * record is left but not its bytes, and one with a part missing, read in each
 * way a job reads.
 */
@DisplayName("a document job and a failing attachment store")
class DocumentJobStoreFailureIT extends MongoTestBase {

    private static final Duration SWEEP = Duration.ofSeconds(DocumentJobSchedules.SWEEP_INTERVAL_SECONDS);

    @TempDir
    Path dir;

    /** The ways a stage reads a stored file. */
    enum Read {
        LOAD, OPEN, COPY
    }

    static Stream<Arguments> databases() {
        return DocumentJobRecoveryIT.databases();
    }

    static Stream<Arguments> reads() {
        return databases().flatMap(db -> Stream.of(Read.values()).map(read -> Arguments.of(db.get()[0], db.get()[1], read)));
    }

    /** One job of one stage, read by {@code how}. */
    private static final class Run {
        private final MutableClock clock = new MutableClock();
        private final Stores stores;
        private final DocumentJobService service;
        private final DocumentJobRunner runner;
        private final String conversation = DocumentJobRecoveryIT.hex();
        private final DocumentJob job;
        private IAttachmentStore store;
        private Read how;
        private String part;

        @SuppressWarnings("unchecked")
        private Run(Stores stores, String root, String conversationOfRoot, Path dir) {
            this.stores = stores;
            this.store = stores.attachments();
            Instance<IAttachmentStore> instance = mock(Instance.class);
            when(instance.get()).thenAnswer(call -> store);
            service = new DocumentJobService(stores.jobs(), instance, mock(GdprComplianceService.class), DocumentJobLimits::defaults, null, null,
                    clock);
            var workDir = new DocumentWorkDir(dir.resolve("work"), "node-" + conversation, "boot", 256L * 1024 * 1024);
            runner = new DocumentJobRunner(service, stores.jobs(), () -> store, workDir, DocumentJobRunLimits::defaults, () -> 3,
                    () -> PdfWindowReader.DEFAULT_WINDOW_DEADLINE, () -> DocumentJobRecoveryIT.GUARD, null, Runnable::run, 2, clock);
            job = service.request(new DocumentJobService.Request(OwnerScope.CONVERSATION, conversationOfRoot, root, List.of(Stage.OUTLINE),
                    "cfg", new ActingAs(conversation, List.of(), null), conversation)).job();
        }

        private DocumentJob attempt(IAttachmentStore during) {
            DocumentJob claimed = stores.jobs().claim(job.id(), "node-a", clock.instant()).orElseThrow();
            DocumentJobStage stage = new DocumentJobStage() {
                @Override
                public Stage stage() {
                    return Stage.OUTLINE;
                }

                @Override
                public Progress run(Context context) throws Exception {
                    store = during;
                    switch (how) {
                        case LOAD -> context.attachments().load(part, context.readingConversation());
                        case OPEN -> {
                            try (InputStream in = context.attachments().open(part, context.readingConversation())) {
                                in.readAllBytes();
                            }
                        }
                        default -> context.pdf();
                    }
                    return context.progress();
                }
            };
            runner.run(claimed, "node-a", Map.of(Stage.OUTLINE, stage));
            clock.now = clock.now.plus(SWEEP);
            return stores.jobs().read(job.id()).orElseThrow();
        }
    }

    /** A large PDF, whose bytes are in the blob backend, and its keys there. */
    private record Large(String root, String conversation, Set<String> keys) {
    }

    private static Large large(Stores stores, boolean mongo) throws Exception {
        Set<String> before = keys(mongo);
        String conversation = DocumentJobRecoveryIT.hex();
        byte[] pdf = DocumentJobRecoveryIT.PDF;
        String root = stores.attachments().store(new ByteArrayInputStream(pdf), pdf.length, "application/pdf", "big.pdf", conversation, null,
                "user-" + conversation, null, QuotaMode.LARGE_PER_USER).storageRef();
        Set<String> added = keys(mongo);
        added.removeAll(before);
        assertEquals(1, added.size(), "one object");
        return new Large(root, conversation, added);
    }

    private static Set<String> keys(boolean mongo) throws SQLException {
        Set<String> keys = new TreeSet<>();
        if (mongo) {
            getDatabase().getCollection("attachment_blobs.files").find().map(file -> file.getString("_id")).into(keys);
            return keys;
        }
        try (Connection connection = PostgresTestBase.createDataSourceInstance().get().getConnection()) {
            try (Statement statement = connection.createStatement();
                    ResultSet table = statement.executeQuery("SELECT to_regclass('attachment_chunks')")) {
                table.next();
                if (table.getString(1) == null) {
                    return keys;
                }
            }
            try (Statement statement = connection.createStatement();
                    ResultSet rs = statement.executeQuery("SELECT DISTINCT blob_key FROM attachment_chunks")) {
                while (rs.next()) {
                    keys.add(rs.getString(1));
                }
            }
        }
        return keys;
    }

    private static void sql(String sql, String argument) throws SQLException {
        try (Connection connection = PostgresTestBase.createDataSourceInstance().get().getConnection();
                PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, argument);
            assertTrue(ps.executeUpdate() > 0, sql);
        }
    }

    private static void removeObject(boolean mongo, String key) throws SQLException {
        if (mongo) {
            getDatabase().getCollection("attachment_blobs.files").deleteOne(Filters.eq("_id", key));
            getDatabase().getCollection("attachment_blobs.chunks").deleteMany(Filters.eq("files_id", key));
        } else {
            sql("DELETE FROM attachment_chunks WHERE blob_key = ?", key);
        }
    }

    /** Removes the first or the last chunk. */
    private static void removeChunk(boolean mongo, String key, boolean last) throws SQLException {
        if (mongo) {
            assertNotNull(getDatabase().getCollection("attachment_blobs.chunks")
                    .findOneAndDelete(Filters.eq("files_id", key), new FindOneAndDeleteOptions().sort(new Document("n", last ? -1 : 1))));
        } else {
            sql("DELETE FROM attachment_chunks c WHERE blob_key = ? AND seq = (SELECT " + (last ? "max" : "min")
                    + "(seq) FROM attachment_chunks WHERE blob_key = c.blob_key)", key);
        }
    }

    private static IAttachmentStore unreachable(boolean mongo, List<MongoClient> clients) {
        if (mongo) {
            MongoClient client = MongoClients.create("mongodb://127.0.0.1:1/?serverSelectionTimeoutMS=300&connectTimeoutMS=300");
            clients.add(client);
            return new GridFsAttachmentStore(client.getDatabase("gone"));
        }
        var gone = new PGSimpleDataSource();
        gone.setUrl("jdbc:postgresql://127.0.0.1:1/gone?connectTimeout=1");
        return new PostgresAttachmentStore(PostgresTestBase.createDataSourceInstance(gone));
    }

    @ParameterizedTest(name = "{0} {2}")
    @MethodSource("reads")
    @DisplayName("a database that is not there: every job is held back, this one waits, ends naming the outage, and may run again later")
    void unreachableStore(String name, Supplier<Stores> factory, Read how) throws Exception {
        boolean mongo = "mongo".equals(name);
        Stores stores = factory.get();
        Large large = large(stores, mongo);
        Run run = new Run(stores, large.root(), large.conversation(), dir);
        run.how = how;
        run.part = large.root();
        List<MongoClient> clients = new ArrayList<>();
        try {
            IAttachmentStore gone = unreachable(mongo, clients);
            DocumentJob waiting = run.attempt(gone);
            assertEquals(State.QUEUED, waiting.state(), waiting.reason());
            assertEquals(StoreFailure.UNREACHABLE, waiting.waitsFor());
            assertEquals(1, waiting.attempts());
            run.clock.now = run.clock.now.minus(SWEEP);
            assertTrue(run.runner.isHeldBack(waiting), "every job");
            run.clock.now = run.clock.now.plus(SWEEP);

            run.attempt(gone);
            DocumentJob failed = run.attempt(gone);
            assertEquals(State.FAILED, failed.state());
            assertTrue(failed.endedByOutage(), failed.reason());
            run.clock.now = run.clock.now.plus(DocumentJobService.FIRST_COOL_DOWN);
            assertTrue(run.service.mayRunAgain(failed));
        } finally {
            clients.forEach(MongoClient::close);
        }
    }

    /** One way to ask the store about a document. */
    private interface Question {
        void ask(IAttachmentStore store, String ref, String conversation) throws Exception;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("databases")
    @DisplayName("a database that is not there is the store's outage in the index stage too, whatever was asked")
    void unreachableStoreInTheIndexStage(String name, Supplier<Stores> factory) {
        factory.get();
        List<MongoClient> clients = new ArrayList<>();
        try {
            String root = DocumentJobRecoveryIT.hex();
            IAttachmentStore gone;
            if ("mongo".equals(name)) {
                gone = unreachable(true, clients);
            } else {
                // Its schema is there already: the job's earlier stages used this store.
                var database = (PGSimpleDataSource) PostgresTestBase.createDataSourceInstance().get();
                gone = new PostgresAttachmentStore(PostgresTestBase.createDataSourceInstance(database));
                assertThrows(AttachmentNotFoundException.class, () -> gone.ownerOf(root, "conv"));
                database.setUrl("jdbc:postgresql://127.0.0.1:1/gone?connectTimeout=1");
            }
            Map<String, Question> questions = Map.of("ownerOf", IAttachmentStore::ownerOf, "rootOf", IAttachmentStore::rootOf, "getMetadata",
                    IAttachmentStore::getMetadata, "pageCount", IAttachmentStore::pageCount, "load", IAttachmentStore::load, "open",
                    IAttachmentStore::open, "listDerived",
                    (store, ref, conversation) -> store.listDerived(ref, Derivation.Kind.TEXT_PART, conversation), "findDerived",
                    (store, ref, conversation) -> store.findDerived(ref, Derivation.Kind.TEXT_PART, "w1", conversation));
            questions.forEach((asked, question) -> {
                var failure = assertThrows(AttachmentStoreException.class, () -> question.ask(gone, root, "conv"), asked);
                assertEquals(StoreFailure.Kind.UNREACHABLE, StoreFailure.of(failure, true).orElseThrow().kind(), asked);
            });
        } finally {
            clients.forEach(MongoClient::close);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("databases")
    @DisplayName("a range of a large file does not end quietly where its last part is missing; one before it is read")
    void rangeOfADamagedFile(String name, Supplier<Stores> factory) throws Exception {
        boolean mongo = "mongo".equals(name);
        Stores stores = factory.get();
        Large large = large(stores, mongo);
        IAttachmentStore store = stores.attachments();
        long size = store.getMetadata(large.root(), large.conversation()).sizeBytes();
        try (InputStream in = store.openRange(large.root(), large.conversation(), size - 10, 1_000)) {
            assertEquals(10, in.readAllBytes().length, "clipped at the end");
        }
        try (InputStream in = store.openRange(large.root(), large.conversation(), size + 5, 10)) {
            assertEquals(0, in.readAllBytes().length);
        }
        removeChunk(mongo, large.keys().iterator().next(), true);
        assertThrows(IOException.class, () -> {
            try (InputStream in = store.openRange(large.root(), large.conversation(), size - 10, 1_000)) {
                in.readAllBytes();
            }
        });
        try (InputStream in = store.openRange(large.root(), large.conversation(), 0, 10)) {
            assertEquals(10, in.readAllBytes().length);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("databases")
    @DisplayName("a download from the library does not end quietly where the file's last part is missing")
    void downloadOfADamagedFile(String name, Supplier<Stores> factory) throws Exception {
        boolean mongo = "mongo".equals(name);
        Stores stores = factory.get();
        Large large = large(stores, mongo);
        IAttachmentStore store = stores.attachments();
        LibraryEntry entry = store.promote(large.root(), large.conversation(),
                LibraryStoreContract.LIB_MINE, new LibraryMeta("Report", "report-" + large.conversation(), null, 0));
        long size = entry.sizeBytes();
        try (InputStream in = store.openLibraryRange(entry.ownerKey(), large.root(), 0, size)) {
            assertEquals(size, in.readAllBytes().length);
        }
        removeChunk(mongo, large.keys().iterator().next(), true);
        assertThrows(IOException.class, () -> {
            try (InputStream in = store.openLibraryRange(entry.ownerKey(), large.root(), 0, size)) {
                in.readAllBytes();
            }
        });
    }

    @ParameterizedTest(name = "{0} {2}")
    @MethodSource("reads")
    @DisplayName("a large file with a part missing: the job ends at once, says the file is damaged, and is not run again")
    void missingChunk(String name, Supplier<Stores> factory, Read how) throws Exception {
        if (how == Read.LOAD) {
            return; // refused for its size before a byte is read; damagedPart covers load
        }
        Stores stores = factory.get();
        for (boolean last : new boolean[]{false, true}) {
            Large large = large(stores, "mongo".equals(name));
            removeChunk("mongo".equals(name), large.keys().iterator().next(), last);
            assertDamaged(stores, large, large.root(), how);
        }
    }

    @ParameterizedTest(name = "{0} {2}")
    @MethodSource("reads")
    @DisplayName("a stored part without its bytes: load and open end the job alike")
    void damagedPart(String name, Supplier<Stores> factory, Read how) throws Exception {
        if (how == Read.COPY) {
            return; // only a document is copied
        }
        Stores stores = factory.get();
        Large large = large(stores, "mongo".equals(name));
        String part = stores.attachments().storeDerived("a stored part".getBytes(StandardCharsets.UTF_8), "text/plain", "part.txt",
                Derivation.of(large.root(), Derivation.Kind.TEXT_PART, "w1-3"), large.conversation()).storageRef();
        if ("mongo".equals(name)) {
            Document file = getDatabase().getCollection("attachments.files").find(Filters.eq("metadata.storageRef", part)).first();
            assertTrue(getDatabase().getCollection("attachments.chunks").deleteMany(Filters.eq("files_id", file.get("_id"))).getDeletedCount() > 0);
        } else {
            sql("UPDATE attachments SET data = NULL WHERE storage_ref = ?", part);
        }
        assertDamaged(stores, large, part, how);
    }

    private void assertDamaged(Stores stores, Large large, String ref, Read how) {
        Run run = new Run(stores, large.root(), large.conversation(), dir);
        run.how = how;
        run.part = ref;
        DocumentJob failed = run.attempt(stores.attachments());
        assertEquals(State.FAILED, failed.state());
        assertEquals("The outline stage failed: " + StoreFailure.DAMAGED + ".", failed.reason());
        assertEquals(1, failed.attempts());
        run.clock.now = run.clock.now.minus(SWEEP);
        assertFalse(run.runner.isHeldBack(failed), "the queue goes on");
        run.clock.now = run.clock.now.plus(Duration.ofDays(30));
        assertFalse(run.service.mayRunAgain(failed));
    }

    @ParameterizedTest(name = "{0} {2}")
    @MethodSource("reads")
    @DisplayName("a file that is not in the storage: only this job waits, a limited number of times, and then is not run again")
    void missingFile(String name, Supplier<Stores> factory, Read how) throws Exception {
        if (how == Read.LOAD) {
            return; // refused for its size before the storage is asked
        }
        Stores stores = factory.get();
        Large large = large(stores, "mongo".equals(name));
        removeObject("mongo".equals(name), large.keys().iterator().next());
        Run run = new Run(stores, large.root(), large.conversation(), dir);
        run.how = how;
        run.part = large.root();
        for (int i = 1; i <= 2; i++) {
            DocumentJob waiting = run.attempt(stores.attachments());
            assertEquals(State.QUEUED, waiting.state(), waiting.reason());
            assertEquals(StoreFailure.FILE_MISSING, waiting.waitsFor());
            run.clock.now = run.clock.now.minus(SWEEP);
            assertFalse(run.runner.isHeldBack(waiting), "the queue goes on");
            run.clock.now = run.clock.now.plus(SWEEP);
        }
        DocumentJob failed = run.attempt(stores.attachments());
        assertEquals("It was stopped after 3 attempts (eddi.documents.processing.max-attempts): " + StoreFailure.FILE_MISSING + ".",
                failed.reason());
        run.clock.now = run.clock.now.plus(Duration.ofDays(30));
        assertFalse(run.service.mayRunAgain(failed));
    }
}
