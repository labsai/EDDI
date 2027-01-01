/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.DocumentWorkDir;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.documents.spend.InMemoryDocumentSpendStore;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService.Requested;
import ai.labs.eddi.engine.documents.summary.SummaryModel;
import ai.labs.eddi.engine.documents.summary.SummaryPrompts;
import ai.labs.eddi.engine.documents.summary.SummaryRequest;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.llm.impl.SummarizationService.SummarizationResult;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A summary job end to end through the real job service, sweeper and runner,
 * with the real outline and structure stages over a real PDF and the summary
 * stage reading what they stored: the job runs to READY with exactly the
 * planned calls; stopped by a failed call it ends FAILED, a new request
 * re-opens it, and the resumed run reads no page again and repeats no call.
 */
@DisplayName("Summary job — request, run, stop, resume")
class SummaryJobRunTest {

    private static final String CONVERSATION = "65a1b2c3d4e5f6a7b8c9d0e1";
    private static final String ROOT = "65a1b2c3d4e5f6a7b8c9d0f0";
    private static final String LLM = "65f0aa11bb22cc33dd44ee01";
    private static final String USER = "user-1";
    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

    @TempDir
    Path dir;

    private InMemoryDocumentJobStore jobs;
    private DocumentJobService service;
    private IAttachmentStore store;
    private DocumentStructureService structures;
    private DocumentSummaryService summaries;
    private DocumentJobSweeper sweeper;
    private final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    /** Fails the call with this number (1-based) of the next run; 0 never. */
    private int failAt;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        jobs = new InMemoryDocumentJobStore();
        store = new InMemoryAttachmentStore().put(ROOT, "manual.pdf", "application/pdf", PdfFixtures.outlined(3, 4), CONVERSATION);
        Instance<IAttachmentStore> instance = mock(Instance.class);
        when(instance.get()).thenReturn(store);
        DocumentJobMetrics metrics = new DocumentJobMetrics(new SimpleMeterRegistry());
        DocumentJobLimits limits = new DocumentJobLimits(2, 1, 2, 3, 50, 3, Duration.ofMinutes(5));
        service = new DocumentJobService(jobs, instance, mock(GdprComplianceService.class), () -> limits, metrics, null, clock);
        DocumentWorkDir workDir = new DocumentWorkDir(dir.resolve("work"), "node-a", "boot1", 256L * 1024 * 1024);
        DocumentJobRunner runner = new DocumentJobRunner(service, jobs, () -> store, workDir, DocumentJobRunLimits::defaults, () -> 5,
                () -> PdfWindowReader.DEFAULT_WINDOW_DEADLINE, () -> DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES, metrics, Runnable::run,
                2, clock);
        runner.workDirWait = Duration.ZERO;

        LlmConfiguration.Task task = new LlmConfiguration.Task();
        task.setType("openai");
        task.setParameters(Map.of("modelName", "gpt-4o-mini"));
        LlmConfiguration config = new LlmConfiguration(List.of(task));
        InMemoryDocumentSpendStore spend = new InMemoryDocumentSpendStore();
        summaries = new DocumentSummaryService(() -> store, () -> service, () -> spend, new DocumentProcessing(() -> service, () -> store, () -> 5),
                reference -> LLM.equals(reference.id()) ? new SummaryModel.Found(config, 1) : null, DocumentSettings.none(), null, clock);

        PdfStructureExtractor extractor = new PdfStructureExtractor();
        structures = new DocumentStructureService(store, extractor, DocumentSettings.none());
        OutlineStage outline = new OutlineStage(extractor);
        StructureStage structure = new StructureStage(extractor, outline);
        AtomicInteger n = new AtomicInteger();
        SummaryStage summary = new SummaryStage(summaries, structures::availableManifest, (content, instructions, model, agent) -> {
            int number = n.incrementAndGet();
            if (number == failAt) {
                throw new IllegalStateException("model down");
            }
            calls.add(content);
            return new SummarizationResult("summary of call " + number, 500, 100, null);
        }, () -> (DocumentSpendGate) null, Runnable::run);
        sweeper = new DocumentJobSweeper(jobs, service, () -> limits, metrics, () -> "node-a/boot1", () -> List.of(outline, structure, summary),
                runner, clock);
    }

    /**
     * Two pages per unit, at most 3 summaries combined per call, 2 calls at once.
     */
    private static SummaryRequest request() {
        return new SummaryRequest(SummaryRequest.VERSION, "eddi://ai.labs.llm/llmstore/llms/" + LLM + "?version=1", "agent-1", "PAGES", 2, 12_000,
                0, 60, 300, 3, 4, 2, 5.0, null, List.of());
    }

    private DocumentManifest storedManifest() {
        return structures.availableManifest(ROOT, CONVERSATION, request().split()).orElseThrow();
    }

    private long leafCalls() {
        return calls.stream().filter(content -> content.startsWith(SummaryPrompts.TEXT_START)).count();
    }

    @Test
    @DisplayName("a requested summary job reads the PDF, then makes exactly the planned calls from the stored text, and ends READY")
    void requestRunReady() throws Exception {
        Requested requested = summaries.request(ROOT, CONVERSATION, USER, request());
        assertNotNull(requested.job(), requested.refusal());

        sweeper.sweep();

        DocumentJob job = jobs.read(requested.job().id()).orElseThrow();
        assertEquals(State.READY, job.state(), job.reason());
        assertEquals(12, job.progress().pagesTotal());
        var plan = DocumentSummaryService.plan(storedManifest(), request());
        assertEquals(6, plan.leaves().size());
        assertEquals(plan.calls(), calls.size());
        var assembled = DocumentSummaryService.assemble(store, ROOT, CONVERSATION, request(), summaries.model(request()), plan);
        assertTrue(assembled.complete());
        // the summary job does not stand for the document's reading job
        assertEquals(DocumentProcessing.Phase.NOT_STARTED,
                new DocumentProcessing(() -> service, () -> store, () -> 5).status(ROOT).phase());
    }

    @Test
    @DisplayName("stopped by a failed call it ends FAILED; asked again it re-opens and resumes: no page read twice, no call repeated")
    void stopReopenResume() throws Exception {
        failAt = 4;
        Requested first = summaries.request(ROOT, CONVERSATION, USER, request());
        sweeper.sweep();

        DocumentJob failed = jobs.read(first.job().id()).orElseThrow();
        assertEquals(State.FAILED, failed.state());
        assertTrue(failed.reason().startsWith("The summary stopped after 3 of 9 model calls"), failed.reason());
        List<String> firstRun = new ArrayList<>(calls);
        long pagesAfterFirst = jobs.pagesCharged(USER, LocalDate.ofInstant(NOW, ZoneOffset.UTC));
        assertEquals(12, pagesAfterFirst);
        calls.clear();
        failAt = 0;

        Requested again = summaries.request(ROOT, CONVERSATION, USER, request());
        assertEquals(first.job().id(), again.job().id(), "the same job, re-opened");
        assertEquals(State.QUEUED, again.job().state());
        sweeper.sweep();

        DocumentJob done = jobs.read(first.job().id()).orElseThrow();
        assertEquals(State.READY, done.state(), done.reason());
        assertEquals(pagesAfterFirst, jobs.pagesCharged(USER, LocalDate.ofInstant(NOW, ZoneOffset.UTC)), "no window read again");
        for (String content : calls) {
            assertFalse(firstRun.contains(content), "a finished call was repeated");
        }
        assertEquals(6, firstRun.stream().filter(c -> c.startsWith(SummaryPrompts.TEXT_START)).count() + leafCalls());
        assertEquals(9, firstRun.size() + calls.size());
    }
}
