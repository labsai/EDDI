/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.crawl.FakeSite;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.HtmlDocumentExtractor;
import ai.labs.eddi.modules.ingestion.files.InMemoryIngestedFileStore;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.secrets.SecretResolver;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.model.output.Response;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code settings.visibleTextOnly}: on by default for an upload, off by default
 * for a crawl (a page hides accordions that script reveals), and settable
 * either way.
 */
@DisplayName("visibleTextOnly on an ingestion source")
class VisibleTextOnlySettingTest {

    private static final String SITE = "https://example.com";
    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String PAGE = "<html><head><title>Docs</title></head><body><main>"
            + "<p>Visible words about returns.</p><p style=\"display:none\">HIDDEN-ACCORDION-TEXT</p></main></body></html>";

    private InMemoryIngestionStateStore stateStore;
    private InMemoryIngestedFileStore fileStore;
    private RecordingEmbeddingStore embeddingStore;
    private IngestionPipeline pipeline;

    @BeforeEach
    void setUp() {
        stateStore = new InMemoryIngestionStateStore();
        fileStore = new InMemoryIngestedFileStore();
        embeddingStore = new RecordingEmbeddingStore();
        EmbeddingStoreFactory storeFactory = mock(EmbeddingStoreFactory.class);
        EmbeddingModelFactory modelFactory = mock(EmbeddingModelFactory.class);
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);
        when(model.embedAll(any())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f, 0.2f})).toList());
        });
        pipeline = new IngestionPipeline(new WebCrawler(new FakeSite().page(SITE + "/", PAGE)), new HtmlToMarkdownConverter(), stateStore,
                fileStore, new DocumentExtractors(List.of(new HtmlDocumentExtractor(new HtmlToMarkdownConverter()))), modelFactory,
                storeFactory, new SimpleMeterRegistry());
    }

    private static RagConfiguration knowledgeBase() {
        RagConfiguration config = new RagConfiguration();
        config.setName("product-docs");
        config.setChunkSize(400);
        config.setChunkOverlap(0);
        return config;
    }

    private static IngestionSource webSource() {
        var web = new IngestionSource.WebSource();
        web.setStartUrl(SITE + "/");
        web.setRespectRobots(false);
        web.setRequestDelayMs(0);
        var source = new IngestionSource();
        source.setId("src-web");
        source.setName("docs-crawl");
        source.setWeb(web);
        return source;
    }

    private static IngestionSource uploadSource() {
        var source = new IngestionSource();
        source.setId("src-files");
        source.setName("handbooks");
        source.setType(IngestionSource.TYPE_UPLOAD);
        return source;
    }

    private String storedText() {
        return String.join("\n", embeddingStore.segments().stream().map(TextSegment::text).toList());
    }

    @Test
    @DisplayName("the default is per type: on for an upload, off for a crawl, and an explicit value wins")
    void defaults() {
        var settings = new IngestionSource.IngestionSettings();
        assertNull(settings.getVisibleTextOnly());
        assertTrue(settings.visibleTextOnlyOrDefault(true));
        assertFalse(settings.visibleTextOnlyOrDefault(false));

        settings.setVisibleTextOnly(false);
        assertFalse(settings.visibleTextOnlyOrDefault(true));
        settings.setVisibleTextOnly(true);
        assertTrue(settings.visibleTextOnlyOrDefault(false));
    }

    @Test
    @DisplayName("a crawled page keeps what it hides until script reveals it, by default")
    void crawlKeepsHiddenElementsByDefault() {
        pipeline.run(KB_ID, knowledgeBase(), webSource(), Mode.INGEST);

        assertTrue(storedText().contains("Visible words about returns."), storedText());
        assertTrue(storedText().contains("HIDDEN-ACCORDION-TEXT"), storedText());
    }

    @Test
    @DisplayName("a crawl with visibleTextOnly drops the elements the markup hides")
    void crawlCanDropHiddenElements() {
        var source = webSource();
        var settings = new IngestionSource.IngestionSettings();
        settings.setVisibleTextOnly(true);
        source.setSettings(settings);

        pipeline.run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        assertTrue(storedText().contains("Visible words about returns."), storedText());
        assertFalse(storedText().contains("HIDDEN-ACCORDION-TEXT"), storedText());
    }

    @Test
    @DisplayName("an uploaded HTML file drops what it hides by default, and keeps it when asked")
    void uploadDropsHiddenElementsByDefault() {
        fileStore.store(KB_ID + ":src-files", "page.html", "text/html", PAGE.getBytes(StandardCharsets.UTF_8));
        pipeline.run(KB_ID, knowledgeBase(), uploadSource(), Mode.INGEST);

        assertTrue(storedText().contains("Visible words about returns."), storedText());
        assertFalse(storedText().contains("HIDDEN-ACCORDION-TEXT"), storedText());
    }

    @Test
    @DisplayName("an upload with visibleTextOnly off keeps hidden elements")
    void uploadCanKeepHiddenElements() {
        fileStore.store(KB_ID + ":src-files", "page.html", "text/html", PAGE.getBytes(StandardCharsets.UTF_8));
        var source = uploadSource();
        var settings = new IngestionSource.IngestionSettings();
        settings.setVisibleTextOnly(false);
        source.setSettings(settings);

        pipeline.run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        assertTrue(storedText().contains("HIDDEN-ACCORDION-TEXT"), storedText());
    }

    @Test
    @DisplayName("a page whose every word is hidden loses its earlier chunks when visibleTextOnly turns on, not runs later")
    void aPageThatBecomesBlankLosesItsChunks() {
        String hiddenOnly = "<html><body><main><p style=\"display:none\">HIDDEN-ONLY-TEXT</p></main></body></html>";
        IngestionPipeline hiddenPipeline = pipelineServing(hiddenOnly);
        hiddenPipeline.run(KB_ID, knowledgeBase(), webSource(), Mode.INGEST);
        assertTrue(storedText().contains("HIDDEN-ONLY-TEXT"), "crawled with the default, the hidden text was indexed");

        var source = webSource();
        var settings = new IngestionSource.IngestionSettings();
        settings.setVisibleTextOnly(true);
        source.setSettings(settings);
        var withdrawn = hiddenPipeline.run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        assertFalse(storedText().contains("HIDDEN-ONLY-TEXT"), storedText());
        assertEquals(1, withdrawn.documentsTombstoned(), "the run reports the document it tombstoned");
    }

    private static IngestionSource visibleOnlyWebSource() {
        var source = webSource();
        var settings = new IngestionSource.IngestionSettings();
        settings.setVisibleTextOnly(true);
        source.setSettings(settings);
        return source;
    }

    private IIngestionStateStore.DocumentState pageState(IngestionSource source) {
        return stateStore.lookup(IngestionPipeline.stateKey(KB_ID, source), SITE).orElseThrow();
    }

    private static final String VISIBLE = "<html><body><main><p>Visible words about returns.</p></main></body></html>";
    private static final String ALL_HIDDEN = "<html><body><main><p style=\"display:none\">Visible words about returns.</p>"
            + "</main></body></html>";

    @Test
    @DisplayName("a withdrawal whose tombstone write fails does not leave the old hash trusted: the text coming back is embedded again")
    void aFailedTombstoneWriteDoesNotHideReturningText() {
        AtomicBoolean failTombstone = new AtomicBoolean();
        stateStore = new InMemoryIngestionStateStore() {
            @Override
            public synchronized void markTombstoned(String sourceId, String runId, List<String> documentIds) {
                if (failTombstone.getAndSet(false)) {
                    throw new IllegalStateException("state store is unwell");
                }
                super.markTombstoned(sourceId, runId, documentIds);
            }
        };
        var source = visibleOnlyWebSource();
        pipelineServing(VISIBLE).run(KB_ID, knowledgeBase(), source, Mode.INGEST);
        assertTrue(storedText().contains("Visible words about returns."), storedText());

        failTombstone.set(true);
        pipelineServing(ALL_HIDDEN).run(KB_ID, knowledgeBase(), source, Mode.INGEST);
        assertFalse(storedText().contains("Visible words about returns."), "the chunks were removed");
        assertFalse(pageState(source).tombstoned(),
                "the tombstone write failed");

        var back = pipelineServing(VISIBLE).run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        assertEquals(1, back.documentsIngested(), "the same text is not 'unchanged': its chunks are gone");
        assertTrue(storedText().contains("Visible words about returns."), storedText());
    }

    @Test
    @DisplayName("a page cut at the size cap before any visible text keeps its chunks: the text may lie past the cut")
    void aCappedPrefixThatConvertsToNothingIsNotWithdrawn() {
        var source = visibleOnlyWebSource();
        pipelineServing(VISIBLE).run(KB_ID, knowledgeBase(), source, Mode.INGEST);
        assertTrue(storedText().contains("Visible words about returns."), storedText());

        // Hidden markup first, the visible text only past the cap.
        String hiddenPrefix = "<html><body><main><p style=\"display:none\">" + "x".repeat(4096) + "</p>"
                + "<p>Visible words about returns.</p></main></body></html>";
        source.getSettings().setMaxBytesPerPage(1024L);
        var capped = pipelineServing(hiddenPrefix).run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        assertTrue(storedText().contains("Visible words about returns."), "a cut page is no evidence the page is all hidden");
        assertEquals(0, capped.documentsTombstoned());
        assertFalse(pageState(source).tombstoned());
    }

    @Test
    @DisplayName("a withdrawal whose removal fails is tried again on the next run")
    void aFailedRemovalIsRetried() {
        var source = visibleOnlyWebSource();
        pipelineServing(VISIBLE).run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        embeddingStore.withFailingRemoval();
        pipelineServing(ALL_HIDDEN).run(KB_ID, knowledgeBase(), source, Mode.INGEST);
        assertTrue(storedText().contains("Visible words about returns."), "the removal failed, so the chunks stay");

        embeddingStore.withWorkingRemoval();
        var retried = pipelineServing(ALL_HIDDEN).run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        assertFalse(storedText().contains("Visible words about returns."), storedText());
        assertEquals(1, retried.documentsTombstoned());
    }

    @Test
    @DisplayName("on a store that cannot delete, a withdrawal leaves the row describing the chunks that stay")
    void anUnsupportedRemovalKeepsTheHash() {
        embeddingStore.withoutRemovalSupport();
        var source = visibleOnlyWebSource();
        pipelineServing(VISIBLE).run(KB_ID, knowledgeBase(), source, Mode.INGEST);
        String hash = pageState(source).contentHash();

        var blanked = pipelineServing(ALL_HIDDEN).run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        assertTrue(blanked.replaceUnsupported());
        assertEquals(hash, pageState(source).contentHash(),
                "cleared, the same text coming back would be embedded beside the chunks still there");
    }

    @Test
    @DisplayName("without visibleTextOnly, a page that comes back empty once keeps its chunks until reconciliation")
    void withoutTheSettingAnEmptyPageKeepsItsChunks() {
        pipelineServing("<html><body><main><p>Visible words about returns.</p></main></body></html>")
                .run(KB_ID, knowledgeBase(), webSource(), Mode.INGEST);
        assertTrue(storedText().contains("Visible words about returns."), storedText());

        // An error page, a page whose content script draws: it converts to nothing.
        pipelineServing("<html><body><main></main></body></html>").run(KB_ID, knowledgeBase(), webSource(), Mode.INGEST);

        assertTrue(storedText().contains("Visible words about returns."), storedText());
    }

    /** The store factory of the pipeline {@link #pipelineServing} built last. */
    private EmbeddingStoreFactory servingStoreFactory;

    @Test
    @DisplayName("a withdrawal whose removal the vault grant refuses fails the run and is tried again on the next (#1179)")
    void aRefusedRemovalFailsTheRun() {
        var source = visibleOnlyWebSource();
        pipelineServing(VISIBLE).run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        IngestionPipeline blank = pipelineServing(ALL_HIDDEN);
        // The store was acquired at the start of the run; the removal is its first use
        // after that, and the re-check there refuses.
        doThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"))
                .when(servingStoreFactory).requireGranted(any(RagConfiguration.class), any(Map.class), any());
        var refused = blank.run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        assertEquals(IngestionPipeline.IngestionReport.Outcome.FAILED, refused.outcome(),
                "the old text is still retrievable, so the run is not complete");
        assertTrue(String.valueOf(refused.message()).contains("is not resolved for"), refused.message());
        assertEquals(1, refused.documentsFailed());
        assertEquals(0, refused.documentsTombstoned());
        assertTrue(storedText().contains("Visible words about returns."), "not removed without the grant");
        assertFalse(pageState(source).tombstoned());

        var retried = pipelineServing(ALL_HIDDEN).run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        assertFalse(storedText().contains("Visible words about returns."), storedText());
        assertEquals(1, retried.documentsTombstoned());
    }

    private IngestionPipeline pipelineServing(String html) {
        EmbeddingStoreFactory storeFactory = mock(EmbeddingStoreFactory.class);
        servingStoreFactory = storeFactory;
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        EmbeddingModelFactory modelFactory = mock(EmbeddingModelFactory.class);
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);
        when(model.embedAll(any())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f, 0.2f})).toList());
        });
        return new IngestionPipeline(new WebCrawler(new FakeSite().page(SITE + "/", html)), new HtmlToMarkdownConverter(), stateStore,
                fileStore, new DocumentExtractors(List.of(new HtmlDocumentExtractor(new HtmlToMarkdownConverter()))), modelFactory,
                storeFactory, new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("turning visibleTextOnly on re-extracts an unchanged page: its hidden text does not stay retrievable")
    void changingThePolicyReExtractsUnchangedContent() {
        var first = pipeline.run(KB_ID, knowledgeBase(), webSource(), Mode.INGEST);
        assertEquals(1, first.documentsIngested());
        // Same policy, same page: skipped.
        assertEquals(1, pipeline.run(KB_ID, knowledgeBase(), webSource(), Mode.INGEST).documentsUnchanged());

        var source = webSource();
        var settings = new IngestionSource.IngestionSettings();
        settings.setVisibleTextOnly(true);
        source.setSettings(settings);
        var afterChange = pipeline.run(KB_ID, knowledgeBase(), source, Mode.INGEST);

        assertEquals(1, afterChange.documentsIngested(), "the page is extracted again under the new policy");
        assertEquals(0, afterChange.documentsUnchanged());
        // And once recorded, the next run trusts the hashes again.
        assertEquals(1, pipeline.run(KB_ID, knowledgeBase(), source, Mode.INGEST).documentsUnchanged());
    }

    @Test
    @DisplayName("an upload indexed before its default was on (no policy recorded) is re-extracted once; a crawl is not")
    void sourcesWithoutARecordedPolicyCountAsTheOldBehaviour() {
        fileStore.store(KB_ID + ":src-files", "page.html", "text/html", PAGE.getBytes(StandardCharsets.UTF_8));
        pipeline.run(KB_ID, knowledgeBase(), uploadSource(), Mode.INGEST);
        pipeline.run(KB_ID, knowledgeBase(), webSource(), Mode.INGEST);
        // As if both had been indexed before the policy was recorded.
        forgetPolicy(uploadSource());
        forgetPolicy(webSource());

        assertEquals(1, pipeline.run(KB_ID, knowledgeBase(), uploadSource(), Mode.INGEST).documentsIngested());
        assertEquals(1, pipeline.run(KB_ID, knowledgeBase(), webSource(), Mode.INGEST).documentsUnchanged());
    }

    private void forgetPolicy(IngestionSource source) {
        stateStore.forgetStoreFingerprint(IngestionPipeline.extractionPolicyKey(IngestionPipeline.stateKey(KB_ID, source)));
    }
}
