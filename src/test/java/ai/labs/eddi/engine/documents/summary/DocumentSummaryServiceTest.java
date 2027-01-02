/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.summary;

import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.ConfigurationReferenceAccess;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.SummaryCacheKey;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.documents.spend.InMemoryDocumentSpendStore;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService.Assembled;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService.Requested;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Node;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Plan;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-4b.2: the summary service — requests and their jobs, the per-document
 * daily limit, the model reference, the cache key and the summary assembled
 * from the cache, which one owner's root never serves to another.
 */
@DisplayName("DocumentSummaryService")
class DocumentSummaryServiceTest {

    static final String CONV_A = "64b7f0c2a1d3e4f5a6b7c8d9";
    static final String CONV_B = "64b7f0c2a1d3e4f5a6b7c8ff";
    static final String ROOT_A = "6560a1b2c3d4e5f6a7b8c9d0";
    static final String ROOT_B = "6560a1b2c3d4e5f6a7b8c9ee";
    static final String LLM = "65f0aa11bb22cc33dd44ee01";
    static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

    private InMemoryAttachmentStore store;
    private DocumentJobService jobs;
    private InMemoryDocumentSpendStore spend;
    private DocumentSummaryService service;

    @BeforeEach
    void setUp() {
        store = new InMemoryAttachmentStore().put(ROOT_A, "book.pdf", "application/pdf", new byte[]{1, 2, 3}, CONV_A)
                .put(ROOT_B, "book.pdf", "application/pdf", new byte[]{1, 2, 3}, CONV_B);
        jobs = mock(DocumentJobService.class);
        spend = new InMemoryDocumentSpendStore();
        LlmConfiguration.Task task = new LlmConfiguration.Task();
        task.setType("anthropic");
        task.setParameters(Map.of("modelName", "claude-haiku:latest"));
        LlmConfiguration config = new LlmConfiguration(List.of(task));
        service = new DocumentSummaryService(() -> store, () -> jobs, () -> spend, new DocumentProcessing(() -> null, () -> store, () -> 50),
                reference -> LLM.equals(reference.id())
                        ? new SummaryModel.Found(config, reference.version() != null ? reference.version() : 7)
                        : null,
                DocumentSettings.none(), null, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    static SummaryRequest request(String focus) {
        return new SummaryRequest(SummaryRequest.VERSION, LLM, "agent-1", "OUTLINE", 10, 12_000, 500, 60, 300, 12, 4, 4, 5.0, focus, List.of());
    }

    private static DocumentJob job(State state, String hash) {
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, CONV_A, ROOT_A, DocumentSummaryService.STAGES, hash, state,
                new ActingAs("user-1", List.of(), null), "user-1", null, null, 0, 0, Progress.NONE, null, NOW, NOW);
    }

    static DocumentManifest manifest(String root, int leaves) {
        List<DocumentUnit> units = new ArrayList<>();
        for (int i = 1; i <= leaves; i++) {
            units.add(new DocumentUnit("u" + i, "Part " + i, 1, null, i, i, 1000, 0, 0, 0));
        }
        return new DocumentManifest(root, "sha", leaves, SplitStrategy.OUTLINE, units, List.of(), List.of());
    }

    @Nested
    @DisplayName("jobs and requests")
    class Jobs {

        @Test
        @DisplayName("a summary job runs outline, structure and summary under the reading hash plus the request's hash")
        void configHash() {
            SummaryRequest request = request(null);
            String hash = service.configHash(request);

            assertEquals("structure-v1:window-pages=50;summary-v1:req=" + request.hash(), hash);
            assertEquals(Optional.of(request.hash()), DocumentSummaryService.requestHashOf(hash));
            assertTrue(hash.length() <= DocumentJob.MAX_CONFIG_HASH_LENGTH);
            assertEquals(Optional.empty(), DocumentSummaryService.requestHashOf("structure-v1:window-pages=50"));
            assertNotEquals(request.hash(), request("costs").hash(), "a focus is another request");
        }

        @Test
        @DisplayName("a request is stored on the document once, and read back only when its content matches its name")
        void requestRoundTrip() throws Exception {
            SummaryRequest request = request("risks");
            request.store(store, ROOT_A, CONV_A);
            request.store(store, ROOT_A, CONV_A);

            assertEquals(Optional.of(request), SummaryRequest.find(store, ROOT_A, request.hash(), CONV_A));
            assertEquals(1, store.listDerived(ROOT_A, Derivation.Kind.SUMMARY, CONV_A).size());
            assertEquals(Optional.empty(), SummaryRequest.find(store, ROOT_A, "0000000000000000", CONV_A));
        }

        @Test
        @DisplayName("at most max-calls-per-document-per-day summary jobs start for one document; a running job is not counted again")
        void dailyLimitPerDocument() {
            SummaryRequest request = request(null);
            String hash = service.configHash(request);
            when(jobs.statusOfRoot(ROOT_A)).thenReturn(List.of());
            when(jobs.request(any())).thenReturn(new DocumentJobService.RequestResult(job(State.QUEUED, hash), null, null));

            for (int i = 0; i < DocumentSettings.DEFAULT_SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY; i++) {
                Requested ok = service.request(ROOT_A, CONV_A, "user-1", request);
                assertNotNull(ok.job(), String.valueOf(ok.refusal()));
            }
            Requested refused = service.request(ROOT_A, CONV_A, "user-1", request);

            assertNull(refused.job());
            assertTrue(refused.refusal().contains("max-calls-per-document-per-day"), refused.refusal());
            long today = LocalDate.ofInstant(NOW, ZoneOffset.UTC).toEpochDay();
            assertEquals(3, spend.findBySubject(SubjectKind.DOCUMENT, ROOT_A, 1).getFirst().calls());
            assertEquals(today, spend.findBySubject(SubjectKind.DOCUMENT, ROOT_A, 1).getFirst().epochDay());

            // a job that is already queued is answered without counting
            when(jobs.statusOfRoot(ROOT_A)).thenReturn(List.of(job(State.RUNNING, hash)));
            when(jobs.request(any())).thenReturn(new DocumentJobService.RequestResult(job(State.RUNNING, hash), null, null));
            assertNotNull(service.request(ROOT_A, CONV_A, "user-1", request).job());
            assertEquals(3, spend.findBySubject(SubjectKind.DOCUMENT, ROOT_A, 1).getFirst().calls());
        }

        @Test
        @DisplayName("a library document is not summarized in this version, and nothing is requested")
        void libraryDocument() {
            store.owner(ROOT_A, new OwnerRef(OwnerScope.USER, "space", "user-1"));

            Requested refused = service.request(ROOT_A, CONV_A, "user-1", request(null));

            assertNull(refused.job());
            verify(jobs, never()).request(any());
        }
    }

    @Nested
    @DisplayName("the model")
    class Model {

        @Test
        @DisplayName("the reference names an LLM configuration's first task: provider, model and the read version in the producer")
        void resolves() throws Exception {
            SummaryModel model = service.model(request(null));

            assertEquals("anthropic", model.provider());
            assertEquals("claude-haiku:latest", model.model());
            assertEquals(LLM + "@7", model.llmConfigId());
            assertEquals("anthropic/claude-haiku:latest", model.pricingModel());
        }

        @Test
        @DisplayName("a URI with a version, a bare id and junk")
        void references() throws Exception {
            assertEquals(new SummaryModel.Reference(LLM, 2), SummaryModel.parse("eddi://ai.labs.llm/llmstore/llms/" + LLM + "?version=2"));
            assertEquals(new SummaryModel.Reference(LLM, null), SummaryModel.parse(LLM));
            assertThrows(SummaryModel.Unusable.class, () -> SummaryModel.parse("eddi://ai.labs.rag/ragstore/rags/" + LLM));
            assertThrows(SummaryModel.Unusable.class, () -> SummaryModel.parse("gpt-4o"));
            // PostgreSQL deployments mint UUID ids
            String uuid = "3f2b8c1e-9a4d-4e7f-b6c5-1d2e3f4a5b6c";
            assertEquals(new SummaryModel.Reference(uuid, null), SummaryModel.parse(uuid));
            assertEquals(new SummaryModel.Reference(uuid, 3), SummaryModel.parse("eddi://ai.labs.llm/llmstore/llms/" + uuid + "?version=3"));
            SummaryModel pinned = new SummaryModel(uuid + "@3", "openai", "gpt-4o-mini", Map.of());
            assertEquals(new SummaryModel.Reference(uuid, 3), SummaryModel.parse(pinned.pinnedReference()));
            assertThrows(SummaryModel.Unusable.class, () -> SummaryModel.parse(" "));
        }

        @Test
        @DisplayName("a configuration that does not exist is unusable, naming it")
        void missing() {
            SummaryRequest other = new SummaryRequest(SummaryRequest.VERSION, "65f0aa11bb22cc33dd44ee99", "agent-1", "OUTLINE", 10, 12_000, 500, 60,
                    300, 12, 4, 4, 5.0, null, List.of());
            SummaryModel.Unusable unusable = assertThrows(SummaryModel.Unusable.class, () -> service.model(other));
            assertTrue(unusable.getMessage().contains("does not exist"));
        }

        @Test
        @DisplayName("a configuration the agent may not use now is answered like a missing one, whatever was saved")
        void withdrawnShare() throws Exception {
            service.referenceAccess = mock(ConfigurationReferenceAccess.class);
            when(service.referenceAccess.agentMayUse("agent-1", LLM)).thenReturn(true, false);

            assertEquals("anthropic", service.model(request(null)).provider());
            SummaryModel.Unusable refused = assertThrows(SummaryModel.Unusable.class, () -> service.model(request(null)));
            assertTrue(refused.getMessage().contains("does not exist, or this agent may not use it"), refused.getMessage());
        }
    }

    @Nested
    @DisplayName("cache and assembly")
    class Cache {

        @Test
        @DisplayName("the key is the service producer's, never a member's, and depends on the focus and on a reduce's inputs")
        void keys() throws Exception {
            SummaryRequest request = request(null);
            SummaryModel model = service.model(request);
            Plan plan = DocumentSummaryService.plan(manifest(ROOT_A, 3), request);
            Node root = plan.root();

            SummaryCacheKey key = DocumentSummaryService.key(request, model, plan, root);

            assertEquals("service:" + LLM + "@7", key.producer());
            assertEquals("anthropic/claude-haiku:latest", key.model());
            assertEquals("1-3", key.pages());
            assertNotEquals(key, DocumentSummaryService.key(request("costs"), model, plan, root));
            assertNotEquals(key.instructionHash(), DocumentSummaryService.key(request, model, plan, plan.leaves().getFirst()).instructionHash());
        }

        @Test
        @DisplayName("with the root cached the summary is complete; otherwise the cached parts come in page order with their coverage")
        void assembly() throws Exception {
            SummaryRequest request = request(null);
            SummaryModel model = service.model(request);
            Plan plan = DocumentSummaryService.plan(manifest(ROOT_A, 4), request);
            List<Node> leaves = plan.leaves();
            DocumentSummaryService.store(store, ROOT_A, CONV_A, DocumentSummaryService.key(request, model, plan, leaves.get(0)), "one");
            DocumentSummaryService.store(store, ROOT_A, CONV_A, DocumentSummaryService.key(request, model, plan, leaves.get(1)), "two");
            DocumentSummaryService.store(store, ROOT_A, CONV_A, DocumentSummaryService.key(request, model, plan, leaves.get(3)), "four");

            Assembled partial = DocumentSummaryService.assemble(store, ROOT_A, CONV_A, request, model, plan);

            assertFalse(partial.complete());
            assertEquals(List.of("1-2", "4-4"), partial.covered());
            assertEquals(List.of("3-3"), partial.missing());
            assertEquals("Pages 1-1:\none\n\nPages 2-2:\ntwo\n\nPages 4-4:\nfour", partial.text());

            DocumentSummaryService.store(store, ROOT_A, CONV_A, DocumentSummaryService.key(request, model, plan, plan.root()), "all");
            Assembled complete = DocumentSummaryService.assemble(store, ROOT_A, CONV_A, request, model, plan);
            assertTrue(complete.complete());
            assertEquals("all", complete.text());
        }

        @Test
        @DisplayName("owner A's summary is never served to B: not through B's own copy of the bytes, not through A's root")
        void ownersShareNothing() throws Exception {
            SummaryRequest request = request(null);
            SummaryModel model = service.model(request);
            Plan plan = DocumentSummaryService.plan(manifest(ROOT_A, 1), request);
            SummaryCacheKey key = DocumentSummaryService.key(request, model, plan, plan.root());
            DocumentSummaryService.store(store, ROOT_A, CONV_A, key, "A's summary");

            assertEquals(Optional.of("A's summary"), DocumentSummaryService.cached(store, ROOT_A, CONV_A, key));
            assertEquals(Optional.empty(), DocumentSummaryService.cached(store, ROOT_B, CONV_B, key), "B's root holds nothing");
            assertEquals(Optional.empty(), DocumentSummaryService.cached(store, ROOT_A, CONV_B, key), "B may not read A's root");
            Assembled forB = DocumentSummaryService.assemble(store, ROOT_A, CONV_B, request, model, plan);
            assertFalse(forB.any());
        }
    }

    @Test
    @DisplayName("before the structure exists the estimate is rough: pages times tokens-per-page, in the fewest units the split allows")
    void roughEstimate() throws Exception {
        SummaryRequest request = request(null);
        var estimate = service.roughEstimate(1000, request, service.model(request));

        assertTrue(estimate.rough());
        // 1,000 pages x 500 tokens = 500,000 tokens in units of at most 12,000: 42
        // leaves, 4 + 1 reduces
        assertEquals(47, estimate.calls());
        assertFalse(estimate.priced(), "no catalog entry: no invented price");
        assertEquals(0.0, estimate.usd());
    }

    @Nested
    @DisplayName("cache entries, the daily limit and variables")
    class Review {

        @Test
        @DisplayName("the root summary of selected units is not the summary of the whole document")
        void subsetIsNotTheWhole() throws Exception {
            SummaryRequest whole = new SummaryRequest(SummaryRequest.VERSION, LLM, "agent-1", "OUTLINE", 10, 12_000, 500, 60, 300, 2, 4, 4, 5.0,
                    null, List.of());
            SummaryRequest subset = whole.withFocus(null, List.of("u1", "u4", "u5", "u8"));
            SummaryModel model = service.model(whole);
            var part = DocumentSummaryService.plan(manifest(ROOT_A, 8), subset);
            var full = DocumentSummaryService.plan(manifest(ROOT_A, 8), whole);
            DocumentSummaryService.store(store, ROOT_A, CONV_A, DocumentSummaryService.key(subset, model, part, part.root()), "Four pages.");

            var assembled = DocumentSummaryService.assemble(store, ROOT_A, CONV_A, whole, model, full);

            assertFalse(assembled.complete(), assembled.text());
        }

        @Test
        @DisplayName("two keys with the same summary text are both found")
        void identicalTexts() throws Exception {
            SummaryRequest request = request(null);
            SummaryModel model = service.model(request);
            var plan = DocumentSummaryService.plan(manifest(ROOT_A, 2), request);
            var first = DocumentSummaryService.key(request, model, plan, plan.leaves().get(0));
            var second = DocumentSummaryService.key(request, model, plan, plan.leaves().get(1));

            DocumentSummaryService.store(store, ROOT_A, CONV_A, first, "(no text)");
            DocumentSummaryService.store(store, ROOT_A, CONV_A, second, "(no text)");

            assertEquals(Optional.of("(no text)"), DocumentSummaryService.cached(store, ROOT_A, CONV_A, first));
            assertEquals(Optional.of("(no text)"), DocumentSummaryService.cached(store, ROOT_A, CONV_A, second));
        }

        private long counted() {
            var days = spend.findBySubject(SubjectKind.DOCUMENT, ROOT_A, 1);
            return days.isEmpty() ? 0 : days.getFirst().calls();
        }

        @Test
        @DisplayName("a request made while another is being queued cannot take the same last slot")
        void concurrentRequestsCannotShareASlot() {
            when(jobs.statusOfRoot(ROOT_A)).thenReturn(List.of());
            long today = LocalDate.ofInstant(NOW, ZoneOffset.UTC).toEpochDay();
            spend.add(SubjectKind.DOCUMENT, ROOT_A, today, 0, today - 1);
            spend.add(SubjectKind.DOCUMENT, ROOT_A, today, 0, today - 1);
            AtomicReference<Requested> second = new AtomicReference<>();
            AtomicInteger queued = new AtomicInteger();
            when(jobs.request(any())).thenAnswer(call -> {
                if (queued.incrementAndGet() == 1) {
                    second.set(service.request(ROOT_A, CONV_A, "user-1", request("costs")));
                }
                return new DocumentJobService.RequestResult(job(State.QUEUED, service.configHash(request(null))), null, null);
            });

            assertNotNull(service.request(ROOT_A, CONV_A, "user-1", request(null)).job());

            assertNull(second.get().job());
            assertEquals(1, queued.get());
            assertEquals(3, counted());
        }

        @Test
        @DisplayName("an active job is answered as it was read: the job service cannot re-open it without a slot")
        void activeJobIsNotRequestedAgain() {
            DocumentJob running = job(State.RUNNING, service.configHash(request(null)));
            when(jobs.statusOfRoot(ROOT_A)).thenReturn(List.of(running));

            Requested requested = service.request(ROOT_A, CONV_A, "user-1", request(null));

            assertEquals(running, requested.job());
            verify(jobs, never()).request(any());
            assertEquals(0, counted());
        }

        @Test
        @DisplayName("a summary that cannot be counted is not queued")
        void uncountedIsRefused() {
            when(jobs.statusOfRoot(ROOT_A)).thenReturn(List.of());
            IDocumentSpendStore broken = mock(IDocumentSpendStore.class);
            when(broken.add(any(), anyString(), anyLong(), anyDouble(), anyLong())).thenThrow(new IllegalStateException("down"));
            DocumentSummaryService uncounted = service(() -> broken, null);

            Requested refused = uncounted.request(ROOT_A, CONV_A, "user-1", request(null));

            assertNull(refused.job());
            verify(jobs, never()).request(any());
        }

        @Test
        @DisplayName("a request the job service refuses gives its slot back")
        void refusedRequestIsNotCounted() {
            when(jobs.statusOfRoot(ROOT_A)).thenReturn(List.of());
            when(jobs.request(any())).thenReturn(
                    new DocumentJobService.RequestResult(null, DocumentJobService.Refusal.QUEUED_DEPLOYMENT, "the queue is full."));

            assertNull(service.request(ROOT_A, CONV_A, "user-1", request(null)).job());

            assertEquals(0, counted());
        }

        @Test
        @DisplayName("a type and model name written as variables are resolved; the cache key keeps them as written")
        void variableModel() throws Exception {
            GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
            when(variables.resolveValue("${vars:t}")).thenReturn("openai");
            when(variables.resolveValue("${vars:m}")).thenReturn("gpt-4o-mini");

            SummaryModel model = service(() -> spend, variables).model(request(null));

            assertEquals("openai", model.provider());
            assertEquals("openai/gpt-4o-mini", model.pricingModel());
            assertEquals("${vars:t}/${vars:m}", model.cacheModel());
        }

        @Test
        @DisplayName("a type that reaches a restricted provider only through a variable is refused")
        void restrictedThroughVariable() {
            GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
            when(variables.resolveValue("${vars:t}")).thenReturn("bedrock");

            assertThrows(SummaryModel.Unusable.class, () -> service(() -> spend, variables).model(request(null)));
        }

        private DocumentSummaryService service(Supplier<IDocumentSpendStore> counts, GlobalVariableResolver variables) {
            LlmConfiguration.Task task = new LlmConfiguration.Task();
            task.setType(variables == null ? "anthropic" : "${vars:t}");
            task.setParameters(Map.of("modelName", variables == null ? "claude-haiku:latest" : "${vars:m}"));
            LlmConfiguration config = new LlmConfiguration(List.of(task));
            return new DocumentSummaryService(() -> store, () -> jobs, counts, new DocumentProcessing(() -> null, () -> store, () -> 50),
                    reference -> new SummaryModel.Found(config, 7), DocumentSettings.none(), null, Clock.fixed(NOW, ZoneOffset.UTC), variables);
        }
    }
}
