/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentAccessDeniedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentBusyException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDamagedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentTooLargeForMemoryException;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.DocumentWorkDir;
import ai.labs.eddi.engine.documents.UnitBlocks;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService.Request;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.WindowPart;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import com.mongodb.MongoSocketReadException;
import com.mongodb.ServerAddress;
import dev.langchain4j.exception.AuthenticationException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The document job runner with the real stages, the real extractor and a real
 * work directory, over the in-memory job and attachment stores: a job runs to
 * READY and leaves parts from which the manifest and unit text come without the
 * PDF; a crashed job resumes after its stored windows; every limit refuses or
 * postpones with its name.
 */
@DisplayName("DocumentJobRunner — stages 0 and 1")
class DocumentJobRunnerTest {

    static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
    static final String ME = "node-a/boot1";
    static final String CONVERSATION = "65a1b2c3d4e5f6a7b8c9d0e1";
    static final String ROOT = "65a1b2c3d4e5f6a7b8c9d0f0";
    static final String USER = "user-1";
    /** 35 pages: four windows of ten. */
    static final byte[] PDF = PdfFixtures.outlined(5, 7);
    static final int WINDOW = 10;

    @TempDir
    Path dir;

    MutableClock clock;
    InMemoryDocumentJobStore jobs;
    InMemoryAttachmentStore attachments;
    IAttachmentStore store;
    PdfStructureExtractor extractor;
    SimpleMeterRegistry registry;
    DocumentJobMetrics metrics;
    DocumentJobLimits limits;
    DocumentJobRunLimits runLimits;
    long maxPartBytes = DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES;
    DocumentWorkDir workDir;
    DocumentJobService service;
    List<Runnable> held;
    boolean holdRuns;
    DocumentJobRunner runner;
    DocumentJobSweeper sweeper;
    OutlineStage outlineStage;
    StructureStage structureStage;

    static final Duration SWEEP = Duration.ofSeconds(DocumentJobSchedules.SWEEP_INTERVAL_SECONDS);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        clock = new MutableClock(NOW);
        jobs = new InMemoryDocumentJobStore();
        jobs.written = clock::instant;
        attachments = new InMemoryAttachmentStore().put(ROOT, "big.pdf", "application/pdf", PDF, CONVERSATION);
        store = spy(attachments);
        extractor = spy(new PdfStructureExtractor());
        registry = new SimpleMeterRegistry();
        metrics = new DocumentJobMetrics(registry);
        limits = new DocumentJobLimits(2, 1, 2, 3, 50, 3, Duration.ofMinutes(5));
        runLimits = DocumentJobRunLimits.defaults();
        workDir = new DocumentWorkDir(dir.resolve("work"), "node-a", "boot1", 512L * 1024 * 1024);
        Instance<IAttachmentStore> instance = mock(Instance.class);
        when(instance.get()).thenAnswer(call -> store);
        service = new DocumentJobService(jobs, instance, mock(GdprComplianceService.class), () -> limits, metrics, null, clock);
        held = new ArrayList<>();
        holdRuns = false;
        runner = newRunner(2);
        outlineStage = new OutlineStage(extractor);
        structureStage = new StructureStage(extractor, outlineStage);
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> ME, () -> List.of(outlineStage, structureStage), runner,
                clock);
    }

    DocumentJobRunner newRunner(int permits) {
        DocumentJobRunner created = new DocumentJobRunner(service, jobs, () -> store, workDir, () -> runLimits, () -> WINDOW,
                () -> PdfWindowReader.DEFAULT_WINDOW_DEADLINE, () -> maxPartBytes, metrics, task -> {
                    if (holdRuns) {
                        held.add(task);
                    } else {
                        task.run();
                    }
                }, permits, clock);
        created.workDirWait = Duration.ZERO;
        return created;
    }

    DocumentJob request(String user) {
        var result = service.request(new Request(OwnerScope.CONVERSATION, CONVERSATION, ROOT, List.of(Stage.OUTLINE, Stage.STRUCTURE), "cfg",
                new ActingAs(user, List.of(), null), user));
        assertTrue(result.accepted(), String.valueOf(result.message()));
        return result.job();
    }

    DocumentJob read(DocumentJob job) {
        return jobs.read(job.id()).orElseThrow();
    }

    int windowReads() {
        return (int) mockingDetails(extractor).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("window")).count();
    }

    // ------------------------------------------------------------ a run

    @Test
    @DisplayName("both stages run to READY: one outline part, and per window a text part and a manifest part")
    void runsToReady() throws Exception {
        DocumentJob job = request(USER);

        DocumentJobSweeper.Result result = sweeper.sweep();

        assertEquals(1, result.claimed());
        DocumentJob done = read(job);
        assertEquals(State.READY, done.state(), done.reason());
        assertEquals(new Progress(4, List.of(), 35, 35, 0.0), done.progress());
        assertEquals(4, attachments.derivedRefs(ROOT, Derivation.Kind.TEXT_PART).size());
        assertEquals(5, attachments.derivedRefs(ROOT, Derivation.Kind.MANIFEST_PART).size(), "the outline and four windows");
        assertEquals(35, attachments.pageCount(ROOT, CONVERSATION));
        assertEquals(4, windowReads());
        // Every window in its own open of the file, never the bytes on the heap.
        verify(store, never()).load(eq(ROOT), anyString());
        assertTrue(workDir.usedBytes() == 0, "the run's copy of the file is gone");
    }

    @Test
    @DisplayName("from the parts, the manifest under any split and a unit's text come without loading the PDF")
    void structureFromParts() throws Exception {
        request(USER);
        sweeper.sweep();
        DocumentStructureService structure = new DocumentStructureService(store, extractor, DocumentSettings.none());

        for (SplitConfig split : List.of(SplitConfig.defaults(), new SplitConfig(SplitStrategy.PAGES, 4, 0, 0, 0))) {
            DocumentManifest expected = extractor.manifest(PDF, ROOT, split, null);
            assertEquals(expected, structure.manifest(ROOT, CONVERSATION, split), split.toString());
        }
        // Pages 9-13 are no unit's: read without a title, as a read of the file reads
        // them.
        UnitBlocks unit = structure.blocks(new AttachmentSelector(ROOT, "9-13", null, null), CONVERSATION, null, null);
        assertEquals(extractor.blocks(PDF, new DocumentUnit(null, null, 1, null, 9, 13, 0, 0, 0, 0), BlockOptions.textOnly(), null),
                unit.blocks());
        assertFalse(unit.blocks().isEmpty());
        verify(store, never()).load(eq(ROOT), anyString());
    }

    @Test
    @DisplayName("a run is timed per stage")
    void stageDuration() throws Exception {
        request(USER);
        sweeper.sweep();
        Timer outline = registry.find(DocumentJobMetrics.JOB_DURATION).tag("stage", "outline").timer();
        Timer structure = registry.find(DocumentJobMetrics.JOB_DURATION).tag("stage", "structure").timer();
        assertNotNull(outline);
        assertNotNull(structure);
        assertEquals(1, outline.count());
        assertEquals(1, structure.count());
    }

    @Test
    @DisplayName("a charge that lands after the user's erasure is taken back: the count is not recreated and the run stops")
    void chargeAfterErasureIsRefunded() throws Exception {
        DocumentJob job = request(USER);
        DocumentJob claimed = jobs.claim(job.id(), ME, clock.instant()).orElseThrow();
        AtomicReference<Boolean> charged = new AtomicReference<>();
        AtomicReference<Boolean> stopped = new AtomicReference<>();
        DocumentJobStage erasedMidRun = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.OUTLINE;
            }

            @Override
            public Progress run(Context context) {
                // The erasure completes between the run's last check and its charge.
                jobs.deleteByUser(USER);
                charged.set(context.chargePages(10));
                stopped.set(context.stopped());
                return context.progress();
            }
        };

        runner.run(claimed, ME, Map.of(Stage.OUTLINE, erasedMidRun, Stage.STRUCTURE, erasedMidRun));

        assertEquals(false, charged.get());
        assertEquals(true, stopped.get(), "the run stops: it writes nothing more");
        assertTrue(jobs.pageCountsOfUser(USER).isEmpty(), "the erased user's count was not brought back");
    }

    @Test
    @DisplayName("pages that were charged and then not read are given back")
    void refundedPagesAreNotCounted() throws Exception {
        DocumentJob job = request(USER);
        DocumentJob claimed = jobs.claim(job.id(), ME, clock.instant()).orElseThrow();
        DocumentJobStage busy = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.OUTLINE;
            }

            @Override
            public Progress run(Context context) {
                assertTrue(context.chargePages(10));
                assertTrue(context.chargePages(10));
                context.refundPages(10);
                return context.progress();
            }
        };

        runner.run(claimed, ME, Map.of(Stage.OUTLINE, busy, Stage.STRUCTURE, busy));

        assertEquals(20, jobs.pageCountsOfUser(USER).values().stream().mapToLong(Long::longValue).sum(), "two stages, ten pages each");
    }

    @Test
    @DisplayName("a run whose root was promoted to a library publishes no further part")
    void noPartsAfterPromotion() throws Exception {
        DocumentJob job = request(USER);
        DocumentJob claimed = jobs.claim(job.id(), ME, clock.instant()).orElseThrow();
        AtomicReference<Boolean> may = new AtomicReference<>();
        DocumentJobStage promoted = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.OUTLINE;
            }

            @Override
            public Progress run(Context context) {
                jobs.rekeyOwner(ROOT, "library-user", OwnerScope.USER);
                may.set(context.mayPublish());
                return context.progress();
            }
        };

        runner.run(claimed, ME, Map.of(Stage.OUTLINE, promoted, Stage.STRUCTURE, promoted));

        assertEquals(false, may.get());
        assertEquals(State.RUNNING, read(job).state(), "the run wrote no end state; the job is left to the sweeper");
    }

    // ------------------------------------------------------------ recovery

    @Test
    @DisplayName("a node that dies after window k: the job goes stale, is re-queued, and the next run skips the stored windows")
    void resumesAfterACrash() throws Exception {
        AtomicInteger beats = new AtomicInteger();
        InMemoryDocumentJobStore dying = new InMemoryDocumentJobStore() {
            @Override
            public synchronized boolean heartbeat(String jobId, String instanceId, int claim, Progress progress, Instant now) {
                // Outline, window 1, window 2 — then the node is gone: no more writes.
                return beats.incrementAndGet() <= 3 && super.heartbeat(jobId, instanceId, claim, progress, now);
            }
        };
        jobs = dying;
        jobs.written = clock::instant;
        Instance<IAttachmentStore> instance = mockInstance();
        service = new DocumentJobService(jobs, instance, mock(GdprComplianceService.class), () -> limits, metrics, null, clock);
        runner = newRunner(2);
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> ME, () -> List.of(outlineStage, structureStage), runner,
                clock);
        DocumentJob job = request(USER);

        sweeper.sweep();
        DocumentJob stalled = read(job);
        assertEquals(State.RUNNING, stalled.state(), "the dead node never finished it");
        assertEquals(3, windowReads(), "windows 1 and 2 recorded; window 3 read, its heartbeat lost");

        beats.set(-100);
        clock.advance(Duration.ofMinutes(10));
        DocumentJobSweeper.Result recovered = sweeper.sweep();

        assertEquals(1, recovered.requeued());
        assertEquals(1, recovered.claimed());
        assertEquals(State.READY, read(job).state(), read(job).reason());
        assertEquals(4, windowReads(), "only window 4 was still missing");
        assertEquals(new Progress(4, List.of(), 35, 35, 0.0), read(job).progress());
        // The result equals an uninterrupted run: every stored part is what a fresh
        // read gives.
        Path file = PdfFixtures.writeTo(dir.resolve("reference.pdf"), PDF);
        PdfWindowReader.Options reading = PdfWindowReader.Options.of(workDir.directory(), null, null);
        PdfStructureExtractor reference = new PdfStructureExtractor();
        for (int first = 1; first <= 35; first += WINDOW) {
            int last = Math.min(35, first + WINDOW - 1);
            WindowPart window = reference.window(file, 35, first, last, null, reading);
            String unit = DocumentParts.windowUnit(first, last);
            assertArrayEquals(DocumentParts.encodeText(window),
                    attachments.load(attachments.findDerived(ROOT, Derivation.Kind.TEXT_PART, unit, CONVERSATION).orElseThrow().storageRef(),
                            CONVERSATION),
                    unit);
            assertArrayEquals(DocumentParts.encodeScan(window), attachments.load(
                    attachments.findDerived(ROOT, Derivation.Kind.MANIFEST_PART, unit, CONVERSATION).orElseThrow().storageRef(), CONVERSATION),
                    unit);
        }
        assertEquals(4, attachments.derivedRefs(ROOT, Derivation.Kind.TEXT_PART).size(), "no window stored twice");
    }

    @SuppressWarnings("unchecked")
    private Instance<IAttachmentStore> mockInstance() {
        Instance<IAttachmentStore> instance = mock(Instance.class);
        when(instance.get()).thenAnswer(call -> store);
        return instance;
    }

    @Test
    @DisplayName("two sweepers, one job: the second finds it claimed")
    void twoSweepersOneJob() throws Exception {
        holdRuns = true;
        DocumentJob job = request(USER);
        DocumentJobSweeper other = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> "node-b/boot1",
                () -> List.of(outlineStage, structureStage), newRunner(2), clock);

        assertEquals(1, sweeper.sweep().claimed());
        assertEquals(0, other.sweep().claimed());
        held.forEach(Runnable::run);

        assertEquals(State.READY, read(job).state());
        assertEquals(ME, read(job).claimedBy());
        assertEquals(4, windowReads());
    }

    @Test
    @DisplayName("the runner's permits bound the jobs this node starts, and a finished run gives its permit back")
    void permitsBoundTheNode() throws Exception {
        holdRuns = true;
        runner = newRunner(1);
        limits = new DocumentJobLimits(5, 5, 5, 5, 50, 3, Duration.ofMinutes(5));
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> ME, () -> List.of(outlineStage, structureStage), runner,
                clock);
        String second = "65a1b2c3d4e5f6a7b8c9d0f1";
        attachments.put(second, "other.pdf", "application/pdf", PDF, CONVERSATION);
        request(USER);
        service.request(new Request(OwnerScope.CONVERSATION, CONVERSATION, second, List.of(Stage.OUTLINE, Stage.STRUCTURE), "cfg",
                new ActingAs("user-2", List.of(), null), "user-2"));

        assertEquals(1, sweeper.sweep().claimed(), "one permit");
        assertEquals(0, runner.available());
        held.removeFirst().run();
        assertEquals(1, runner.available(), "the run released its permit");
        assertEquals(1, sweeper.sweep().claimed());
    }

    @Test
    @DisplayName("queued jobs are started round-robin across owners")
    void roundRobin() throws Exception {
        holdRuns = true;
        limits = new DocumentJobLimits(2, 5, 5, 5, 50, 3, Duration.ofMinutes(5));
        String otherConversation = "65a1b2c3d4e5f6a7b8c9d0e2";
        List<String> roots = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String root = "65a1b2c3d4e5f6a7b8c9d1f" + i;
            roots.add(root);
            attachments.put(root, "a.pdf", "application/pdf", PDF, CONVERSATION);
            clock.advance(Duration.ofSeconds(1));
            service.request(new Request(OwnerScope.CONVERSATION, CONVERSATION, root, List.of(Stage.OUTLINE), "cfg",
                    new ActingAs("ua", List.of(), null), "ua"));
        }
        String theirs = "65a1b2c3d4e5f6a7b8c9d2f0";
        attachments.put(theirs, "b.pdf", "application/pdf", PDF, otherConversation);
        clock.advance(Duration.ofSeconds(1));
        DocumentJob b = service.request(new Request(OwnerScope.CONVERSATION, otherConversation, theirs, List.of(Stage.OUTLINE), "cfg",
                new ActingAs("ub", List.of(), null), "ub")).job();

        sweeper.sweep();

        assertEquals(State.RUNNING, read(b).state(), "the second owner's only job is not starved by the first owner's three");
        assertEquals(1, jobs.findByUser("ua", 10).stream().filter(j -> j.state() == State.RUNNING).count());
    }

    @Test
    @DisplayName("a request nudges this node's runner: the job starts without waiting for a sweep")
    @SuppressWarnings("unchecked")
    void nudge() throws Exception {
        Event<DocumentJobRequested> event = mock(Event.class);
        doAnswer(call -> {
            sweeper.onRequested(call.getArgument(0));
            return null;
        }).when(event).fire(any());
        service = new DocumentJobService(jobs, mockInstance(), mock(GdprComplianceService.class), () -> limits, metrics, null, clock, event);
        runner = newRunner(2);
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> ME, () -> List.of(outlineStage, structureStage), runner,
                clock);

        DocumentJob job = request(USER);

        assertEquals(State.READY, read(job).state());
        verify(event).fire(new DocumentJobRequested(job.id()));
    }

    // ------------------------------------------------------------ limits

    @Test
    @DisplayName("a window as large as an int can hold ends the job after the last page instead of wrapping the cursor")
    void hugeWindowDoesNotWrap() throws Exception {
        DocumentJobRunner huge = new DocumentJobRunner(service, jobs, () -> store, workDir, () -> runLimits, () -> Integer.MAX_VALUE,
                () -> PdfWindowReader.DEFAULT_WINDOW_DEADLINE, () -> maxPartBytes, metrics, Runnable::run, 2, clock);
        huge.workDirWait = Duration.ZERO;
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> ME, () -> List.of(outlineStage, structureStage), huge, clock);
        DocumentJob job = request(USER);

        sweeper.sweep();

        DocumentJob done = read(job);
        assertEquals(State.READY, done.state(), done.reason());
        assertEquals(1, done.progress().windowsDone());
        assertEquals(35, done.progress().pagesDone());
        assertEquals(1, windowReads());
    }
    @Test
    @DisplayName("max-pages: a longer document is refused before any window is read, with the limit named")
    void maxPages() throws Exception {
        runLimits = new DocumentJobRunLimits(20, 20_000, Duration.ofMinutes(120));
        DocumentJob job = request(USER);

        sweeper.sweep();

        DocumentJob failed = read(job);
        assertEquals(State.FAILED, failed.state());
        assertTrue(failed.reason().contains("eddi.documents.processing.max-pages"), failed.reason());
        assertTrue(failed.reason().contains("35 pages"), failed.reason());
        assertEquals(0, windowReads());
        assertTrue(attachments.derivedRefs(ROOT, Derivation.Kind.MANIFEST_PART).isEmpty(), "nothing stored for a refused document");
    }

    @Test
    @DisplayName("max-pages-per-user-per-day: the job goes back to the queue, waits for tomorrow, and continues where it stopped")
    void pagesPerUserPerDay() throws Exception {
        runLimits = new DocumentJobRunLimits(5_000, 15, Duration.ofMinutes(120));
        DocumentJob job = request(USER);

        sweeper.sweep();

        DocumentJob waiting = read(job);
        assertEquals(State.QUEUED, waiting.state());
        assertEquals(0, waiting.attempts(), "waiting for a limit is not a failed attempt");
        assertEquals(2, waiting.progress().windowsDone());
        assertEquals(20, jobs.pagesCharged(USER, LocalDate.of(2026, 12, 5)), "two windows charged; the third was refused");
        assertEquals(2, windowReads());

        clock.advance(Duration.ofHours(1));
        assertEquals(0, sweeper.sweep().claimed(), "stays queued for the rest of the day");

        clock.advance(Duration.ofDays(1));
        assertEquals(1, sweeper.sweep().claimed());
        assertEquals(State.READY, read(job).state());
        assertEquals(4, windowReads(), "windows 1 and 2 were not read again");
    }

    @Test
    @DisplayName("max-job-minutes: a run that takes too long ends FAILED with the limit named; its windows stay, and a later request goes on")
    void maxJobMinutes() throws Exception {
        doAnswer(call -> {
            clock.advance(Duration.ofHours(3));
            return call.callRealMethod();
        }).when(extractor).window(any(Path.class), anyInt(), anyInt(), anyInt(), any(), any());
        DocumentJob job = request(USER);

        sweeper.sweep();

        DocumentJob failed = read(job);
        assertEquals(State.FAILED, failed.state());
        assertTrue(failed.reason().contains("eddi.documents.processing.max-job-minutes"), failed.reason());
        assertEquals(1, attachments.derivedRefs(ROOT, Derivation.Kind.TEXT_PART).size(), "the first window is kept for a resume");
        assertTrue(failed.reason().contains("what it read is kept"), failed.reason());
        assertFalse(service.mayRunAgain(failed), "not at once");

        // Each later run reads one more window; the last one has only the rest to do.
        for (int stored = 2; stored <= 4; stored++) {
            clock.advance(DocumentJobService.FIRST_COOL_DOWN);
            assertTrue(service.mayRunAgain(read(job)), read(job).reason());
            request(USER);
            clock.advance(SWEEP);
            sweeper.sweep();
            assertEquals(stored, attachments.derivedRefs(ROOT, Derivation.Kind.TEXT_PART).size());
        }
        assertEquals(4, windowReads(), "no window was read twice");
    }

    @Test
    @DisplayName("an index stage whose provider refuses the credentials says so, without the provider's text")
    void refusedCredentials() throws Exception {
        DocumentJobStage refused = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.INDEX;
            }

            @Override
            public Progress run(Context context) {
                throw new IllegalStateException(new AuthenticationException("401 at embed.internal, key sk-live-abc"));
            }
        };
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> ME, () -> List.of(outlineStage, structureStage, refused), runner,
                clock);
        DocumentJob job = service.request(new Request(OwnerScope.CONVERSATION, CONVERSATION, ROOT,
                List.of(Stage.OUTLINE, Stage.STRUCTURE, Stage.INDEX), "cfg-index", new ActingAs(USER, List.of(), null), USER)).job();
        sweeper.sweep();
        assertEquals(State.FAILED, read(job).state());
        assertEquals("The index stage failed: the embedding provider refused the configured credentials; an administrator has to correct them.",
                read(job).reason());
        assertFalse(service.mayRunAgain(read(job)));
    }

    @Test
    @DisplayName("max-job-minutes: a run that read the document and ran out of time while indexing says so, and may go on")
    void maxJobMinutesWhileIndexing() throws Exception {
        DocumentJobStage slow = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.INDEX;
            }

            @Override
            public Progress run(Context context) {
                clock.advance(Duration.ofHours(3));
                context.checkTime();
                return context.progress();
            }
        };
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> ME, () -> List.of(outlineStage, structureStage, slow), runner,
                clock);
        DocumentJob job = service.request(new Request(OwnerScope.CONVERSATION, CONVERSATION, ROOT,
                List.of(Stage.OUTLINE, Stage.STRUCTURE, Stage.INDEX), "cfg-index", new ActingAs(USER, List.of(), null), USER)).job();
        sweeper.sweep();

        String reason = read(job).reason();
        assertTrue(reason.startsWith("It read the document, but its time was up in the index stage ("), reason);
        assertTrue(reason.contains("eddi.documents.processing.max-job-minutes"), reason);
        clock.advance(DocumentJobService.FIRST_COOL_DOWN);
        assertTrue(service.mayRunAgain(read(job)));
    }

    @Test
    @DisplayName("max-job-minutes: a run that stored no new window is final, and does not say it goes on")
    void maxJobMinutesWithoutProgress() throws Exception {
        request(USER);
        sweeper.sweep(); // every window is stored
        DocumentJobStage slow = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.INDEX;
            }

            @Override
            public Progress run(Context context) {
                clock.advance(Duration.ofHours(3));
                context.checkTime();
                return context.progress();
            }
        };
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> ME, () -> List.of(outlineStage, structureStage, slow), runner,
                clock);
        DocumentJob job = service.request(new Request(OwnerScope.CONVERSATION, CONVERSATION, ROOT,
                List.of(Stage.OUTLINE, Stage.STRUCTURE, Stage.INDEX), "cfg-index", new ActingAs(USER, List.of(), null), USER)).job();
        sweeper.sweep();

        DocumentJob failed = read(job);
        assertEquals(State.FAILED, failed.state());
        assertTrue(failed.reason().contains("eddi.documents.processing.max-job-minutes"), failed.reason());
        assertTrue(failed.reason().contains("before it had stored anything new"), failed.reason());
        clock.advance(Duration.ofDays(30));
        assertFalse(service.mayRunAgain(failed));
    }

    @Test
    @DisplayName("a window that cannot be read twice is recorded as unread; the job ends PARTIAL and the manifest says so")
    void unreadWindowEndsPartial() throws Exception {
        doAnswer(call -> {
            if ((int) call.getArgument(2) == 11) {
                throw new UnreadableDocumentException("This window took too long to read.");
            }
            return call.callRealMethod();
        }).when(extractor).window(any(Path.class), anyInt(), anyInt(), anyInt(), any(), any());
        DocumentJob job = request(USER);

        sweeper.sweep();

        DocumentJob partial = read(job);
        assertEquals(State.PARTIAL, partial.state());
        assertEquals(List.of("w11-20"), partial.progress().failedWindows());
        verify(extractor, times(2)).window(any(Path.class), eq(35), eq(11), eq(20), any(), any());
        DocumentManifest manifest = new DocumentStructureService(store, extractor, DocumentSettings.none()).manifest(ROOT, CONVERSATION, null);
        assertTrue(manifest.warnings().stream().anyMatch(w -> w.startsWith("Pages 11–20 of this PDF could not be read")),
                manifest.warnings().toString());
    }

    @Test
    @DisplayName("a file that is not a PDF ends the job FAILED with the reader's message")
    void unreadableFile() throws Exception {
        attachments.put(ROOT, "big.pdf", "application/pdf", "%PDF-1.7 broken".getBytes(), CONVERSATION);
        DocumentJob job = request(USER);

        sweeper.sweep();

        DocumentJob failed = read(job);
        assertEquals(State.FAILED, failed.state());
        assertEquals("This file could not be read as a PDF.", failed.reason());
    }

    @Test
    @DisplayName("work directory too small for the file: refused with the property named")
    void workDirTooSmall() throws Exception {
        workDir = new DocumentWorkDir(dir.resolve("small"), "node-a", "boot1", 1024);
        runner = newRunner(2);
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> ME, () -> List.of(outlineStage, structureStage), runner,
                clock);
        DocumentJob job = request(USER);

        sweeper.sweep();

        assertEquals(State.FAILED, read(job).state());
        assertTrue(read(job).reason().contains("eddi.attachments.large.work-dir-max-bytes"), read(job).reason());
    }

    @Test
    @DisplayName("work directory busy: the job waits in the queue without using up an attempt")
    void workDirBusy() throws Exception {
        try (DocumentWorkDir.Reservation all = workDir.reserve(workDir.maxBytes(), Duration.ZERO)) {
            assertNotNull(all);
            DocumentJob job = request(USER);

            sweeper.sweep();

            assertEquals(State.QUEUED, read(job).state());
            assertEquals(0, read(job).attempts());
        }
        sweeper.sweep();
        assertEquals(State.READY, jobs.findByUser(USER, 1).getFirst().state());
    }

    @Test
    @DisplayName("a library document cannot be read by a job in this version: FAILED, named")
    void libraryRootRefused() throws Exception {
        IAttachmentStore library = mock(IAttachmentStore.class);
        when(library.getLibraryEntry(anyString(), anyString())).thenReturn(Optional.of(new LibraryEntry(ROOT, "t", "t", OwnerScope.USER,
                "space-1", null, USER, "big.pdf", "application/pdf", PDF.length, null, NOW, NOW, null, null)));
        store = library;
        DocumentJob job = service.request(new Request(OwnerScope.USER, "space-1", ROOT, List.of(Stage.OUTLINE, Stage.STRUCTURE), "cfg",
                new ActingAs(USER, List.of(), null), USER)).job();

        sweeper.sweep();

        assertEquals(State.FAILED, read(job).state());
        assertEquals("Background processing of a library document is not available in this version.", read(job).reason());
    }

    @Test
    @DisplayName("a job cancelled mid-run stops at its next heartbeat and writes nothing more")
    void cancelledMidRun() throws Exception {
        AtomicInteger windows = new AtomicInteger();
        DocumentJob[] job = new DocumentJob[1];
        doAnswer(call -> {
            if (windows.incrementAndGet() == 2) {
                service.cancel(job[0].id());
            }
            return call.callRealMethod();
        }).when(extractor).window(any(Path.class), anyInt(), anyInt(), anyInt(), any(), any());
        job[0] = request(USER);

        sweeper.sweep();

        assertEquals(State.CANCELLED, read(job[0]).state());
        assertEquals(2, windowReads(), "the run stopped at the heartbeat after window 2");
    }

    @Test
    @DisplayName("a window whose text is larger than the store accepts is recorded as unread; the job ends PARTIAL")
    void windowTooLargeToStore() throws Exception {
        maxPartBytes = 64;
        runner = newRunner(2);
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> ME, () -> List.of(outlineStage, structureStage), runner,
                clock);
        DocumentJob job = request(USER);

        sweeper.sweep();

        DocumentJob partial = read(job);
        assertEquals(State.PARTIAL, partial.state(), partial.reason());
        assertEquals(List.of("w1-10", "w11-20", "w21-30", "w31-35"), partial.progress().failedWindows());
    }

    @Test
    @DisplayName("a store that cannot be written postpones the job, counting the attempt, until max-attempts ends it FAILED")
    void unwritableStoreEndsAfterMaxAttempts() throws Exception {
        doThrow(new AttachmentStoreException("Failed to store", new SQLException("refused", "08001"))).when(store)
                .storeDerived(any(byte[].class), anyString(), anyString(), any(Derivation.class), anyString());
        DocumentJob job = request(USER);

        sweeper.sweep();
        assertEquals(State.QUEUED, read(job).state());
        assertEquals(1, read(job).attempts(), "the attempt is not given back");
        clock.advance(SWEEP);
        sweeper.sweep();
        assertEquals(State.QUEUED, read(job).state());
        clock.advance(SWEEP);
        sweeper.sweep();

        DocumentJob failed = read(job);
        assertEquals(State.FAILED, failed.state());
        assertTrue(failed.reason().contains("eddi.documents.processing.max-attempts"), failed.reason());
    }

    static Stream<Arguments> storeOutages() {
        List<Exception> failures = List.of(new AttachmentStoreException("Failed to read", new SQLException("connection lost", "08006")),
                new MongoSocketReadException("Prematurely reached end of stream", new ServerAddress("db.internal")));
        return failures.stream().flatMap(failure -> Stream.of("getMetadata", "findDerived").map(at -> Arguments.of(at, failure)));
    }

    /** Lets reads of the attachment store fail at {@code method}. */
    private void breakStore(String method, Exception failure) throws Exception {
        if ("getMetadata".equals(method)) {
            doAnswer(call -> {
                throw failure;
            }).when(store).getMetadata(anyString(), anyString());
        } else {
            doAnswer(call -> {
                throw failure;
            }).when(store).findDerived(anyString(), any(), startsWith("w"), anyString());
        }
    }

    @ParameterizedTest
    @MethodSource("storeOutages")
    @DisplayName("a store that cannot be read postpones the job, counting the attempt; it goes on when the store is back, or fails naming it")
    void unreadableStore(String method, Exception failure) throws Exception {
        breakStore(method, failure);
        DocumentJob job = request(USER);
        sweeper.sweep();
        assertEquals(State.QUEUED, read(job).state(), String.valueOf(read(job).reason()));
        assertEquals(1, read(job).attempts());

        store = spy(attachments); // back
        clock.advance(SWEEP);
        sweeper.sweep();
        assertEquals(State.READY, read(job).state(), String.valueOf(read(job).reason()));
    }

    @Test
    @DisplayName("a store that stays unreadable ends the job after max-attempts, and the reason names it")
    void unreadableStoreEnds() throws Exception {
        breakStore("findDerived", new AttachmentStoreException("Failed to read", new SQLException("refused", "08001")));
        DocumentJob job = request(USER);
        for (int i = 0; i < 3; i++) {
            sweeper.sweep();
            clock.advance(SWEEP);
        }
        assertEquals(State.FAILED, read(job).state());
        assertEquals("It could not continue after 3 attempts (eddi.documents.processing.max-attempts): the document store could not be reached.",
                read(job).reason());
    }

    static Stream<Arguments> storeAnswers() {
        return Stream.of(Arguments.of(new AttachmentNotFoundException("gone"), ": a stored file of this document no longer exists."),
                Arguments.of(new AttachmentAccessDeniedException("no"),
                        ": the document may no longer be read by the conversation it was uploaded to."),
                Arguments.of(new AttachmentTooLargeForMemoryException(2, 1),
                        ": a stored file of this document is too large to be read at once (eddi.attachments.max-size-bytes)."),
                Arguments.of(new AttachmentStoreException("The file records no owner."), ": the document store refused a file of this document."),
                Arguments.of(new AttachmentDamagedException("no bytes"),
                        ": a stored file of this document is damaged: its bytes, or a part of them, are missing or unreadable."),
                Arguments.of(new IllegalStateException("bug"), "."));
    }

    @ParameterizedTest
    @MethodSource("storeAnswers")
    @DisplayName("what the store answers is no outage: a file gone, refused or too large fails the job at once")
    void anAnswerIsNoOutage(Exception failure, String sentence) throws Exception {
        breakStore("findDerived", failure);
        DocumentJob job = request(USER);
        sweeper.sweep();
        assertEquals(State.FAILED, read(job).state());
        assertEquals("The structure stage failed" + sentence, read(job).reason());
        assertFalse(runner.isHeldBack(read(job)), "the queue goes on");
    }

    static Stream<Arguments> thisJobsTrouble() {
        return Stream.of(Arguments.of(new AttachmentBusyException("Too many concurrent uploads for this source. Please retry."),
                "another upload held the document store for too long"),
                Arguments.of(new AttachmentStoreException("Failed to load", new NoSuchFileException("/data/blobs/x")),
                        "a stored file of this document could not be found in the file storage"),
                Arguments.of(new AttachmentStoreException("Failed to load", new SQLException("deadlock detected", "40P01")),
                        "the document store could not read or write a file of this document"));
    }

    @ParameterizedTest
    @MethodSource("thisJobsTrouble")
    @DisplayName("trouble with one document's file: only its job waits, a limited number of times, says why, and is not run again by later requests")
    void onlyThisJobWaits(Exception failure, String why) throws Exception {
        breakStore("findDerived", failure);
        DocumentJob job = request(USER);
        for (int i = 0; i < 3; i++) {
            sweeper.sweep();
            assertFalse(runner.isHeldBack(read(job)), "other jobs go on");
            if (i < 2) {
                assertEquals(State.QUEUED, read(job).state());
                assertEquals(why, read(job).waitsFor());
                clock.advance(SWEEP);
            }
        }
        DocumentJob failed = read(job);
        assertEquals("It was stopped after 3 attempts (eddi.documents.processing.max-attempts): " + why + ".", failed.reason());
        clock.advance(Duration.ofDays(30));
        assertFalse(service.mayRunAgain(failed));
    }

    // ------------------------------------------------------------ a check that
    // cannot be made

    /** Lets the look at the document's owner fail, as a store that went away. */
    private void breakTheCheck(int afterCalls) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(call -> {
            if (calls.incrementAndGet() > afterCalls) {
                throw new AttachmentStoreException("Failed to read", new SQLException("connection lost", "08006"));
            }
            return call.callRealMethod();
        }).when(store).rootOf(anyString(), anyString());
    }

    @Test
    @DisplayName("the store goes away while a job runs: no part is stored unchecked, the job waits with its true reason, and runs when it is back")
    void checkCannotBeMade() throws Exception {
        DocumentJob job = request(USER);
        breakTheCheck(2);
        sweeper.sweep();

        DocumentJob waiting = read(job);
        assertEquals(State.QUEUED, waiting.state(), "not RUNNING until it is stale");
        assertEquals("the document store could not be reached", waiting.waitsFor());
        assertEquals(1, waiting.attempts());
        assertTrue(runner.isHeldBack(waiting));
        assertTrue(attachments.derivedRefs(ROOT, Derivation.Kind.TEXT_PART).size() <= 1, "it stopped at the first check it could not make");

        store = spy(attachments);
        clock.advance(SWEEP);
        sweeper.sweep();
        assertEquals(State.READY, read(job).state());
    }

    @Test
    @DisplayName("the store goes away on the last attempt: the job ends with the outage as its reason, and a later request runs it again")
    void checkCannotBeMadeOnTheLastAttempt() throws Exception {
        limits = new DocumentJobLimits(2, 1, 2, 3, 50, 1, Duration.ofMinutes(5));
        DocumentJob job = request(USER);
        breakTheCheck(2);
        sweeper.sweep();

        assertEquals(State.FAILED, read(job).state());
        assertTrue(read(job).endedByOutage(), read(job).reason());
        clock.advance(DocumentJobService.FIRST_COOL_DOWN);
        assertTrue(service.mayRunAgain(read(job)));
    }

    @Test
    @DisplayName("a document erased meanwhile still cancels the job, whatever state it was to get")
    void erasedDocumentCancels() throws Exception {
        DocumentJob job = request(USER);
        DocumentJob claimed = jobs.claim(job.id(), ME, clock.instant()).orElseThrow();
        doThrow(new AttachmentNotFoundException("gone")).when(store).rootOf(anyString(), anyString());
        assertFalse(service.finish(claimed, ME, State.READY, claimed.progress(), null));
        assertEquals(State.CANCELLED, read(job).state());
    }

    /** A job store that cannot be written while {@code down}. */
    private static final class Unwritable extends InMemoryDocumentJobStore {
        private boolean down;

        private void check() {
            if (down) {
                throw new DocumentJobStoreException("Failed to write", new SQLException("refused", "08001"));
            }
        }

        @Override
        public synchronized boolean heartbeat(String jobId, String instanceId, int claim, Progress progress, Instant now) {
            check();
            return super.heartbeat(jobId, instanceId, claim, progress, now);
        }

        @Override
        public synchronized boolean finish(String jobId, String instanceId, int claim, State terminal, Progress progress, String reason) {
            check();
            return super.finish(jobId, instanceId, claim, terminal, progress, reason);
        }

        @Override
        public synchronized boolean postpone(String jobId, String instanceId, int claim, Progress progress, boolean countsAsAttempt,
                                             String reason) {
            check();
            return super.postpone(jobId, instanceId, claim, progress, countsAsAttempt, reason);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    @DisplayName("the job store itself goes away: the state is owed and written once it is back, also over the end the staleness rule wrote")
    void stateIsOwed(int maxAttempts) throws Exception {
        limits = new DocumentJobLimits(2, 1, 2, 3, 50, maxAttempts, Duration.ofMinutes(5));
        var unwritable = new Unwritable();
        jobs = unwritable;
        jobs.written = clock::instant;
        service = new DocumentJobService(jobs, mockInstance(), mock(GdprComplianceService.class), () -> limits, metrics, null, clock);
        runner = newRunner(2);
        List<Runnable> owed = new ArrayList<>();
        runner.later = (delay, task) -> owed.add(task);
        DocumentJob job = request(USER);
        DocumentJobStage meetsOutage = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.OUTLINE;
            }

            @Override
            public Progress run(Context context) {
                unwritable.down = true;
                context.heartbeat(new Progress(0, List.of(), 0, null, 0.5));
                return context.progress();
            }
        };
        DocumentJob claimed = jobs.claim(job.id(), ME, clock.instant()).orElseThrow();
        runner.run(claimed, ME, Map.of(Stage.OUTLINE, meetsOutage, Stage.STRUCTURE, meetsOutage));
        assertEquals(State.RUNNING, read(job).state());
        assertEquals(1, owed.size());
        owed.removeFirst().run();
        assertEquals(1, owed.size(), "still down: tried again");

        unwritable.down = false;
        if (maxAttempts == 1) {
            clock.advance(Duration.ofMinutes(10));
            assertEquals(1, jobs.failStale(clock.instant().minus(Duration.ofMinutes(5)), 1));
            assertEquals(DocumentJob.REASON_ATTEMPTS_EXHAUSTED, read(job).reason());
        }
        owed.removeFirst().run();
        assertTrue(owed.isEmpty());
        assertEquals(0.5, read(job).progress().costUsd(), "what was spent is not lost with the heartbeat");
        if (maxAttempts == 1) {
            assertEquals(State.FAILED, read(job).state());
            assertTrue(read(job).endedByOutage(), read(job).reason());
        } else {
            assertEquals(State.QUEUED, read(job).state());
            assertEquals("the document store could not be reached", read(job).waitsFor());
        }
    }

    @Test
    @DisplayName("a file cut off in the middle is not a store outage: the job ends at once")
    void truncatedFileIsNoOutage() {
        attachments = new InMemoryAttachmentStore().put(ROOT, "big.pdf", "application/pdf", Arrays.copyOf(PDF, PDF.length / 2), CONVERSATION);
        store = spy(attachments);
        DocumentJob job = request(USER);
        sweeper.sweep();
        assertEquals(1, read(job).attempts());
        assertTrue(Set.of(State.FAILED, State.PARTIAL, State.READY).contains(read(job).state()), read(job).toString());
        assertFalse(String.valueOf(read(job).reason()).contains("attachment store"), read(job).reason());
    }

    @Test
    @DisplayName("a run handed to another thread carries the org binding of whoever started it")
    void launchedRunKeepsTheOrgBinding() throws Exception {
        AtomicReference<Optional<OrgId>> seen = new AtomicReference<>();
        DocumentJobRunner threaded = new DocumentJobRunner(service, jobs, () -> store, workDir, () -> runLimits, () -> WINDOW,
                () -> PdfWindowReader.DEFAULT_WINDOW_DEADLINE, () -> maxPartBytes, metrics, task -> {
                    Thread thread = new Thread(task);
                    thread.start();
                    try {
                        thread.join();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }, 2, clock);

        OrgContext.runAs(OrgId.DEFAULT, () -> threaded.launch(() -> seen.set(OrgContext.current())));

        assertEquals(Optional.of(OrgId.DEFAULT), seen.get());
    }

    @Test
    @DisplayName("a job's whole read may take as long as the job may run (max-job-minutes), not a turn's read deadline")
    void readDeadlineIsTheJobLimit() throws Exception {
        runLimits = new DocumentJobRunLimits(DocumentJobRunLimits.DEFAULT_MAX_PAGES, DocumentJobRunLimits.DEFAULT_MAX_PAGES_PER_USER_PER_DAY,
                Duration.ofMinutes(45));
        List<Duration> seen = new ArrayList<>();
        DocumentJobStage probe = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.OUTLINE;
            }

            @Override
            public Progress run(Context context) {
                seen.add(context.reading().readDeadline());
                return context.progress();
            }
        };
        DocumentJobSweeper probing = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> ME, () -> List.of(probe), runner,
                clock);
        service.request(new Request(OwnerScope.CONVERSATION, CONVERSATION, ROOT, List.of(Stage.OUTLINE), "cfg",
                new ActingAs(USER, List.of(), null), USER));

        probing.sweep();

        assertEquals(List.of(Duration.ofMinutes(45)), seen);
    }
}
