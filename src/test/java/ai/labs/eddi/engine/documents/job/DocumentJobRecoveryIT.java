/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.datastore.mongo.GridFsAttachmentStore;
import ai.labs.eddi.datastore.mongo.GridFsBlobBackend;
import ai.labs.eddi.datastore.mongo.MongoDocumentJobStore;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PgChunksBlobBackend;
import ai.labs.eddi.datastore.postgres.PostgresAttachmentStore;
import ai.labs.eddi.datastore.postgres.PostgresDocumentJobStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentTooLargeForMemoryException;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.QuotaMode;
import ai.labs.eddi.engine.attachments.blob.BlobBackendSelector;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.DocumentWorkDir;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService.Request;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Crash recovery of a document job on MongoDB and PostgreSQL (Testcontainers,
 * the containers shared by {@link MongoTestBase} and {@link PostgresTestBase}),
 * with the real attachment and job stores and a root stored in the blob
 * backend, above the memory guard — so {@code load()} of it would refuse, and
 * the job must read it from disk.
 * <p>
 * A node dies after window <i>k</i>; the clock moves past the staleness; a
 * sweep re-queues the job and the next run finishes it. The result — every
 * window's text and measurements, and the manifest assembled from them — is
 * byte for byte what an uninterrupted run stores for the same bytes.
 */
@DisplayName("document job recovery")
class DocumentJobRecoveryIT extends MongoTestBase {

    /** 35 pages: twelve windows of three, each one smaller than the file. */
    static final byte[] PDF = PdfFixtures.outlined(5, 7);
    static final int WINDOW = 3;
    static final int WINDOWS = (35 + WINDOW - 1) / WINDOW;
    static final String USER = "user-recovery";
    /**
     * The memory guard: below the PDF, so the root is a large file; above every
     * part.
     */
    static final long GUARD = PDF.length - 1L;

    @TempDir
    Path dir;

    record Stores(IAttachmentStore attachments, IDocumentJobStore jobs) {
    }

    static Stream<Arguments> databases() {
        Supplier<Stores> mongo = () -> {
            var database = getDatabase();
            GridFsAttachmentStore attachments = new GridFsAttachmentStore(database);
            configure(attachments, BlobBackendSelector.of(new GridFsBlobBackend(database, 8 * 1024)));
            return new Stores(attachments, new MongoDocumentJobStore(database));
        };
        Supplier<Stores> postgres = () -> {
            Instance<DataSource> dataSource = PostgresTestBase.createDataSourceInstance();
            PostgresAttachmentStore attachments = new PostgresAttachmentStore(dataSource);
            configure(attachments, BlobBackendSelector.of(new PgChunksBlobBackend(dataSource::get, 8 * 1024)));
            return new Stores(attachments, new PostgresDocumentJobStore(dataSource));
        };
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    /** Small enough a memory guard that the fixture is a large file. */
    private static void configure(IAttachmentStore store, BlobBackendSelector backends) {
        try {
            set(store, "maxSizeBytes", GUARD);
            set(store, "blobBackends", backends);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    static String hex() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }

    static final class MutableClock extends Clock {
        Instant now = Instant.now();

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /**
     * Thrown where a node dies: no stage catches it, so nothing more is written.
     */
    static final class NodeDied extends Error {
        NodeDied() {
            super("the node died", null, false, false);
        }
    }

    /** One node's machinery over the shared stores. */
    final class Node {
        final DocumentJobService service;
        final DocumentJobSweeper sweeper;

        @SuppressWarnings("unchecked")
        Node(Stores stores, MutableClock clock, String instanceId, int dieAfterWindows) {
            DocumentJobMetrics metrics = new DocumentJobMetrics(new SimpleMeterRegistry());
            DocumentJobLimits limits = new DocumentJobLimits(2, 1, 2, 3, 50, 3, Duration.ofMinutes(5));
            Instance<IAttachmentStore> instance = mock(Instance.class);
            when(instance.get()).thenReturn(stores.attachments());
            service = new DocumentJobService(stores.jobs(), instance, mock(GdprComplianceService.class), () -> limits, metrics, null, clock);
            DocumentWorkDir workDir = new DocumentWorkDir(dir.resolve("work"), instanceId.replace('/', '-'), "boot", 256L * 1024 * 1024);
            DocumentJobRunner runner = new DocumentJobRunner(service, stores.jobs(), stores::attachments, workDir,
                    DocumentJobRunLimits::defaults, () -> WINDOW, () -> PdfWindowReader.DEFAULT_WINDOW_DEADLINE, () -> GUARD, metrics, Runnable::run,
                    2, clock);
            PdfStructureExtractor extractor = new PdfStructureExtractor();
            OutlineStage outline = new OutlineStage(extractor);
            StructureStage structure = new StructureStage(extractor, outline);
            DocumentJobStage dyingStructure = new DocumentJobStage() {
                @Override
                public Stage stage() {
                    return Stage.STRUCTURE;
                }

                @Override
                public Progress run(Context context) throws Exception {
                    return structure.run(dieAfterWindows < 0 ? context : new Dying(context, dieAfterWindows));
                }
            };
            sweeper = new DocumentJobSweeper(stores.jobs(), service, () -> limits, metrics, () -> instanceId,
                    () -> List.of(outline, dyingStructure), runner, clock);
        }
    }

    /** A context whose node dies at the heartbeat after window {@code k + 1}. */
    static final class Dying implements DocumentJobStage.Context {
        private final DocumentJobStage.Context inner;
        private final int windows;
        private int beats;

        Dying(DocumentJobStage.Context inner, int windows) {
            this.inner = inner;
            this.windows = windows;
        }

        @Override
        public DocumentJob job() {
            return inner.job();
        }

        @Override
        public Progress progress() {
            return inner.progress();
        }

        @Override
        public boolean heartbeat(Progress progress) {
            if (++beats > windows) {
                throw new NodeDied();
            }
            return inner.heartbeat(progress);
        }

        @Override
        public boolean stopped() {
            return inner.stopped();
        }

        @Override
        public DocumentJobRunLimits runLimits() {
            return inner.runLimits();
        }

        @Override
        public IAttachmentStore attachments() {
            return inner.attachments();
        }

        @Override
        public String readingConversation() {
            return inner.readingConversation();
        }

        @Override
        public Path pdf() throws Exception {
            return inner.pdf();
        }

        @Override
        public PdfWindowReader.Options reading() {
            return inner.reading();
        }

        @Override
        public int windowPages() {
            return inner.windowPages();
        }

        @Override
        public void checkTime() {
            inner.checkTime();
        }

        @Override
        public void windowStored() {
            inner.windowStored();
        }

        @Override
        public boolean chargePages(int pages) {
            return inner.chargePages(pages);
        }

        @Override
        public boolean mayPublish() {
            return inner.mayPublish();
        }

        @Override
        public long maxPartBytes() {
            return inner.maxPartBytes();
        }
    }

    private static String store(IAttachmentStore attachments, String conversation) throws Exception {
        Attachment root = attachments.store(new ByteArrayInputStream(PDF), PDF.length, "application/pdf", "big.pdf", conversation, null, USER,
                null, QuotaMode.LARGE_PER_USER);
        return root.storageRef();
    }

    private static DocumentJob request(DocumentJobService service, String conversation, String root) {
        var result = service.request(new Request(OwnerScope.CONVERSATION, conversation, root, List.of(Stage.OUTLINE, Stage.STRUCTURE), "cfg",
                new ActingAs(USER, List.of(), null), USER));
        assertEquals(null, result.message());
        return result.job();
    }

    /** Hash of every stored part of a root, by kind and unit. */
    private static Map<String, String> partHashes(IAttachmentStore attachments, String root, String conversation) throws Exception {
        Map<String, String> hashes = new LinkedHashMap<>();
        hashes.put("outline", sha(attachments.load(
                attachments.findDerived(root, Derivation.Kind.MANIFEST_PART, DocumentParts.OUTLINE_UNIT, conversation).orElseThrow().storageRef(),
                conversation)));
        for (int first = 1; first <= 35; first += WINDOW) {
            String unit = DocumentParts.windowUnit(first, Math.min(35, first + WINDOW - 1));
            for (Derivation.Kind kind : List.of(Derivation.Kind.TEXT_PART, Derivation.Kind.MANIFEST_PART)) {
                hashes.put(kind + ":" + unit, sha(attachments.load(
                        attachments.findDerived(root, kind, unit, conversation).orElseThrow().storageRef(), conversation)));
            }
        }
        return hashes;
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static DocumentManifest refless(DocumentManifest m) {
        return new DocumentManifest(null, m.sha256(), m.pageCount(), m.splitUsed(), m.units(), m.embeddedFiles(), m.warnings(),
                m.repeatedImages());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("databases")
    @DisplayName("an index job a drained node gave back runs on a node that never holds the sweep")
    void drainedNodeHoldsTheSweep(String name, Supplier<Stores> factory) throws Exception {
        Stores stores = factory.get();
        MutableClock clock = new MutableClock();
        Node node = new Node(stores, clock, "node-a/1", -1);
        String conversation = hex();
        String root = store(stores.attachments(), conversation);
        DocumentJob job = stores.jobs().create(DocumentJob.queued(OwnerScope.CONVERSATION, conversation, root, List.of(Stage.INDEX), "cfg",
                new ActingAs(USER, List.of(), null), USER, clock.now.minusSeconds(60)));
        DocumentJobSweeper drained = indexing(stores, node.service, clock, "node-a/1", true);
        DocumentJobSweeper idle = indexing(stores, node.service, clock, "node-b/1", false);

        drained.sweep();
        assertEquals(State.QUEUED, stores.jobs().read(job.id()).orElseThrow().state());
        idle.lookAtQueue();
        assertEquals(State.READY, stores.jobs().read(job.id()).orElseThrow().state());
    }

    private static DocumentJobSweeper indexing(Stores stores, DocumentJobService service, Clock clock, String instanceId, boolean drained) {
        DocumentJobStage index = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.INDEX;
            }

            @Override
            public boolean paused() {
                return drained;
            }

            @Override
            public Progress run(Context context) {
                return context.progress();
            }
        };
        return new DocumentJobSweeper(stores.jobs(), service, () -> new DocumentJobLimits(2, 1, 2, 3, 50, 3, Duration.ofMinutes(5)), null,
                () -> instanceId, () -> List.of(index), clock);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("databases")
    @DisplayName("a node dies after window k; after staleness a sweep re-queues it and the result equals an uninterrupted run")
    void resumesAfterACrash(String name, Supplier<Stores> factory) throws Exception {
        Stores stores = factory.get();
        MutableClock clock = new MutableClock();
        String conversation = hex();
        String root = store(stores.attachments(), conversation);
        assertThrows(AttachmentTooLargeForMemoryException.class, () -> stores.attachments().load(root, conversation),
                "the root is a large file: a job that loaded it would fail");

        Node dying = new Node(stores, clock, "node-a/" + hex(), 2);
        DocumentJob job = request(dying.service, conversation, root);
        dying.sweeper.sweep();
        DocumentJob stalled = stores.jobs().read(job.id()).orElseThrow();
        assertEquals(State.RUNNING, stalled.state(), "the dead node never finished it");
        assertEquals(2, stalled.progress().windowsDone());

        clock.now = clock.now.plus(Duration.ofMinutes(10));
        Node survivor = new Node(stores, clock, "node-b/" + hex(), -1);
        DocumentJobSweeper.Result recovered = survivor.sweeper.sweep();

        DocumentJob done = stores.jobs().read(job.id()).orElseThrow();
        // The database is shared with other tests, so only this job's own recovery is
        // asserted:
        // the sweep requeued at least one job, and this one was claimed again (attempt
        // 2).
        assertTrue(recovered.requeued() >= 1, name);
        assertEquals(2, done.attempts(), name);
        assertEquals(State.READY, done.state(), done.reason());
        assertEquals(new Progress(WINDOWS, List.of(), 35, 35, 0.0), done.progress());
        assertEquals(35, stores.attachments().pageCount(root, conversation));
        assertEquals(WINDOWS, stores.attachments().listDerived(root, Derivation.Kind.TEXT_PART, conversation).size(), "no window stored twice");

        // The same bytes, uploaded again and processed without a crash.
        String otherConversation = hex();
        String otherRoot = store(stores.attachments(), otherConversation);
        Node clean = new Node(stores, clock, "node-c/" + hex(), -1);
        request(clean.service, otherConversation, otherRoot);
        clean.sweeper.sweep();

        assertEquals(partHashes(stores.attachments(), otherRoot, otherConversation), partHashes(stores.attachments(), root, conversation));
        DocumentStructureService structure = new DocumentStructureService(stores.attachments(), new PdfStructureExtractor(), DocumentSettings.none());
        DocumentManifest resumed = structure.manifest(root, conversation, SplitConfig.defaults());
        assertEquals(refless(structure.manifest(otherRoot, otherConversation, SplitConfig.defaults())), refless(resumed));
        assertEquals(refless(new PdfStructureExtractor().manifest(PDF, null, SplitConfig.defaults(), null)), refless(resumed),
                "and both equal a single read of the bytes");
    }
}
