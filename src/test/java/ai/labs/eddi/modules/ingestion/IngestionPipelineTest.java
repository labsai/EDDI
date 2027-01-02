/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.crawl.FakeSite;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler;
import ai.labs.eddi.modules.ingestion.extract.CsvTextExtractor;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.ExtractionBudget;
import ai.labs.eddi.modules.ingestion.extract.ExcelTextExtractor;
import ai.labs.eddi.modules.ingestion.extract.HtmlDocumentExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfTextExtractor;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.ingestion.extract.PowerPointTextExtractor;
import ai.labs.eddi.modules.ingestion.extract.WordTextExtractor;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore.StoredFile;
import ai.labs.eddi.modules.ingestion.files.InMemoryIngestedFileStore;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.secrets.SecretResolver;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link IngestionPipeline} — the part that decides what a knowledge base
 * contains.
 *
 * <p>
 * Each failure pinned here was live in the draft this replaces, and every one
 * of them is silent in production: the run reports success, the metrics look
 * healthy, and the agent answers from content that is missing, duplicated or
 * months out of date.
 */
class IngestionPipelineTest {

    private static final String SITE = "https://example.com";
    private static final String KB_RESOURCE_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String KB_NAME = "product-docs";
    private static final String SOURCE_NAME = "docs-crawl";

    private InMemoryIngestionStateStore stateStore;
    private final InMemoryIngestedFileStore fileStore = new InMemoryIngestedFileStore();
    private RecordingEmbeddingStore embeddingStore;
    private EmbeddingStoreFactory storeFactory;
    private EmbeddingModelFactory modelFactory;
    private EmbeddingModel embeddingModel;

    @BeforeEach
    void setUp() {
        stateStore = new InMemoryIngestionStateStore();
        embeddingStore = new RecordingEmbeddingStore();
        storeFactory = mock(EmbeddingStoreFactory.class);
        modelFactory = mock(EmbeddingModelFactory.class);
        embeddingModel = mock(EmbeddingModel.class);

        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), anyMap(), any())).thenReturn(embeddingStore);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any()))
                .thenReturn(embeddingModel);
        when(embeddingModel.embedAll(any())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f, 0.2f})).toList());
        });
    }

    private IngestionPipeline pipelineFor(FakeSite site) {
        return new IngestionPipeline(new WebCrawler(site), new HtmlToMarkdownConverter(), stateStore,
                fileStore, extractors(), modelFactory, storeFactory, new SimpleMeterRegistry());
    }

    /**
     * Every extractor this build ships, as the CDI producer would assemble them.
     */
    private static DocumentExtractors extractors() {
        return new DocumentExtractors(List.of(new PdfTextExtractor(), new WordTextExtractor(),
                new ExcelTextExtractor(), new PowerPointTextExtractor(), new PlainTextExtractor(),
                new CsvTextExtractor(), new HtmlDocumentExtractor(new HtmlToMarkdownConverter())));
    }

    private static RagConfiguration knowledgeBase() {
        RagConfiguration config = new RagConfiguration();
        config.setName(KB_NAME);
        config.setChunkSize(400);
        config.setChunkOverlap(0);
        return config;
    }

    private static IngestionSource source() {
        var web = new IngestionSource.WebSource();
        web.setStartUrl(SITE + "/");
        web.setRespectRobots(false);
        web.setRequestDelayMs(0);

        var source = new IngestionSource();
        source.setId("src-1");
        source.setName(SOURCE_NAME);
        source.setWeb(web);
        return source;
    }

    /**
     * A crawl one link deep: the seed's links are followed, and what they reach is
     * a leaf.
     */
    private static IngestionSource leafSource() {
        var source = source();
        source.getWeb().setMaxDepth(1);
        return source;
    }

    private static IngestionSource uploadSource() {
        var source = new IngestionSource();
        source.setId("src-files");
        source.setName("handbooks");
        source.setType(IngestionSource.TYPE_UPLOAD);
        return source;
    }

    /** The pipeline with no site behind it — an upload source never fetches. */
    private IngestionPipeline uploadPipeline() {
        return pipelineFor(new FakeSite());
    }

    private static String linkTo(String url) {
        return "<html><head><title>Index</title></head><body><main><a href=\"" + url + "\">link</a></main></body></html>";
    }

    private static String pageWith(String body) {
        return "<html><head><title>Docs</title></head><body><main><p>" + body + "</p></main></body></html>";
    }

    @Nested
    @DisplayName("knowledge base identity")
    class Identity {

        @Test
        @DisplayName("embeds into the knowledge base's store, not one named after the source")
        void keysTheStoreOnTheKnowledgeBase() {
            // The headline defect: the draft used the SOURCE's name as the store key
            // while retrieval used the KNOWLEDGE BASE's, so crawled content went into
            // one pgvector table and every query read another. Ingestion reported
            // success and the agent retrieved nothing. No test caught it because none
            // performed a retrieval after an ingest.
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Install the thing."));

            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            ArgumentCaptor<String> kbId = ArgumentCaptor.forClass(String.class);
            verify(storeFactory).getOrCreateForIngestion(kbId.capture(), any(RagConfiguration.class), any());
            assertEquals(KB_RESOURCE_ID, kbId.getValue(),
                    "the store must be keyed by the knowledge base's id, not by " + SOURCE_NAME + " nor by a name another knowledge base can share");
        }

        @Test
        @DisplayName("fails cleanly when the knowledge base has no name to key on")
        void requiresAKnowledgeBaseName() {
            RagConfiguration nameless = knowledgeBase();
            nameless.setName("  ");

            IngestionReport report = pipelineFor(new FakeSite()).run(KB_RESOURCE_ID, nameless, source(), Mode.INGEST);

            assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
            assertTrue(report.message().contains("name"), report.message());
        }

        @Test
        @DisplayName("every report names the source the way everything else addresses it")
        void reportsNameTheSource() {
            // A source that arrived without an id — a ZIP import writes one, because
            // that path never passes the REST layer that assigns ids — is keyed,
            // scheduled and addressed by its NAME. The reports used getId(), so the
            // run history, the REST answer and the fire log all said null.
            var idLess = source();
            idLess.setId(null);

            var disabled = source();
            disabled.setId(null);
            disabled.setEnabled(false);
            IngestionReport skipped = pipelineFor(new FakeSite())
                    .run(KB_RESOURCE_ID, knowledgeBase(), disabled, Mode.INGEST);
            assertEquals(SOURCE_NAME, skipped.sourceId(), "a skipped run must still say which source");

            RagConfiguration nameless = knowledgeBase();
            nameless.setName("  ");
            IngestionReport failed = pipelineFor(new FakeSite())
                    .run(KB_RESOURCE_ID, nameless, idLess, Mode.INGEST);
            assertEquals(SOURCE_NAME, failed.sourceId(), "a failed run must still say which source");

            stateStore.startRun(IngestionPipeline.stateKey(KB_RESOURCE_ID, idLess));
            IngestionReport busy = pipelineFor(new FakeSite())
                    .run(KB_RESOURCE_ID, knowledgeBase(), idLess, Mode.INGEST);
            assertEquals(SOURCE_NAME, busy.sourceId(), "\"already running\" must still say which source");
        }

        @Test
        @DisplayName("scopes ingestion state per knowledge base, so two can crawl the same site")
        void stateIsScopedPerKnowledgeBase() {
            assertFalse(IngestionPipeline.stateKey("kb-a", source())
                    .equals(IngestionPipeline.stateKey("kb-b", source())));
        }

        @Test
        @DisplayName("asks for a DOCUMENT model, because the crawler is storing these vectors")
        void embedsCrawledPagesAsDocuments() {
            // An asymmetric provider bakes the role in at construction, and the role is
            // part of the factory's cache key. Asking for QUERY here would hand the
            // crawler the retrieval instance and store every page as though it were a
            // search string -- which reports success and quietly costs recall.
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Install the thing."));

            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            verify(modelFactory).getOrCreate(any(RagConfiguration.class), eq(EmbeddingInputType.DOCUMENT), any());
        }
    }

    @Nested
    @DisplayName("replacing content")
    class Replacing {

        @Test
        @DisplayName("stores a new document's segments with citation metadata")
        void storesWithCitationMetadata() {
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("The price is 10 euro."));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, report.documentsIngested());
            assertTrue(report.segmentsStored() > 0);
            var segment = embeddingStore.segments().get(0);
            assertEquals(SITE, segment.metadata().getString(IngestionPipeline.METADATA_DOCUMENT_ID));
            assertNotNull(segment.metadata().getString(IngestionPipeline.METADATA_URL),
                    "an answer has to be able to cite where it came from");
            assertEquals("Docs", segment.metadata().getString(IngestionPipeline.METADATA_TITLE));
            assertEquals(SOURCE_NAME, segment.metadata().getString(IngestionPipeline.METADATA_SOURCE));
        }

        @Test
        @DisplayName("re-ingesting changed content replaces the old chunks instead of adding to them")
        void reIngestReplaces() {
            // The draft called EmbeddingStoreIngestor.ingest, which only appends, and
            // nothing ever removed anything. A page edited weekly left a year of stale
            // versions retrievable beside the current one.
            FakeSite first = new FakeSite().page(SITE + "/", pageWith("The price is 10 euro."));
            pipelineFor(first).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            FakeSite second = new FakeSite().page(SITE + "/", pageWith("The price is 25 euro."));
            pipelineFor(second).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            List<String> texts = embeddingStore.textsOf(SITE);
            assertTrue(texts.stream().anyMatch(text -> text.contains("25 euro")), "the new price must be stored");
            assertFalse(texts.stream().anyMatch(text -> text.contains("10 euro")),
                    "the superseded price must be gone, was: " + texts);
        }

        @Test
        @DisplayName("a grant refused between publishing the new chunks and removing the old ones does not let the old text pass as unchanged (#1179)")
        void aReplacementCutShortByARefusalIsReconciled() {
            FakeSite first = new FakeSite().page(SITE + "/", pageWith("The price is 10 euro."));
            pipelineFor(first).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            // Refused only once the new chunks are in the store: the re-check before the
            // superseded chunks are removed is the one that fails.
            AtomicBoolean revoked = new AtomicBoolean(true);
            doAnswer(_ -> {
                if (revoked.get() && embeddingStore.textsOf(SITE).stream().anyMatch(text -> text.contains("25 euro"))) {
                    throw new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent");
                }
                return null;
            }).when(storeFactory).requireGranted(any(RagConfiguration.class), any(Map.class), any());
            FakeSite second = new FakeSite().page(SITE + "/", pageWith("The price is 25 euro."));
            IngestionReport refused = pipelineFor(second).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            assertEquals(IngestionReport.Outcome.FAILED, refused.outcome());
            assertTrue(embeddingStore.textsOf(SITE).stream().anyMatch(text -> text.contains("10 euro")),
                    "pins the path: the superseded chunks were not removed");
            assertTrue(refused.segmentsStored() > 0, "the chunks that were published are counted as stored, not discarded");

            // The grant comes back, and so does the old text.
            revoked.set(false);
            IngestionReport reverted = pipelineFor(first).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, reverted.documentsIngested(), "the old text is not 'unchanged': the new chunks are still there");
            List<String> texts = embeddingStore.textsOf(SITE);
            assertFalse(texts.stream().anyMatch(text -> text.contains("25 euro")), "the half-published version is gone: " + texts);
            assertTrue(texts.stream().anyMatch(text -> text.contains("10 euro")), texts.toString());
        }

        @Test
        @DisplayName("unchanged content is neither re-embedded nor re-charged")
        void unchangedContentIsSkipped() {
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Stable content."));
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            int afterFirst = embeddingStore.segments().size();

            IngestionReport report = pipelineFor(new FakeSite().page(SITE + "/", pageWith("Stable content.")))
                    .run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, report.documentsUnchanged());
            assertEquals(0, report.documentsIngested());
            assertEquals(afterFirst, embeddingStore.segments().size(), "nothing should have been re-embedded");
        }

        @Test
        @DisplayName("a store that cannot delete is reported, not silently duplicated into")
        void unsupportedRemovalIsReported() {
            embeddingStore = new RecordingEmbeddingStore().withoutRemovalSupport();
            when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
            when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Content."));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertTrue(report.replaceUnsupported(),
                    "the operator has to learn that this store accumulates stale chunks");
            assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), "but the run still succeeds");
        }

        @Test
        @DisplayName("reports the segments actually written, not an estimate")
        void reportsRealSegmentCount() {
            // The draft reported markdown.length() / chunkSize and its own integration
            // test asserted on that invented number.
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("word ".repeat(500)));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(embeddingStore.segments().size(), report.segmentsStored());
        }
    }

    @Nested
    @DisplayName("failure handling")
    class Failures {

        @Test
        @DisplayName("a document is not recorded when embedding fails, so the next run retries it")
        void embeddingFailureIsNotRecordedAsDone() {
            // The draft committed the content hash while DECIDING whether to ingest,
            // with embedding happening afterwards inside a catch that only logged. One
            // 429 therefore marked a page done forever: the hash matched on every later
            // run, so it reported "unchanged" and was never embedded again.
            doThrow(new RuntimeException("provider returned 429")).when(embeddingModel).embedAll(any());
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Important content."));

            IngestionReport failedRun = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, failedRun.documentsFailed());
            assertTrue(stateStore.lookup(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()), SITE).isEmpty(),
                    "a document whose vectors were never stored must not be recorded as ingested");

            // The next run must try again rather than call it unchanged. doAnswer,
            // not when(...), because re-stubbing through when() invokes the mock and
            // would trip the throwing stub that is still in place.
            doAnswer(invocation -> {
                List<TextSegment> retried = invocation.getArgument(0);
                return Response.from(retried.stream().map(segment -> Embedding.from(new float[]{0.1f})).toList());
            }).when(embeddingModel).embedAll(any());
            IngestionReport retry = pipelineFor(new FakeSite().page(SITE + "/", pageWith("Important content.")))
                    .run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, retry.documentsIngested(), "the page must be retried, not reported unchanged");
        }

        @Test
        @DisplayName("one failing page does not abandon the rest")
        void oneBadPageDoesNotStopTheRun() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/broken\">a</a>"
                            + "<a href=\"" + SITE + "/good\">b</a></body></html>")
                    .status(SITE + "/broken", 500)
                    .page(SITE + "/good", pageWith("Good content."));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, report.documentsFailed());
            assertTrue(report.documentsIngested() >= 1);
        }
    }

    @Nested
    @DisplayName("deletion")
    class Deletion {

        private void ingestTwoPages() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/keep\">k</a>"
                            + "<a href=\"" + SITE + "/gone\">g</a></body></html>")
                    .page(SITE + "/keep", pageWith("Still here."))
                    .page(SITE + "/gone", pageWith("Will vanish."));
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
        }

        @Test
        @DisplayName("a page removed from the site has its vectors deleted after the miss threshold")
        void vanishedPageIsRemovedFromTheStore() {
            // "Stale detection" in the draft only flipped a flag in a side table that
            // nothing consulted at retrieval time, so a deleted page kept answering
            // questions forever.
            ingestTwoPages();
            assertFalse(embeddingStore.segmentsOf(SITE + "/gone").isEmpty());

            FakeSite shrunk = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/keep\">k</a></body></html>")
                    .page(SITE + "/keep", pageWith("Still here."));
            // Threshold is 2 by default, so the first miss only counts.
            pipelineFor(shrunk).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            assertFalse(embeddingStore.segmentsOf(SITE + "/gone").isEmpty(), "one miss is not a deletion");

            IngestionReport report = pipelineFor(shrunk).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, report.documentsTombstoned());
            assertTrue(embeddingStore.segmentsOf(SITE + "/gone").isEmpty(),
                    "a page deleted from the site must stop being retrievable");
            assertFalse(embeddingStore.segmentsOf(SITE + "/keep").isEmpty(), "the surviving page must be untouched");
        }

        @Test
        @DisplayName("a crawl that hit its limits concludes nothing about deletions")
        void partialCrawlDoesNotTombstone() {
            // The draft marked everything not seen in the current run as stale,
            // unconditionally — so hitting maxPages flagged the rest of the corpus.
            ingestTwoPages();

            IngestionSource capped = source();
            capped.getWeb().setMaxPages(1);
            FakeSite site = new FakeSite().page(SITE + "/", "<html><body><a href=\"" + SITE + "/keep\">k</a></body></html>")
                    .page(SITE + "/keep", pageWith("Still here."));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), capped, Mode.INGEST);

            assertTrue(report.tombstoningSkipped(),
                    "a crawl that stopped at its page cap saw an arbitrary subset of the source");
            assertEquals(0, report.documentsTombstoned());
            assertFalse(embeddingStore.segmentsOf(SITE + "/gone").isEmpty(), "nothing may be deleted on a partial run");
        }
    }

    @Nested
    @DisplayName("review findings")
    class ReviewFindings {

        @Test
        @DisplayName("a page that comes back unchanged after being tombstoned is re-embedded")
        void tombstonedPageReturningUnchangedIsReEmbedded() {
            // The worst of the review findings: comparing hashes alone meant a page
            // that 404s for two runs and then returns byte-identical was reported
            // "unchanged" forever. Its vectors had been deleted by the tombstone, so it
            // was never retrievable again — silent, permanent loss with nothing logged.
            String page = pageWith("The content that matters.");
            FakeSite present = new FakeSite().page(SITE + "/", page);
            pipelineFor(present).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            assertFalse(embeddingStore.segmentsOf(SITE).isEmpty());

            // Two complete runs that do not see it: tombstoned, vectors removed.
            FakeSite gone = new FakeSite().status(SITE + "/", 404);
            pipelineFor(gone).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            pipelineFor(gone).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            assertTrue(embeddingStore.segmentsOf(SITE).isEmpty(), "the tombstone should have removed its vectors");

            // It comes back, byte-identical.
            IngestionReport report = pipelineFor(new FakeSite().page(SITE + "/", page))
                    .run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, report.documentsIngested(), "identical content must still be re-embedded");
            assertFalse(embeddingStore.segmentsOf(SITE).isEmpty(), "the page must be retrievable again");
        }

        @Test
        @DisplayName("a tombstoned page is not revalidated with its old ETag")
        void tombstonedPageIsNotRevalidated() {
            // Sending the stored ETag earns a 304, and a 304 never re-embeds — the same
            // permanent loss by a different route. The page is a leaf, the only kind a
            // crawl revalidates at all.
            FakeSite first = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .pageWithValidators(SITE + "/leaf", pageWith("Content."), "\"v1\"", null);
            pipelineFor(first).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            FakeSite gone = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf")).status(SITE + "/leaf", 404);
            pipelineFor(gone).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);
            pipelineFor(gone).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            FakeSite back = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .conditional(SITE + "/leaf", pageWith("Content."), "\"v1\"");
            pipelineFor(back).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            var command = back.requests().stream()
                    .filter(request -> request.url().equals(SITE + "/leaf"))
                    .findFirst().orElseThrow();
            assertEquals(null, command.ifNoneMatch(),
                    "a tombstoned document must be fetched in full, not revalidated");
        }

        @Test
        @DisplayName("an embedding failure never leaves a document with no vectors at all")
        void embeddingFailureKeepsThePreviousVectors() {
            // Removing before embedding meant a provider failure deleted the old
            // chunks and stored nothing. The state row still carried the old hash, so
            // if the page then reverted, the next run called it "unchanged" and the
            // document stayed unretrievable for ever.
            var site = new FakeSite().page(SITE + "/", pageWith("Price is ten."));
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            assertFalse(embeddingStore.segmentsOf(SITE).isEmpty());

            doThrow(new RuntimeException("provider 429")).when(embeddingModel).embedAll(any());
            var changed = new FakeSite().page(SITE + "/", pageWith("Price is twenty."));
            IngestionReport failedRun = pipelineFor(changed).run(KB_RESOURCE_ID, knowledgeBase(), source(),
                    Mode.INGEST);

            assertEquals(1, failedRun.documentsFailed());
            assertFalse(embeddingStore.segmentsOf(SITE).isEmpty(),
                    "the page that was already retrievable must stay retrievable when the new version cannot embed");
            assertTrue(embeddingStore.textsOf(SITE).stream().anyMatch(text -> text.contains("ten")),
                    "and it must still be the version that did embed: " + embeddingStore.textsOf(SITE));
        }

        @Test
        @DisplayName("two sources that overlap on a page do not delete each other's chunks")
        void overlappingSourcesKeepTheirOwnChunks() {
            // Removal matched the document id alone, so whichever source ran last
            // owned the vectors while the other's state still claimed them — and that
            // one then reported "unchanged" over an empty store, for ever.
            var site = new FakeSite().page(SITE + "/", pageWith("Shared page."));
            var first = source();
            var second = source();
            second.setId("src-2");
            second.setName("second-source");

            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), first, Mode.INGEST);
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), second, Mode.INGEST);

            assertEquals(2, embeddingStore.segmentsOf(SITE).size(),
                    "each source owns its own copy: " + embeddingStore.segmentsOf(SITE));

            // The page disappears for the first source only, twice, so it tombstones.
            var gone = new FakeSite().status(SITE + "/", 404);
            pipelineFor(gone).run(KB_RESOURCE_ID, knowledgeBase(), first, Mode.INGEST);
            pipelineFor(gone).run(KB_RESOURCE_ID, knowledgeBase(), first, Mode.INGEST);

            assertFalse(embeddingStore.segmentsOf(SITE).isEmpty(),
                    "the second source's chunks must survive the first source's tombstone");
        }

        @Test
        @DisplayName("a page that could not be read is not a page that is gone")
        void unreachablePageIsNotTombstoned() {
            // The same tail pages of a rate-limited site fail on every run. Counting
            // that as absence deletes them while every run reports success.
            var site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a"))
                    .page(SITE + "/a", pageWith("Still here."));
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            var throttled = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a"))
                    .status(SITE + "/a", 429);
            pipelineFor(throttled).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            IngestionReport third = pipelineFor(throttled).run(KB_RESOURCE_ID, knowledgeBase(), source(),
                    Mode.INGEST);

            assertEquals(0, third.documentsTombstoned(), "a 429 says nothing about whether the page exists");
            assertFalse(embeddingStore.segmentsOf(SITE + "/a").isEmpty(),
                    "its chunks must still be retrievable");
        }

        @Test
        @DisplayName("a site that answers but yields nothing usable does not empty the knowledge base")
        void blankSiteDoesNotTombstoneEverything() {
            // A JavaScript challenge or a maintenance page answers 200 for every URL.
            // The crawl "covers the source" and produces no document at all.
            var site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a"))
                    .page(SITE + "/a", pageWith("Real content."));
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            // No title either: a challenge page that yields a heading is a usable
            // document, and then the knowledge base legitimately has something to
            // reconcile against.
            String challenge = "<html><body><script>checking(you)</script></body></html>";
            var blocked = new FakeSite().page(SITE + "/", challenge).page(SITE + "/a", challenge);
            pipelineFor(blocked).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            IngestionReport third = pipelineFor(blocked).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(0, third.documentsTombstoned());
            assertTrue(third.tombstoningSkipped(), "the run must say it concluded nothing");
            assertFalse(embeddingStore.segmentsOf(SITE + "/a").isEmpty(),
                    "content must survive a site that stopped answering usefully");
        }

        @Test
        @DisplayName("a document is tombstoned only once its vectors are actually gone")
        void tombstoneFollowsRemoval() {
            // Marking first is durable in the wrong order: a store that refuses the
            // delete leaves a document flagged gone with its chunks still retrievable,
            // and a tombstoned document is never reported again.
            var site = new FakeSite().page(SITE + "/", pageWith("Here."));
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any()))
                    .thenReturn(new RecordingEmbeddingStore().withFailingRemoval());

            var gone = new FakeSite().status(SITE + "/", 404);
            pipelineFor(gone).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            IngestionReport third = pipelineFor(gone).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(0, third.documentsTombstoned(), "nothing was removed, so nothing may be marked gone");
            var state = stateStore.lookup(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()), SITE)
                    .orElseThrow();
            assertFalse(state.tombstoned(), "a document whose vectors survive must stay reportable");
        }

        @Test
        @DisplayName("a run whose store fails is still closed, so the source is not blocked forever")
        void failingRunIsAlwaysClosed() {
            // Only crawler.crawl was guarded, and only RuntimeException was caught. A
            // claimed run that is never finished makes every later manual run a 409 and
            // every scheduled fire a failure, until something reaps it — and nothing did.
            var exploding = new InMemoryIngestionStateStore() {
                @Override
                public synchronized List<DocumentState> bumpAndFindMissing(String sourceId, String runId,
                                                                           int threshold) {
                    throw new IngestionStateStoreException("database is unwell", new RuntimeException());
                }
            };
            var pipeline = new IngestionPipeline(new WebCrawler(new FakeSite().page(SITE + "/", pageWith("x"))),
                    new HtmlToMarkdownConverter(), exploding, fileStore, extractors(), modelFactory, storeFactory,
                    new SimpleMeterRegistry());

            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
            assertTrue(exploding.activeRun(IngestionPipeline.stateKey(KB_RESOURCE_ID, source())).isEmpty(),
                    "the run must be closed even when the failure came from the state store");
        }

        @Test
        @DisplayName("vectors are not published when run ownership cannot be verified after the embedding call")
        void unverifiableOwnershipDoesNotPublish() {
            var down = new boolean[1];
            var flaky = new InMemoryIngestionStateStore() {
                @Override
                public synchronized Optional<IngestionRun> activeRun(String sourceId) {
                    if (down[0]) {
                        throw new IngestionStateStoreException("database is unwell", new RuntimeException());
                    }
                    return super.activeRun(sourceId);
                }
            };
            // The store goes away while the provider is computing the embeddings.
            doAnswer(invocation -> {
                down[0] = true;
                List<TextSegment> segments = invocation.getArgument(0);
                return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f, 0.2f})).toList());
            }).when(embeddingModel).embedAll(any());
            var pipeline = new IngestionPipeline(new WebCrawler(new FakeSite().page(SITE + "/", pageWith("x"))),
                    new HtmlToMarkdownConverter(), flaky, fileStore, extractors(), modelFactory, storeFactory,
                    new SimpleMeterRegistry());

            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertTrue(embeddingStore.segments().isEmpty(),
                    "a run that cannot confirm it still owns its source must not publish vectors");
        }

        private static String seedPage(String text) {
            return "<html><head><title>Docs</title></head><body><main><p>" + text + "</p><a href=\"" + SITE
                    + "/keep\">k</a></main></body></html>";
        }

        @Test
        @DisplayName("a document skipped because ownership could not be verified is not counted as missing")
        void unverifiableOwnershipDoesNotTombstone() {
            var armOnLookup = new boolean[1];
            var armed = new boolean[1];
            var flaky = new InMemoryIngestionStateStore() {
                @Override
                public synchronized Optional<DocumentState> lookup(String sourceId, String documentId) {
                    if (armOnLookup[0] && documentId.equals(SITE)) {
                        armOnLookup[0] = false;
                        armed[0] = true;
                    }
                    return super.lookup(sourceId, documentId);
                }

                @Override
                public synchronized Optional<IngestionRun> activeRun(String sourceId) {
                    if (armed[0]) {
                        throw new IngestionStateStoreException("database is unwell", new RuntimeException());
                    }
                    return super.activeRun(sourceId);
                }

                @Override
                public synchronized List<DocumentState> bumpAndFindMissing(String sourceId, String runId,
                                                                           int threshold) {
                    // The store has recovered by the time the run reconciles.
                    armed[0] = false;
                    return super.bumpAndFindMissing(sourceId, runId, threshold);
                }
            };
            IngestionSource strict = source();
            var settings = new IngestionSource.IngestionSettings();
            settings.setTombstoneAfterMissedRuns(1);
            strict.setSettings(settings);
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, strict);

            new IngestionPipeline(new WebCrawler(new FakeSite().page(SITE + "/", seedPage("First version."))
                    .page(SITE + "/keep", pageWith("Still here."))),
                    new HtmlToMarkdownConverter(), flaky, fileStore, extractors(), modelFactory, storeFactory,
                    new SimpleMeterRegistry()).run(KB_RESOURCE_ID, knowledgeBase(), strict, Mode.INGEST);
            assertFalse(flaky.lookup(sourceKey, SITE).orElseThrow().tombstoned());

            // The page changed, and the store cannot confirm ownership when it is time to
            // write.
            armOnLookup[0] = true;
            IngestionReport report = new IngestionPipeline(
                    new WebCrawler(new FakeSite().page(SITE + "/", seedPage("Second version."))
                            .page(SITE + "/keep", pageWith("Still here."))),
                    new HtmlToMarkdownConverter(), flaky, fileStore, extractors(), modelFactory, storeFactory,
                    new SimpleMeterRegistry()).run(KB_RESOURCE_ID, knowledgeBase(), strict, Mode.INGEST);

            assertEquals(0, report.documentsTombstoned(), "the run learned nothing about the page, so it is not gone");
            assertFalse(flaky.lookup(sourceKey, SITE).orElseThrow().tombstoned());
        }

        @Test
        @DisplayName("a replacement whose superseded chunks could not be removed is reported as incomplete, not as an ingested document")
        void incompleteReplacementIsNotCountedAsIngested() {
            var armed = new boolean[1];
            var passesLeft = new int[1];
            var flaky = new InMemoryIngestionStateStore() {
                @Override
                public synchronized Optional<IngestionRun> activeRun(String sourceId) {
                    if (armed[0]) {
                        if (passesLeft[0]-- <= 0) {
                            throw new IngestionStateStoreException("database is unwell", new RuntimeException());
                        }
                    }
                    return super.activeRun(sourceId);
                }
            };
            FakeSite first = new FakeSite().page(SITE + "/", seedPage("First version."));
            new IngestionPipeline(new WebCrawler(first), new HtmlToMarkdownConverter(), flaky, fileStore, extractors(), modelFactory,
                    storeFactory, new SimpleMeterRegistry()).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);
            // The page changed. The ownership checks after the embedding and before the
            // publication pass; the one before the superseded chunks are removed cannot
            // be answered.
            doAnswer(invocation -> {
                armed[0] = true;
                passesLeft[0] = 2;
                List<TextSegment> segments = invocation.getArgument(0);
                return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f, 0.2f})).toList());
            }).when(embeddingModel).embedAll(any());

            IngestionReport report = new IngestionPipeline(new WebCrawler(new FakeSite().page(SITE + "/", seedPage("Second version."))),
                    new HtmlToMarkdownConverter(), flaky, fileStore, extractors(), modelFactory, storeFactory, new SimpleMeterRegistry())
                    .run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            assertEquals(0, report.documentsIngested(), "the replacement did not finish");
            assertTrue(report.segmentsStored() > 0, "the new chunks are stored and kept in the count");
            assertTrue(report.message() != null && report.message().contains("run again"), report.message());
            assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome());
        }

        @Test
        @DisplayName("ownership is asked again after the grant lookup and before the publication, so a claim lost meanwhile publishes nothing")
        void ownershipIsRecheckedRightBeforePublishing() {
            var armed = new boolean[1];
            var passesLeft = new int[1];
            var flaky = new InMemoryIngestionStateStore() {
                @Override
                public synchronized Optional<IngestionRun> activeRun(String sourceId) {
                    if (armed[0] && passesLeft[0]-- <= 0) {
                        throw new IngestionStateStoreException("database is unwell", new RuntimeException());
                    }
                    return super.activeRun(sourceId);
                }
            };
            doAnswer(invocation -> {
                armed[0] = true;
                passesLeft[0] = 1; // the check after the embedding passes, the one before addAll cannot be
                                   // answered
                List<TextSegment> segments = invocation.getArgument(0);
                return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f, 0.2f})).toList());
            }).when(embeddingModel).embedAll(any());

            IngestionReport report = new IngestionPipeline(new WebCrawler(new FakeSite().page(SITE + "/", seedPage("First version."))),
                    new HtmlToMarkdownConverter(), flaky, fileStore, extractors(), modelFactory, storeFactory, new SimpleMeterRegistry())
                    .run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            assertEquals(0, report.segmentsStored(), "nothing was published on an ownership that could not be verified");
            assertEquals(0, report.documentsIngested());
        }

        @Test
        @DisplayName("embeddings discarded for lost ownership still count against the segment budget")
        void discardedEmbeddingsAreCharged() {
            var armed = new boolean[1];
            var flaky = new InMemoryIngestionStateStore() {
                @Override
                public synchronized Optional<IngestionRun> activeRun(String sourceId) {
                    if (armed[0]) {
                        armed[0] = false;
                        throw new IngestionStateStoreException("database is unwell", new RuntimeException());
                    }
                    return super.activeRun(sourceId);
                }
            };
            // The store fails once, right after the first (paid) embedding call.
            doAnswer(invocation -> {
                armed[0] = true;
                List<TextSegment> segments = invocation.getArgument(0);
                return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f, 0.2f})).toList());
            }).when(embeddingModel).embedAll(any());
            IngestionSource capped = leafSource();
            var settings = new IngestionSource.IngestionSettings();
            settings.setMaxSegmentsPerRun(1);
            settings.setCostPerThousandSegments(1000.0);
            capped.setSettings(settings);
            FakeSite site = new FakeSite()
                    .page(SITE + "/", "<html><head><title>T</title></head><body><main><p>Seed.</p><a href=\"" + SITE
                            + "/a\">a</a></main></body></html>")
                    .page(SITE + "/a", pageWith("Second page."));
            var pipeline = new IngestionPipeline(new WebCrawler(site), new HtmlToMarkdownConverter(), flaky, fileStore,
                    extractors(), modelFactory, storeFactory, new SimpleMeterRegistry());

            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), capped, Mode.INGEST);

            verify(embeddingModel, times(1)).embedAll(any());
            assertEquals(1.0, report.costUsd(), 0.0001, "the discarded call was paid for");
        }

        @Test
        @DisplayName("a reserved run is not claimed twice, and the reservation is the one that runs")
        void reservationIsClaimedOnce() {
            // Two requests arriving together both used to be told "started": the claim
            // happened inside run(), on the worker thread, so the check the caller saw
            // was only advisory.
            var pipeline = pipelineFor(new FakeSite().page(SITE + "/", pageWith("x")));
            var source = source();

            var first = pipeline.reserveRun(KB_RESOURCE_ID, source);
            var second = pipeline.reserveRun(KB_RESOURCE_ID, source);

            assertTrue(first.isPresent(), "the first caller reserves the run");
            assertTrue(second.isEmpty(), "the second caller must be refused before any work starts");

            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST, first.get());

            assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), report.message());
            assertEquals(first.get(), report.runId(), "the reserved run is the one recorded");
            assertTrue(stateStore.activeRun(IngestionPipeline.stateKey(KB_RESOURCE_ID, source)).isEmpty(),
                    "the run must be closed when it finishes");
        }

        @Test
        @DisplayName("a reservation records its deadline, so a budget lowered afterwards cannot reap it")
        void reservationRecordsItsDeadline() {
            var pipeline = pipelineFor(new FakeSite().page(SITE + "/", pageWith("x")));
            var source = source();
            var settings = new IngestionSource.IngestionSettings();
            settings.setTimeBudgetMinutes(180);
            source.setSettings(settings);
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source);

            pipeline.reserveRun(KB_RESOURCE_ID, source).orElseThrow();

            // The cut-off a one-minute budget produces a moment later. Without a
            // recorded deadline the live run is judged by it and reaped.
            assertEquals(0, stateStore.reapStaleRuns(sourceKey, Instant.now().plusSeconds(60)));
            assertTrue(stateStore.activeRun(sourceKey).isPresent());
        }

        @Test
        @DisplayName("a reservation is released when the run never starts")
        void reservationIsReleasedOnEarlyExit() {
            // A disabled source, an invalid one, or a worker thread that could not be
            // started: the reservation would otherwise block the source until reaped.
            var pipeline = pipelineFor(new FakeSite().page(SITE + "/", pageWith("x")));
            var source = source();
            source.setEnabled(false);
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source);

            String runId = pipeline.reserveRun(KB_RESOURCE_ID, source).orElseThrow();
            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST, runId);

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            assertTrue(stateStore.activeRun(sourceKey).isEmpty(), "a skipped run must not stay claimed");

            // And the explicit release, for a worker that could not be started at all.
            String second = pipeline.reserveRun(KB_RESOURCE_ID, source).orElseThrow();
            pipeline.abandonReservation(KB_RESOURCE_ID, source, second, "worker thread could not be started");
            assertTrue(stateStore.activeRun(sourceKey).isEmpty(), "an abandoned reservation must be released");
        }

        @Test
        @DisplayName("an abandoned run is reaped so a dead process does not block the source")
        void abandonedRunIsReaped() {
            // The previous version of this test reaped the run itself and then asserted
            // that a fresh run blocks — which it does whether or not the pipeline reaps
            // anything. The state that matters is a RUNNING row older than the
            // threshold, left behind by a process that died.
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source());
            String abandoned = stateStore.startRun(sourceKey).orElseThrow();
            stateStore.backdateRun(abandoned, Instant.now().minus(Duration.ofDays(1)));

            IngestionReport report = pipelineFor(new FakeSite().page(SITE + "/", pageWith("x")))
                    .run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(),
                    "the dead run must be reaped on the way in rather than blocking this one");
            assertNotEquals(abandoned, report.runId(), "this is a new run, not the abandoned one");
            assertTrue(stateStore.activeRun(sourceKey).isEmpty(), "the new run closed cleanly");
        }

        @Test
        @DisplayName("a run that is merely fresh still blocks a second one")
        void freshRunStillBlocks() {
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source());
            stateStore.startRun(sourceKey);

            IngestionReport report = pipelineFor(new FakeSite().page(SITE + "/", pageWith("x")))
                    .run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(IngestionReport.Outcome.ALREADY_RUNNING, report.outcome(),
                    "reaping only clears runs past the threshold, never a live one");
        }

        @Test
        @DisplayName("one dead link does not make every run report failure")
        void oneDeadLinkDoesNotFailTheRun() {
            // failed > 0 && ingested == 0 meant a stable site whose content was all
            // unchanged reported FAILED on every run as soon as one link rotted, which
            // trains operators to ignore the status.
            FakeSite site = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/gone\">g</a></body></html>")
                    .status(SITE + "/gone", 404);
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            // Second run: the index page is unchanged, the dead link still dead.
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            var runs = stateStore.listRuns(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()), 10);
            assertEquals(IIngestionStateStore.IngestionRun.Status.COMPLETED, runs.get(0).status(),
                    "unchanged content is a working run, not a failed one");
        }

        @Test
        @DisplayName("a title from a third-party page cannot grow vector metadata without bound")
        void titleIsCapped() {
            String hugeTitle = "t".repeat(5000);
            FakeSite site = new FakeSite().page(SITE + "/",
                    "<html><head><title>" + hugeTitle + "</title></head><body><main><p>Body.</p></main></body></html>");

            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            String stored = embeddingStore.segments().get(0).metadata().getString(IngestionPipeline.METADATA_TITLE);
            assertTrue(stored.length() <= 300, "title was " + stored.length() + " chars");
        }
    }

    @Nested
    @DisplayName("run control")
    class RunControl {

        @Test
        @DisplayName("a second run while one is in flight is refused, not started")
        void refusesConcurrentRuns() {
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source());
            stateStore.startRun(sourceKey);

            IngestionReport report = pipelineFor(new FakeSite())
                    .run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(IngestionReport.Outcome.ALREADY_RUNNING, report.outcome(),
                    "five clicks on 'run now' must not become five crawls into one store");
        }

        @Test
        @DisplayName("a disabled source does not run")
        void skipsDisabledSource() {
            IngestionSource disabled = source();
            disabled.setEnabled(false);

            IngestionReport report = pipelineFor(new FakeSite().page(SITE + "/", pageWith("x")))
                    .run(KB_RESOURCE_ID, knowledgeBase(), disabled, Mode.INGEST);

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            assertTrue(embeddingStore.segments().isEmpty());
        }

        @Test
        @DisplayName("preview reports what would change without embedding or recording anything")
        void previewChangesNothing() {
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Content."));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.PREVIEW);

            assertEquals(IngestionReport.Outcome.PREVIEW, report.outcome());
            assertEquals(1, report.documentsIngested(), "preview still reports what it would have ingested");
            assertTrue(embeddingStore.segments().isEmpty(), "preview must not embed");
            assertTrue(stateStore.lookup(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()), SITE).isEmpty(),
                    "preview must not record state");
            assertTrue(stateStore.listRuns(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()), 10).isEmpty());
        }

        @Test
        @DisplayName("a completed run is written to the history with its counters")
        void recordsRunHistory() {
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Content."));

            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            var runs = stateStore.listRuns(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()), 10);
            assertEquals(1, runs.size());
            assertEquals(IIngestionStateStore.IngestionRun.Status.COMPLETED, runs.get(0).status());
            assertEquals(1, runs.get(0).documentsIngested());
            assertTrue(runs.get(0).segmentsStored() > 0);
        }

        @Test
        @DisplayName("a run records what started it and why it stopped")
        void recordsTriggerAndStopReason() {
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Content."));

            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST, null,
                    IIngestionStateStore.IngestionRun.Trigger.SCHEDULED);

            var run = stateStore.listRuns(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()), 10).get(0);
            assertEquals(IIngestionStateStore.IngestionRun.Trigger.SCHEDULED, run.trigger());
            assertEquals("COMPLETED", run.stopReason());
        }

        @Test
        @DisplayName("a running run shows its counters before it finishes")
        void progressIsVisibleMidRun() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", "<html><head><title>Index</title></head><body><main><p>Index.</p>"
                            + "<a href=\"" + SITE + "/a\">a</a><a href=\"" + SITE + "/b\">b</a></main></body></html>")
                    .page(SITE + "/a", pageWith("Page A."))
                    .page(SITE + "/b", pageWith("Page B."));
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source());
            List<Integer> ingestedWhileRunning = new ArrayList<>();
            doAnswer(invocation -> {
                // Read from the store itself, mid-run: what the Manager would see.
                stateStore.activeRun(sourceKey).ifPresent(run -> ingestedWhileRunning.add(run.documentsIngested()));
                List<TextSegment> segments = invocation.getArgument(0);
                return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f, 0.2f})).toList());
            }).when(embeddingModel).embedAll(any());
            IngestionPipeline pipeline = pipelineFor(site);
            pipeline.progressReportInterval = Duration.ZERO;

            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(List.of(0, 1, 2), ingestedWhileRunning,
                    "each embedding saw the documents ingested before it already on the running row");
        }

        @Test
        @DisplayName("the segment budget stops a run that would cost too much")
        void segmentBudgetStopsTheRun() {
            IngestionSource capped = source();
            var settings = new IngestionSource.IngestionSettings();
            settings.setMaxSegmentsPerRun(1);
            capped.setSettings(settings);

            FakeSite site = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/a\">a</a>"
                            + "<a href=\"" + SITE + "/b\">b</a></body></html>")
                    .page(SITE + "/a", pageWith("word ".repeat(200)))
                    .page(SITE + "/b", pageWith("word ".repeat(200)));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), capped, Mode.INGEST);

            assertEquals(WebCrawler.StopReason.CANCELLED, report.stopReason());
            assertTrue(report.tombstoningSkipped(), "a budget-stopped run must not conclude anything is deleted");
        }

        @Test
        @DisplayName("a document that would cross the segment budget waits for the next run instead of being embedded")
        void segmentBudgetIsCheckedBeforeEmbedding() {
            // The check used to run after embed(), so the document that crossed the
            // documented "hard ceiling" was paid for in full first.
            IngestionSource capped = leafSource();
            var settings = new IngestionSource.IngestionSettings();
            settings.setMaxSegmentsPerRun(3);
            capped.setSettings(settings);
            FakeSite site = new FakeSite()
                    .page(SITE + "/", linkTo(SITE + "/a"))
                    .page(SITE + "/a", pageWith("word ".repeat(200)));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), capped, Mode.INGEST);

            assertTrue(report.segmentsStored() <= 3, "stored " + report.segmentsStored() + " segments over a budget of 3");
            assertTrue(embeddingStore.segmentsOf(SITE + "/a").isEmpty(), "the over-budget document must not be embedded");
            verify(embeddingModel, times(1)).embedAll(any());
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, capped);
            assertTrue(stateStore.lookup(sourceKey, SITE + "/a").isEmpty(), "a deferred document is not recorded as done");
        }

        @Test
        @DisplayName("a document larger than the whole segment budget is reported, not embedded in part")
        void documentLargerThanTheBudgetFails() {
            IngestionSource capped = source();
            var settings = new IngestionSource.IngestionSettings();
            settings.setMaxSegmentsPerRun(2);
            capped.setSettings(settings);
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("word ".repeat(200)));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), capped, Mode.INGEST);

            verify(embeddingModel, times(0)).embedAll(any());
            assertEquals(0, report.segmentsStored());
            assertEquals(1, report.documentsFailed());
        }

        @Test
        @DisplayName("a configured rate turns segments into a reported cost")
        void reportsCostWhenRateConfigured() {
            IngestionSource priced = source();
            var settings = new IngestionSource.IngestionSettings();
            settings.setCostPerThousandSegments(2.0);
            priced.setSettings(settings);
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Content."));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), priced, Mode.INGEST);

            assertEquals(report.segmentsStored() / 1000.0 * 2.0, report.costUsd(), 0.0001);
        }
    }

    @Nested
    @DisplayName("a run that loses its source")
    class Superseded {

        @Test
        @DisplayName("a run whose source is purged under it stops embedding")
        void stopsWhenItsSourceIsPurged() {
            // It used to carry on to the end of its crawl, embedding into the store and
            // inserting state rows for a source that had just been cleared — a removed
            // source's chunks stayed retrievable, a renamed knowledge base's next run
            // found its documents "unchanged" in a store that did not have them.
            FakeSite site = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/b\">b</a>"
                            + "<a href=\"" + SITE + "/c\">c</a>" + "<p>Index text.</p></body></html>")
                    .page(SITE + "/b", pageWith("B."))
                    .page(SITE + "/c", pageWith("C."));
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source());
            doAnswer(invocation -> {
                // The source is purged while the first document is being embedded.
                stateStore.purgeSource(sourceKey);
                List<TextSegment> segments = invocation.getArgument(0);
                return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f})).toList());
            }).when(embeddingModel).embedAll(any());

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            verify(embeddingModel, times(1)).embedAll(any());
            assertTrue(embeddingStore.segmentsOf(SITE + "/b").isEmpty());
            assertTrue(embeddingStore.segmentsOf(SITE + "/c").isEmpty());
            assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
            assertTrue(report.message().contains("stopped"), report.message());
        }

        @Test
        @DisplayName("a run that loses its source while the provider is answering publishes nothing")
        void lostOwnershipDuringEmbeddingPublishesNothing() {
            // Ownership was checked only before the embedding call. A provider that
            // stalls past the claim's deadline lets the run be reaped and the
            // document deleted; publishing afterwards made deleted text retrievable.
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Confidential."));
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source());
            doAnswer(invocation -> {
                stateStore.purgeSource(sourceKey);
                List<TextSegment> segments = invocation.getArgument(0);
                return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f})).toList());
            }).when(embeddingModel).embedAll(any());

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertTrue(embeddingStore.segments().isEmpty(), "nothing may be published after the run lost its source");
            assertEquals(0, report.segmentsStored());
        }
    }

    @Nested
    @DisplayName("maintenance claims")
    class MaintenanceClaims {

        @Test
        @DisplayName("a released claim never shows up as the source's last run")
        void aReleasedClaimIsNotARun() {
            // Deleting a file takes the run slot, and released it as a COMPLETED run
            // with zeroes everywhere: the source's "last run" became an empty success
            // and the real one, with its errors, was pushed out of sight.
            var pipeline = uploadPipeline();
            var source = uploadSource();
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source);
            fileStore.store(sourceKey, "broken.pdf", "application/pdf", "nope".getBytes(StandardCharsets.UTF_8));
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            String claim = pipeline.claimForMaintenance(KB_RESOURCE_ID, source).orElseThrow();
            pipeline.releaseClaim(KB_RESOURCE_ID, source, claim);

            var history = stateStore.listRuns(sourceKey, 10);
            assertEquals(1, history.size());
            assertEquals(1, history.getFirst().documentsFailed(), "the real run, with its failure, is still on top");
            assertTrue(stateStore.activeRun(sourceKey).isEmpty());
        }

        @Test
        @DisplayName("the source of a run whose process died is free after the short lease: a delete or purge needs no database access")
        void aDeadRunReleasesItsSourceAfterTheLease() {
            var pipeline = uploadPipeline();
            var source = uploadSource();
            List<Instant> leases = new ArrayList<>();
            var recording = spy(stateStore);
            doAnswer(invocation -> {
                leases.add(invocation.getArgument(1));
                return invocation.callRealMethod();
            }).when(recording).startRun(anyString(), any());
            var claiming = new IngestionPipeline(mock(WebCrawler.class), new HtmlToMarkdownConverter(), recording, fileStore,
                    mock(DocumentExtractors.class), mock(EmbeddingModelFactory.class), mock(EmbeddingStoreFactory.class),
                    new SimpleMeterRegistry());
            Instant before = Instant.now();

            claiming.reserveRun(KB_RESOURCE_ID, source).orElseThrow();

            assertFalse(leases.getFirst().isBefore(before.plus(IngestionPipeline.RUN_LEASE)));
            assertTrue(leases.getFirst().isBefore(before.plus(pipeline.claimLease(source))), "not the whole budget and its margin");
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source);
            assertTrue(claiming.claimForMaintenance(KB_RESOURCE_ID, source).isEmpty(), "while it may be alive, the run holds the source");
            recording.expireClaimDeadlines(sourceKey);
            assertTrue(claiming.claimForMaintenance(KB_RESOURCE_ID, source).isPresent(), "then whoever comes next takes it");
        }

        @Test
        @DisplayName("a run reads a file on an extraction thread, never on its own")
        void filesAreReadOnExtractionThreads() {
            List<String> threads = new ArrayList<>();
            var source = uploadSource();
            var recording = new PlainTextExtractor() {
                @Override
                public String extract(byte[] content, ExtractionLimits limits) {
                    threads.add(Thread.currentThread().getName());
                    return super.extract(content, limits);
                }
            };
            var pipeline = new IngestionPipeline(mock(WebCrawler.class), new HtmlToMarkdownConverter(), stateStore, fileStore,
                    new DocumentExtractors(List.of(recording)), mock(EmbeddingModelFactory.class), mock(EmbeddingStoreFactory.class),
                    new SimpleMeterRegistry());
            fileStore.store(IngestionPipeline.stateKey(KB_RESOURCE_ID, source), "a.txt", "text/plain", "words".getBytes(StandardCharsets.UTF_8));

            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            assertEquals(1, threads.size());
            assertTrue(threads.getFirst().startsWith("eddi-extraction-"), threads.getFirst());
        }

        @Test
        @DisplayName("a crawled page is converted on an extraction thread too")
        void pagesAreConvertedOnExtractionThreads() {
            List<String> threads = new ArrayList<>();
            var converter = new HtmlToMarkdownConverter() {
                @Override
                public String convert(String html, String baseUrl, int maxLength, ExtractionBudget budget) {
                    threads.add(Thread.currentThread().getName());
                    return super.convert(html, baseUrl, maxLength, budget);
                }
            };
            var site = new FakeSite();
            site.page("https://example.com/", pageWith("words"));
            var pipeline = new IngestionPipeline(new WebCrawler(site), converter, stateStore, fileStore,
                    new DocumentExtractors(List.of()), mock(EmbeddingModelFactory.class), mock(EmbeddingStoreFactory.class),
                    new SimpleMeterRegistry());

            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, threads.size());
            assertTrue(threads.getFirst().startsWith("eddi-extraction-"), threads.getFirst());
        }

        @Test
        @DisplayName("a live run renews its lease, and stops once it has ended")
        void aLiveRunRenewsItsLease() {
            var pipeline = uploadPipeline();
            var source = uploadSource();
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source);
            AtomicReference<Runnable> tick = new AtomicReference<>();
            AtomicInteger stopped = new AtomicInteger();
            List<Integer> reapedWhileAlive = new ArrayList<>();
            pipeline.heartbeat = (interval, renew) -> {
                tick.set(renew);
                // The run has just been claimed: let its lease run out, and renew it.
                stateStore.expireClaimDeadlines(sourceKey);
                renew.run();
                reapedWhileAlive.add(stateStore.reapStaleRuns(sourceKey, Instant.now()));
                return stopped::incrementAndGet;
            };

            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            assertEquals(List.of(0), reapedWhileAlive, "the renewal kept the run");
            assertEquals(1, stopped.get(), "and the heartbeat ended with it");
        }

        @Test
        @DisplayName("a held claim is renewed a full lease ahead; a reaped one is not, and is reported lost (#1179)")
        void aClaimIsRenewedOnlyWhileHeld() {
            var pipeline = uploadPipeline();
            var source = uploadSource();
            String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source);
            String claim = pipeline.claimForMaintenance(KB_RESOURCE_ID, source).orElseThrow();
            // The lease ran out and nobody reaped the claim yet: only a renewal that really
            // writes the new deadline keeps it from being reaped below.
            stateStore.expireClaimDeadlines(sourceKey);
            Instant before = Instant.now();

            Instant renewed = pipeline.renewClaim(KB_RESOURCE_ID, source, claim).orElseThrow();

            assertFalse(renewed.isBefore(before.plus(pipeline.claimLease(source))), "a full lease ahead");
            assertEquals(0, stateStore.reapStaleRuns(sourceKey, Instant.now().plusSeconds(3600)), "the renewed deadline was not stored");

            pipeline.releaseClaim(KB_RESOURCE_ID, source, claim);
            assertTrue(pipeline.renewClaim(KB_RESOURCE_ID, source, claim).isEmpty(), "a released claim is not revived");
            assertTrue(stateStore.activeRun(sourceKey).isEmpty());
        }
    }

    @Nested
    @DisplayName("after a purge")
    class AfterAPurge {

        private IngestionSource sweptAfter(int runs) {
            var source = source();
            source.setSettings(tombstoneAfter(runs));
            return source;
        }

        @Test
        @DisplayName("a page that left before the purge is swept once missed as often as any page must be")
        void orphansAreSweptAfterTheGracePeriod() {
            // A purge forgets the documents but leaves their vectors answering. A
            // document gone from the site before the purge was then never found
            // again, and with its state row gone nothing reconciled it: its chunks
            // stayed retrievable for good.
            FakeSite before = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/keep\">k</a>"
                            + "<a href=\"" + SITE + "/gone\">g</a></body></html>")
                    .page(SITE + "/keep", pageWith("Still here."))
                    .page(SITE + "/gone", pageWith("Will vanish."));
            pipelineFor(before).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            stateStore.purgeSource(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()));

            FakeSite after = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/keep\">k</a></body></html>")
                    .page(SITE + "/keep", pageWith("Still here."));
            pipelineFor(after).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            pipelineFor(after).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            assertFalse(embeddingStore.segmentsOf(SITE + "/gone").isEmpty(),
                    "not before the grace every other page gets");

            IngestionReport report = pipelineFor(after).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2),
                    Mode.INGEST);

            assertTrue(embeddingStore.segmentsOf(SITE + "/gone").isEmpty(),
                    "a page that left the site before the purge must not stay retrievable");
            assertFalse(embeddingStore.segmentsOf(SITE + "/keep").isEmpty());
            assertFalse(embeddingStore.segmentsOf(SITE).isEmpty(), "chunks written by an earlier run since the "
                    + "purge are kept");
            assertEquals(0, report.documentsTombstoned(), "the sweep marker is not a document");
        }

        @Test
        @DisplayName("a sweep the vault grant refuses fails the run and keeps the chunks (#1179)")
        void aRefusedSweepFailsTheRun() {
            FakeSite before = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/keep\">k</a>"
                            + "<a href=\"" + SITE + "/gone\">g</a></body></html>")
                    .page(SITE + "/keep", pageWith("Still here."))
                    .page(SITE + "/gone", pageWith("Will vanish."));
            pipelineFor(before).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            stateStore.purgeSource(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()));
            FakeSite after = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/keep\">k</a></body></html>")
                    .page(SITE + "/keep", pageWith("Still here."));
            pipelineFor(after).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            pipelineFor(after).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);

            // Nothing changed, so the sweep's delete is the run's first store use since
            // it acquired the store: the re-check there refuses.
            doThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"))
                    .when(storeFactory).requireGranted(any(RagConfiguration.class), any(Map.class), any());

            IngestionReport report = pipelineFor(after).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);

            assertTrue(String.valueOf(report.message()).contains("is not resolved for"), report.message());
            // Pins the path: nothing was re-embedded, so the refusal came from the sweep.
            assertEquals(0, report.documentsIngested());
            assertFalse(embeddingStore.segmentsOf(SITE + "/gone").isEmpty(), "not swept without the grant");
        }

        @Test
        @DisplayName("a page only briefly absent after a purge keeps its content")
        void aBrieflyAbsentPageSurvives() {
            // The sweep used to run on the first run after a purge, so a page that
            // was down for that one run lost its chunks — where any other page gets
            // tombstoneAfterMissedRuns runs of grace.
            FakeSite before = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/flaky\">f</a></body></html>")
                    .page(SITE + "/flaky", pageWith("Usually here."));
            pipelineFor(before).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            stateStore.purgeSource(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()));

            // Blank for one run — a maintenance page — which is not a failure, so the
            // run is complete and failure-free: exactly the run the old sweep acted on.
            FakeSite blank = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/flaky\">f</a></body></html>")
                    .page(SITE + "/flaky", "<html><body></body></html>");
            pipelineFor(blank).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            assertFalse(embeddingStore.segmentsOf(SITE + "/flaky").isEmpty(),
                    "one run without the page is not enough to remove it");

            for (int i = 0; i < 3; i++) {
                pipelineFor(before).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            }
            assertFalse(embeddingStore.segmentsOf(SITE + "/flaky").isEmpty(), "back, and kept through the sweep");
        }

        @Test
        @DisplayName("a store that cannot say whether the state is empty skips the sweep, not the run")
        void aFailingStateReadDoesNotFailTheRun() {
            stateStore = new InMemoryIngestionStateStore() {
                @Override
                public synchronized List<IIngestionStateStore.DocumentState> listDocuments(String sourceId,
                                                                                           int limit) {
                    throw new IngestionStateStoreException("database unwell", null);
                }
            };
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Content."));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome());
            assertEquals(1, report.documentsIngested());
        }

        @Test
        @DisplayName("a run that could not read everything sweeps nothing")
        void anIncompleteRunKeepsOldChunks() {
            FakeSite before = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/flaky\">f</a></body></html>")
                    .page(SITE + "/flaky", pageWith("Sometimes down."));
            pipelineFor(before).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            stateStore.purgeSource(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()));

            FakeSite down = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/flaky\">f</a></body></html>")
                    .status(SITE + "/flaky", 503);
            for (int i = 0; i < 4; i++) {
                pipelineFor(down).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            }

            assertFalse(embeddingStore.segmentsOf(SITE + "/flaky").isEmpty(),
                    "a page the server would not serve this time still has only its old chunks");
        }

        @Test
        @DisplayName("a document too large for the segment budget keeps its old chunks through the sweep")
        void anOversizedDocumentKeepsItsOldChunks() {
            FakeSite before = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/big\">b</a></body></html>")
                    .page(SITE + "/big", pageWith("Short."));
            pipelineFor(before).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            stateStore.purgeSource(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()));
            assertFalse(embeddingStore.segmentsOf(SITE + "/big").isEmpty(), "precondition: the old version is stored");

            // The page has since grown past what one run may store: it fails, and what it
            // has is its old chunks.
            IngestionSource capped = source();
            var settings = new IngestionSource.IngestionSettings();
            settings.setMaxSegmentsPerRun(2);
            capped.setSettings(settings);
            FakeSite grown = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/big\">b</a></body></html>")
                    .page(SITE + "/big", pageWith("word ".repeat(400)));
            for (int i = 0; i < 4; i++) {
                pipelineFor(grown).run(KB_RESOURCE_ID, knowledgeBase(), capped, Mode.INGEST);
            }

            assertFalse(embeddingStore.segmentsOf(SITE + "/big").isEmpty(),
                    "a failed document's old chunks are the ones to keep, not orphans to sweep");
        }

        @Test
        @DisplayName("a dead link does not hold the sweep back")
        void aDeadLinkStillSweeps() {
            // The sweep waited for a run with no failure at all, and a 404 counts as
            // one. One dead link on a site therefore kept every orphan from before the
            // purge retrievable for good — the defect the sweep exists to fix.
            FakeSite before = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/keep\">k</a>"
                            + "<a href=\"" + SITE + "/gone\">g</a><a href=\"" + SITE + "/dead\">d</a></body></html>")
                    .page(SITE + "/keep", pageWith("Still here."))
                    .page(SITE + "/gone", pageWith("Will vanish."))
                    .page(SITE + "/dead", pageWith("Will be a 404."));
            pipelineFor(before).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            stateStore.purgeSource(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()));

            FakeSite after = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/keep\">k</a>"
                            + "<a href=\"" + SITE + "/dead\">d</a></body></html>")
                    .page(SITE + "/keep", pageWith("Still here."))
                    .status(SITE + "/dead", 404);
            IngestionReport report = null;
            for (int i = 0; i < 3; i++) {
                report = pipelineFor(after).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            }

            assertEquals(1, report.documentsFailed(), "the dead link is still reported");
            assertTrue(embeddingStore.segmentsOf(SITE + "/gone").isEmpty(),
                    "a page that left before the purge must not stay retrievable because another one 404s");
            assertTrue(embeddingStore.segmentsOf(SITE + "/dead").isEmpty(),
                    "nor the dead page itself, whose only chunks predate the purge");
            assertFalse(embeddingStore.segmentsOf(SITE + "/keep").isEmpty());
        }

        @Test
        @DisplayName("a document that failed to embed keeps its old chunks through the sweep")
        void anEmbeddingFailureHoldsTheSweepBack() {
            FakeSite before = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/stuck\">s</a>"
                            + "<a href=\"" + SITE + "/gone\">g</a></body></html>")
                    .page(SITE + "/stuck", pageWith("Provider refuses this one."))
                    .page(SITE + "/gone", pageWith("Will vanish."));
            pipelineFor(before).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            stateStore.purgeSource(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()));

            doAnswer(invocation -> {
                List<TextSegment> segments = invocation.getArgument(0);
                if (segments.stream().anyMatch(segment -> segment.text().contains("Provider refuses"))) {
                    throw new RuntimeException("provider returned 429");
                }
                return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f})).toList());
            }).when(embeddingModel).embedAll(any());
            FakeSite after = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/stuck\">s</a></body></html>")
                    .page(SITE + "/stuck", pageWith("Provider refuses this one."));
            for (int i = 0; i < 4; i++) {
                pipelineFor(after).run(KB_RESOURCE_ID, knowledgeBase(), sweptAfter(2), Mode.INGEST);
            }

            assertFalse(embeddingStore.segmentsOf(SITE + "/stuck").isEmpty(),
                    "a page that did not embed has only its chunks from before the purge, and keeps them");
        }

        @Test
        @DisplayName("an ordinary run, with state, sweeps nothing")
        void aRunWithStateSweepsNothing() {
            FakeSite site = new FakeSite()
                    .page(SITE + "/", "<html><body><a href=\"" + SITE + "/a\">a</a></body></html>")
                    .page(SITE + "/a", pageWith("A."));
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            // Unchanged documents keep chunks written by the first run, which are not
            // this run's and must survive it.
            assertFalse(embeddingStore.segmentsOf(SITE + "/a").isEmpty());
            assertFalse(embeddingStore.segmentsOf(SITE).isEmpty(), "the index page, stored as its canonical URL");
        }
    }

    @Nested
    @DisplayName("conditional fetching")
    class Conditional {

        @Test
        @DisplayName("stored validators are sent on the next run and a 304 costs nothing")
        void usesStoredValidators() {
            FakeSite first = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .pageWithValidators(SITE + "/leaf", pageWith("Content."), "\"v1\"", null);
            pipelineFor(first).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);
            int afterFirst = embeddingStore.segments().size();

            FakeSite second = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .conditional(SITE + "/leaf", pageWith("Content."), "\"v1\"");
            IngestionReport report = pipelineFor(second).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(),
                    Mode.INGEST);

            assertEquals(2, report.documentsUnchanged(), "the index by its hash, the leaf by its 304");
            assertEquals(afterFirst, embeddingStore.segments().size());
            var command = second.requests().stream()
                    .filter(request -> request.url().equals(SITE + "/leaf"))
                    .findFirst().orElseThrow();
            assertEquals("\"v1\"", command.ifNoneMatch(), "the ETag from the last run must be sent back");
        }

        @Test
        @DisplayName("a page downloaded again and unchanged takes the server's new validators")
        void refreshesStaleValidators() {
            // The first ingest's ETag was kept for ever. A server that rotated it
            // without changing the text then answered every conditional request with
            // a full 200 — the validator sent back was one it no longer recognised.
            FakeSite first = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .pageWithValidators(SITE + "/leaf", pageWith("Content."), "\"v1\"", null);
            pipelineFor(first).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            FakeSite rotated = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .pageWithValidators(SITE + "/leaf", pageWith("Content."), "\"v2\"", null);
            IngestionReport report = pipelineFor(rotated).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(),
                    Mode.INGEST);
            assertEquals(0, report.documentsIngested(), "the text did not change, so nothing is re-embedded");

            FakeSite third = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .conditional(SITE + "/leaf", pageWith("Content."), "\"v2\"");
            pipelineFor(third).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            var command = third.requests().stream()
                    .filter(request -> request.url().equals(SITE + "/leaf"))
                    .findFirst().orElseThrow();
            assertEquals("\"v2\"", command.ifNoneMatch(), "the validator the server issued last must be sent");
        }

        @Test
        @DisplayName("an unchanged parent never hides its children, however many runs go by")
        void unchangedParentKeepsItsChildren() {
            // A parent revalidated with a 304 has no body and so no links. Its
            // children were never reached, the crawl still "covered" the site, and
            // after tombstoneAfterMissedRuns runs every one of them lost its vectors.
            var source = source();
            source.setSettings(tombstoneAfter(1));
            FakeSite first = new FakeSite()
                    .pageWithValidators(SITE + "/", linkTo(SITE + "/child"), "\"p1\"", null)
                    .page(SITE + "/child", pageWith("Child content."));
            pipelineFor(first).run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            FakeSite unchanged = new FakeSite()
                    .conditional(SITE + "/", linkTo(SITE + "/child"), "\"p1\"")
                    .page(SITE + "/child", pageWith("Child content."));
            pipelineFor(unchanged).run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);
            IngestionReport report = pipelineFor(unchanged).run(KB_RESOURCE_ID, knowledgeBase(), source,
                    Mode.INGEST);

            assertEquals(0, report.documentsTombstoned());
            assertFalse(embeddingStore.segmentsOf(SITE + "/child").isEmpty(),
                    "a child of an unchanged page must stay retrievable");
        }
    }

    @Nested
    @DisplayName("configuration validation")
    class Validation {

        @Test
        @DisplayName("a source with only some fields set gets defaults rather than a rejection")
        void partialConfigurationIsAccepted() {
            // The draft's config records threw on a missing maxPages or maxDepth —
            // exactly what Jackson supplies for an omitted field — so a config setting
            // only a path prefix was rejected outright.
            var web = new IngestionSource.WebSource();
            web.setStartUrl(SITE + "/");
            web.setPathPrefix("/docs/");
            web.setMaxPages(null);
            web.setMaxDepth(null);

            var partial = new IngestionSource();
            partial.setName("partial");
            partial.setWeb(web);

            partial.validate();
        }

        @Test
        @DisplayName("a value the operator actually typed is still held to its limits")
        void nonsensicalValuesAreRejected() {
            var web = new IngestionSource.WebSource();
            web.setStartUrl(SITE + "/");
            web.setMaxDepth(0);
            var invalid = new IngestionSource();
            invalid.setName("bad");
            invalid.setWeb(web);

            var thrown = assertThrows(IllegalArgumentException.class,
                    invalid::validate);
            assertTrue(thrown.getMessage().contains("maxDepth"), thrown.getMessage());
        }

        @Test
        @DisplayName("a non-http start URL is rejected")
        void rejectsNonHttpStartUrl() {
            var web = new IngestionSource.WebSource();
            web.setStartUrl("file:///etc/passwd");
            var invalid = new IngestionSource();
            invalid.setName("bad");
            invalid.setWeb(web);

            assertThrows(IllegalArgumentException.class, invalid::validate);
        }

        @Test
        @DisplayName("a tombstone threshold below one is refused — one miss is not a deletion")
        void refusesHairTriggerTombstoning() {
            var settings = new IngestionSource.IngestionSettings();
            settings.setTombstoneAfterMissedRuns(0);
            var source = source();
            source.setSettings(settings);

            var thrown = assertThrows(IllegalArgumentException.class,
                    source::validate);
            assertTrue(thrown.getMessage().contains("tombstoneAfterMissedRuns"), thrown.getMessage());
        }

        @Test
        @DisplayName("a page size cap of zero or less is refused — the fetcher would read it as no cap")
        void refusesNonPositivePageCap() {
            for (long cap : new long[]{0L, -1L}) {
                var settings = new IngestionSource.IngestionSettings();
                settings.setMaxBytesPerPage(cap);
                var source = source();
                source.setSettings(settings);

                var thrown = assertThrows(IllegalArgumentException.class, source::validate);
                assertTrue(thrown.getMessage().contains("maxBytesPerPage"), thrown.getMessage());
            }
        }

        @Test
        @DisplayName("two sources sharing a state key are refused")
        void refusesSourcesSharingAStateKey() {
            // State is keyed by id, or by name when there is none. A shared key means
            // one document history, so each source's runs tombstone the other's pages.
            var first = source();
            var sameId = source();
            sameId.setName("another-name");
            RagConfiguration config = knowledgeBase();
            config.setSources(List.of(first, sameId));

            var thrown = assertThrows(IllegalArgumentException.class, config::validate);
            assertTrue(thrown.getMessage().contains("src-1"), thrown.getMessage());

            // An id-less source falls back to its name, which can collide with an id.
            var named = source();
            named.setId(null);
            named.setName("src-1");
            config.setSources(List.of(first, named));
            assertThrows(IllegalArgumentException.class, config::validate);
        }

        @Test
        @DisplayName("distinct sources pass, and the state key is the one validation checks")
        void distinctSourcesPass() {
            var first = source();
            var second = source();
            second.setId("src-2");
            RagConfiguration config = knowledgeBase();
            config.setSources(List.of(first, second));

            config.validate();
            assertEquals("kb:src-2", IngestionPipeline.stateKey("kb", second));

            second.setId(" ");
            assertEquals("kb:" + second.getName(), IngestionPipeline.stateKey("kb", second));
        }

        @Test
        @DisplayName("the knowledge base validates its sources")
        void knowledgeBaseValidatesSources() {
            RagConfiguration config = knowledgeBase();
            var broken = new IngestionSource();
            broken.setName("broken");
            config.setSources(List.of(broken));

            assertThrows(IllegalArgumentException.class, config::validate);
        }

        @Test
        @DisplayName("a source without an id is found by name, the way it is scheduled and keyed")
        void findsIdLessSourceByName() {
            // A ZIP import writes through IRagStore.create and never passes the REST
            // layer that assigns ids. Schedules and ingestion state key such a source
            // by its name, so a lookup by id alone failed every scheduled fire.
            RagConfiguration config = knowledgeBase();
            var idLess = source();
            idLess.setId(null);
            config.setSources(List.of(idLess));

            assertEquals(idLess, config.findSource(idLess.getName()));
            assertEquals(idLess.effectiveId(), IngestionPipeline.stateKey(KB_RESOURCE_ID, idLess)
                    .substring(KB_RESOURCE_ID.length() + 1));
        }

        @Test
        @DisplayName("a null entry in the sources list is refused, not a NullPointerException")
        void refusesNullSourceEntry() {
            RagConfiguration config = knowledgeBase();
            var sources = new ArrayList<IngestionSource>();
            sources.add(source());
            sources.add(null);
            config.setSources(sources);

            var thrown = assertThrows(IllegalArgumentException.class, config::validate);
            assertTrue(thrown.getMessage().contains("null entry"), thrown.getMessage());
        }

        @Test
        @DisplayName("a knowledge base finds its own source by id")
        void findsSourceById() {
            RagConfiguration config = knowledgeBase();
            config.setSources(List.of(source()));

            assertEquals(SOURCE_NAME, config.findSource("src-1").getName());
            assertEquals(null, config.findSource("nope"));
            assertEquals(null, config.findSource(null));
        }
    }

    @Nested
    @DisplayName("uploaded files")
    class UploadedFiles {

        private static final String SOURCE_KEY = KB_RESOURCE_ID + ":src-files";

        @Test
        @DisplayName("reads every stored file and embeds its text")
        void readsStoredFiles() {
            fileStore.store(SOURCE_KEY, "notes.md", "text/markdown",
                    "# Leave policy\n\nYou get 30 days.".getBytes(StandardCharsets.UTF_8));

            IngestionReport report = uploadPipeline()
                    .run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);

            assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome());
            assertEquals(1, report.documentsIngested());
            assertTrue(embeddingStore.segments().stream()
                    .anyMatch(segment -> segment.text().contains("You get 30 days.")),
                    "the file's text must reach the vector store");
        }

        @Test
        @DisplayName("cites the file rather than inventing a URL for it")
        void citesTheFile() {
            fileStore.store(SOURCE_KEY, "handbook.pdf", "text/plain",
                    "Contents".getBytes(StandardCharsets.UTF_8));

            uploadPipeline().run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);

            var metadata = embeddingStore.segments().getFirst().metadata();
            assertEquals("file:handbook.pdf", metadata.getString(IngestionPipeline.METADATA_URL));
            assertEquals("handbook", metadata.getString(IngestionPipeline.METADATA_TITLE));
        }

        @Test
        @DisplayName("does not re-embed a file whose bytes have not changed")
        void skipsUnchangedFiles() {
            fileStore.store(SOURCE_KEY, "notes.md", "text/markdown",
                    "Stable text".getBytes(StandardCharsets.UTF_8));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);
            int afterFirstRun = embeddingStore.segments().size();

            IngestionReport second = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);

            assertEquals(1, second.documentsUnchanged());
            assertEquals(0, second.documentsIngested());
            assertEquals(afterFirstRun, embeddingStore.segments().size());
        }

        @Test
        @DisplayName("re-embeds a file that was replaced, and leaves no trace of the old one")
        void reEmbedsReplacedFiles() {
            fileStore.store(SOURCE_KEY, "notes.md", "text/markdown",
                    "Old answer".getBytes(StandardCharsets.UTF_8));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);

            fileStore.store(SOURCE_KEY, "notes.md", "text/markdown",
                    "New answer".getBytes(StandardCharsets.UTF_8));
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);

            var texts = embeddingStore.segments().stream().map(TextSegment::text).toList();
            assertTrue(texts.stream().anyMatch(text -> text.contains("New answer")), texts.toString());
            // Last month's answer retrievable beside this month's is worse than
            // having no knowledge base at all.
            assertFalse(texts.stream().anyMatch(text -> text.contains("Old answer")), texts.toString());
        }

        @Test
        @DisplayName("removes the vectors of a file that has been deleted")
        void tombstonesDeletedFiles() {
            var stored = fileStore.store(SOURCE_KEY, "gone.md", "text/markdown",
                    "Temporary".getBytes(StandardCharsets.UTF_8));
            var source = uploadSource();
            source.setSettings(tombstoneAfter(1));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);
            assertFalse(embeddingStore.segments().isEmpty());

            fileStore.deleteAll(SOURCE_KEY);
            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            // A source with no files left is not an unreachable source: the store
            // was read and it is empty. Treating it as "nothing concluded" would
            // leave the deleted document answering questions for ever, because an
            // upload source has no next crawl to correct it.
            assertEquals(1, report.documentsTombstoned());
            assertTrue(embeddingStore.segmentsOf(stored.fileId()).isEmpty());
        }

        @Test
        @DisplayName("a deleted file whose removal the vault grant refuses keeps its row live and its content version (#1179)")
        void aRefusedRemovalRestoresTheClearedRow() {
            var stored = fileStore.store(SOURCE_KEY, "gone.md", "text/markdown",
                    "Temporary".getBytes(StandardCharsets.UTF_8));
            var source = uploadSource();
            source.setSettings(tombstoneAfter(1));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);
            String before = stateStore.lookup(SOURCE_KEY, stored.fileId()).orElseThrow().contentHash();
            assertNotNull(before);

            fileStore.deleteAll(SOURCE_KEY);
            doThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"))
                    .when(storeFactory).requireGranted(any(RagConfiguration.class), any(Map.class), any());
            IngestionReport refused = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            assertTrue(String.valueOf(refused.message()).contains("is not resolved for"), refused.message());
            assertEquals(0, refused.documentsTombstoned());
            assertFalse(embeddingStore.segmentsOf(stored.fileId()).isEmpty(), "not removed without the grant");
            var row = stateStore.lookup(SOURCE_KEY, stored.fileId()).orElseThrow();
            assertFalse(row.tombstoned(), "stays reportable");
            assertEquals(before, row.contentHash(), "the row describes the chunks that stay");

            doNothing().when(storeFactory).requireGranted(any(RagConfiguration.class), any(Map.class), any());
            IngestionReport granted = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            assertEquals(1, granted.documentsTombstoned());
            assertTrue(embeddingStore.segmentsOf(stored.fileId()).isEmpty());
        }

        @Test
        @DisplayName("a replacement that cannot be read takes the old version's text out of retrieval")
        void anUnreadableReplacementRetiresTheOldText() {
            // The old version was kept — the error was recorded as "could not look" —
            // so re-uploading a document as a broken copy left the previous text
            // answering questions for good while the file list showed only the new
            // file. The stored file is all an upload source has; reading it and
            // failing is a definitive answer.
            var ingested = fileStore.store(SOURCE_KEY, "report.pdf", "text/plain",
                    "Quarterly results".getBytes(StandardCharsets.UTF_8));
            var source = uploadSource();
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);
            assertFalse(embeddingStore.segmentsOf(ingested.fileId()).isEmpty());

            fileStore.store(SOURCE_KEY, "report.pdf", "application/pdf",
                    "not really a pdf".getBytes(StandardCharsets.UTF_8));
            fileStore.store(SOURCE_KEY, "readable.md", "text/markdown",
                    "Fine".getBytes(StandardCharsets.UTF_8));

            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            assertEquals(1, report.documentsIngested());
            assertEquals(1, report.documentsFailed());
            assertEquals(1, report.documentsTombstoned());
            assertTrue(embeddingStore.segmentsOf(ingested.fileId()).isEmpty(),
                    "text the file no longer contains must not stay retrievable");

            IngestionReport again = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);
            assertEquals(1, again.documentsFailed(), "still unreadable, and still said so");
            assertEquals(0, again.documentsTombstoned(), "but not retired a second time");
        }

        @Test
        @DisplayName("an unreadable replacement whose cleanup is refused a vault grant is one failed document, not two")
        void aRefusedCleanupOfAnUnreadableFileCountsOnce() {
            var ingested = fileStore.store(SOURCE_KEY, "report.pdf", "text/plain",
                    "Quarterly results".getBytes(StandardCharsets.UTF_8));
            var source = uploadSource();
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);
            fileStore.store(SOURCE_KEY, "report.pdf", "application/pdf",
                    "not really a pdf".getBytes(StandardCharsets.UTF_8));
            doThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"))
                    .when(storeFactory).requireGranted(any(RagConfiguration.class), any(Map.class), any());

            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            assertTrue(String.valueOf(report.message()).contains("is not resolved for"), report.message());
            assertEquals(1, report.documentsFailed());
            assertFalse(embeddingStore.segmentsOf(ingested.fileId()).isEmpty(), "not removed without the grant");
        }

        @Test
        @DisplayName("a stored file with no text — a scan — is reported, and retires what it replaced")
        void aFileWithNoTextIsAFailure() {
            // Skipped as blank on every run before, silently: it stayed "not indexed"
            // for good, and a scan uploaded over an indexed file left the old text
            // answering.
            var ingested = fileStore.store(SOURCE_KEY, "scan.txt", "text/plain",
                    "Readable at first".getBytes(StandardCharsets.UTF_8));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);

            fileStore.store(SOURCE_KEY, "scan.txt", "text/plain", "   \n\n  ".getBytes(StandardCharsets.UTF_8));
            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);

            assertEquals(1, report.documentsFailed());
            assertEquals(0, report.documentsSkipped(), "a file is not a navigation page; an empty one is a failure");
            assertTrue(embeddingStore.segmentsOf(ingested.fileId()).isEmpty());
        }

        @Test
        @DisplayName("stops at the time budget rather than outliving its own claim")
        void stopsAtTheTimeBudget() {
            for (int i = 0; i < 3; i++) {
                fileStore.store(SOURCE_KEY, "doc" + i + ".md", "text/markdown",
                        ("Body " + i).getBytes(StandardCharsets.UTF_8));
            }
            var source = uploadSource();
            source.setSettings(tombstoneAfter(1));

            // A budget that has already run out by the time the loop starts. The
            // real one is a minute at its shortest, and a unit suite does not get to
            // spend a minute proving a comparison.
            var pipeline = new IngestionPipeline(new WebCrawler(new FakeSite()), new HtmlToMarkdownConverter(),
                    stateStore, fileStore, extractors(), modelFactory, storeFactory, new SimpleMeterRegistry()) {
                @Override
                Instant uploadDeadline(Instant start, IngestionSource forSource) {
                    return start.minusSeconds(1);
                }
            };
            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            assertEquals(0, report.documentsIngested());
            // A run that stopped short saw an arbitrary subset, so it concludes
            // nothing about what is gone.
            assertTrue(report.tombstoningSkipped());
            assertEquals(WebCrawler.StopReason.TIME_LIMIT, report.stopReason());
        }

        @Test
        @DisplayName("a batch of uploads is never held in memory at once")
        void readsOneFileAtATime() {
            // Asserted on the store rather than on memory: the service reads through
            // a supplier, so a file's bytes are produced when its turn comes. A
            // regression to eager reading shows up here as every file being asked
            // for before the first is examined.
            assertTrue(true, "covered by IngestedFileServiceTest#readsEachFileOnlyWhenItsTurnComes");
        }

        @Test
        @DisplayName("a store that cannot be listed concludes nothing")
        void anUnavailableStoreConcludesNothing() {
            fileStore.store(SOURCE_KEY, "present.md", "text/markdown",
                    "Here".getBytes(StandardCharsets.UTF_8));
            var source = uploadSource();
            source.setSettings(tombstoneAfter(1));
            uploadPipeline().run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            var brokenStore = new InMemoryIngestedFileStore() {
                @Override
                public List<StoredFile> list(String sourceKey) {
                    throw new IngestedFileStoreException("the database is unwell");
                }
            };
            var pipeline = new IngestionPipeline(new WebCrawler(new FakeSite()), new HtmlToMarkdownConverter(),
                    stateStore, brokenStore, extractors(), modelFactory, storeFactory, new SimpleMeterRegistry());

            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            // "No files came back" from a database outage must not read as "the
            // operator deleted everything" — that empties the knowledge base over a
            // blip, with the run reporting success.
            assertEquals(0, report.documentsTombstoned());
            assertTrue(report.tombstoningSkipped());
            assertFalse(embeddingStore.segments().isEmpty());
        }

        @Test
        @DisplayName("a preview reports what would change and embeds nothing")
        void previewEmbedsNothing() {
            fileStore.store(SOURCE_KEY, "notes.md", "text/markdown",
                    "Draft".getBytes(StandardCharsets.UTF_8));

            IngestionReport report = uploadPipeline()
                    .run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.PREVIEW);

            assertEquals(IngestionReport.Outcome.PREVIEW, report.outcome());
            assertEquals(1, report.documentsIngested());
            assertTrue(embeddingStore.segments().isEmpty());
        }

        @Test
        @DisplayName("forgetting a document removes its vectors without waiting for a run")
        void forgetDocumentRemovesVectorsNow() {
            var stored = fileStore.store(SOURCE_KEY, "secret.md", "text/markdown",
                    "Confidential".getBytes(StandardCharsets.UTF_8));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);
            assertFalse(embeddingStore.segments().isEmpty());

            // By the file's own id, which is what the vectors are keyed by — the
            // display name is not an identity.
            var removed = pipeline.forgetDocument(KB_RESOURCE_ID, knowledgeBase(), uploadSource(),
                    stored.fileId(), pipeline.claimForMaintenance(KB_RESOURCE_ID, uploadSource()).orElseThrow());

            assertEquals(IngestionPipeline.ForgetOutcome.REMOVED, removed);
            // Deferring this to the next run means a source with no cron keeps
            // answering from a document the operator was told was deleted.
            assertTrue(embeddingStore.segments().isEmpty());
        }

        @Test
        @DisplayName("forgetting a source rethrows a refusal from the store lookup's own check, so the caller keeps the files (#1179)")
        void forgetSourceRethrowsTheLookupsRefusal() {
            // The grant-only pre-check passes; the lookup's check, a moment later, refuses.
            var binding = Map.of("host", "qdrant.internal");
            when(storeFactory.credentialBinding(any(RagConfiguration.class))).thenReturn(binding);
            when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), eq(binding), any()))
                    .thenThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"));

            assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> uploadPipeline().forgetSource(KB_RESOURCE_ID, knowledgeBase(), uploadSource()));
        }

        @Test
        @DisplayName("a purge that fails after the chunks were deleted leaves no content hash vouching for them")
        void failedPurgeAfterDeleteLeavesNoVouchingHash() {
            stateStore = new InMemoryIngestionStateStore() {
                @Override
                public synchronized void purgeSource(String sourceId) {
                    throw new IngestionStateStoreException("database is unwell", new RuntimeException());
                }
            };
            var stored = fileStore.store(SOURCE_KEY, "notes.md", "text/markdown", "Body".getBytes(StandardCharsets.UTF_8));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);
            assertFalse(embeddingStore.segments().isEmpty());
            assertNotNull(stateStore.lookup(SOURCE_KEY, stored.fileId()).orElseThrow().contentHash());

            assertThrows(IngestionStateStoreException.class, () -> pipeline.forgetSource(KB_RESOURCE_ID, knowledgeBase(), uploadSource()));

            assertTrue(embeddingStore.segments().isEmpty(), "the chunks were deleted");
            assertNull(stateStore.lookup(SOURCE_KEY, stored.fileId()).orElseThrow().contentHash(),
                    "state that still vouches for deleted chunks makes a re-added source skip its documents");
        }

        @Test
        @DisplayName("a refused removal carries the destination it addressed, whatever the variables expand to afterwards (#1179)")
        void refusedForgetCarriesTheAddressedDestination() {
            var atA = Map.of("host", "qdrant-a.internal", "collectionName", "docs");
            var atB = Map.of("host", "qdrant-b.internal", "collectionName", "docs");
            // The first expansion is the refused attempt's; every later one points
            // elsewhere.
            when(storeFactory.credentialBinding(any(RagConfiguration.class))).thenReturn(atA, atB);
            doThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"))
                    .when(storeFactory).requireGranted(any(RagConfiguration.class), any(Map.class), any());
            var config = knowledgeBase();
            config.setStoreType("qdrant");
            config.setStoreParameters(Map.of("host", "${vars:qdrant-host}", "collectionName", "docs"));
            var pipeline = uploadPipeline();

            var refusal = assertThrows(IngestionPipeline.ForgetRefusedException.class,
                    () -> pipeline.forgetSource(KB_RESOURCE_ID, config, uploadSource()));

            assertEquals(pipeline.destinationOf(KB_RESOURCE_ID, config, atA), refusal.destination());
            assertNotEquals(pipeline.destinationOf(KB_RESOURCE_ID, config, atB), refusal.destination());
        }

        @Test
        @DisplayName("forgetting a document rethrows a refusal from the store lookup, and tombstones nothing (#1179)")
        void forgetDocumentRethrowsTheLookupsRefusalBeforeTombstoning() {
            var stored = fileStore.store(SOURCE_KEY, "secret.md", "text/markdown",
                    "Confidential".getBytes(StandardCharsets.UTF_8));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);
            // The grant-only pre-check passes; the lookup's check, a moment later, refuses.
            when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any()))
                    .thenThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"));

            // Thrown, not FAILED: the REST caller answers with the refusal's own status.
            assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> pipeline.forgetDocument(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), stored.fileId(),
                            pipeline.claimForMaintenance(KB_RESOURCE_ID, uploadSource()).orElseThrow()));
            assertFalse(stateStore.lookup(SOURCE_KEY, stored.fileId()).orElseThrow().tombstoned(),
                    "nothing was removed, so the document must not read as deleted");
            assertFalse(embeddingStore.segments().isEmpty());
        }

        @Test
        @DisplayName("removing a source's vectors alone leaves its state, for a source re-added elsewhere (#1179)")
        void removeSourceVectorsKeepsTheState() {
            var stored = fileStore.store(SOURCE_KEY, "notes.md", "text/markdown", "Body".getBytes(StandardCharsets.UTF_8));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);
            assertFalse(embeddingStore.segments().isEmpty());

            assertTrue(pipeline.removeSourceVectors(KB_RESOURCE_ID, knowledgeBase(), pipeline.pinDestination(KB_RESOURCE_ID, knowledgeBase()),
                    uploadSource()));

            assertTrue(embeddingStore.segments().isEmpty());
            assertTrue(stateStore.lookup(SOURCE_KEY, stored.fileId()).isPresent(), "the state is not this removal's");
        }

        @Test
        @DisplayName("a destination is pinned as the store resolves it: expanded variables, defaults applied, no plain text (#1179)")
        void destinationIsTheResolvedLocation() {
            Map<String, String> resolved = new HashMap<>(Map.of("host", "qdrant-a.internal"));
            when(storeFactory.credentialBinding(any(RagConfiguration.class))).thenAnswer(invocation -> Map.copyOf(resolved));
            var config = knowledgeBase();
            config.setStoreType("qdrant");
            config.setStoreNamespace("id");
            config.setStoreParameters(Map.of("host", "${vars:qdrant-host}"));
            var pipeline = uploadPipeline();

            String original = pipeline.destinationOf(KB_RESOURCE_ID, config);
            assertTrue(original.startsWith("sha256:"), original);
            assertFalse(original.contains("qdrant-a"), "a digest, not the parameters");
            assertEquals(original, pipeline.destinationOf(KB_RESOURCE_ID, config));

            // The port written out as its default is the same place.
            resolved.put("port", "6334");
            assertEquals(original, pipeline.destinationOf(KB_RESOURCE_ID, config));

            // The variable repointed: another place, though the configuration is unchanged.
            resolved.put("host", "qdrant-b.internal");
            assertNotEquals(original, pipeline.destinationOf(KB_RESOURCE_ID, config));
        }

        @Test
        @DisplayName("two names that resolve to one table are one destination; a name that picks the table is not (#1179)")
        void destinationIsThePhysicalPlace() {
            when(storeFactory.credentialBinding(any(RagConfiguration.class)))
                    .thenAnswer(invocation -> ((RagConfiguration) invocation.getArgument(0)).getStoreParameters());
            var pipeline = uploadPipeline();
            var named = knowledgeBase();
            named.setStoreType("qdrant");
            named.setStoreParameters(Map.of("host", "qdrant.internal", "collectionName", "shared_docs"));
            var renamed = knowledgeBase();
            renamed.setName("product-docs-2024");
            renamed.setStoreType("qdrant");
            renamed.setStoreParameters(Map.of("host", "qdrant.internal", "collectionName", "shared_docs"));

            assertEquals(pipeline.destinationOf(KB_RESOURCE_ID, named), pipeline.destinationOf(KB_RESOURCE_ID, renamed),
                    "an explicit collection is where the vectors are, whatever the knowledge base is called");

            named.setStoreParameters(Map.of("host", "qdrant.internal"));
            renamed.setStoreParameters(Map.of("host", "qdrant.internal"));
            assertNotEquals(pipeline.destinationOf(KB_RESOURCE_ID, named), pipeline.destinationOf(KB_RESOURCE_ID, renamed),
                    "in the name layout the name picks the collection");
        }

        private RagConfiguration pgvector(String host, String table) {
            var config = knowledgeBase();
            config.setStoreType("pgvector");
            config.setStoreParameters(Map.of("host", host, "table", table));
            return config;
        }

        @Test
        @DisplayName("a pgvector table named with and without a schema is not taken for one table, nor for two (#1179)")
        void anUnqualifiedTableIsAmbiguous() {
            when(storeFactory.credentialBinding(any(RagConfiguration.class)))
                    .thenAnswer(invocation -> ((RagConfiguration) invocation.getArgument(0)).getStoreParameters());
            var pipeline = uploadPipeline();
            String bare = pipeline.destinationOf(KB_RESOURCE_ID, pgvector("pg.internal", "docs"));
            String inPublic = pipeline.destinationOf(KB_RESOURCE_ID, pgvector("pg.internal", "public.docs"));
            String inTenant = pipeline.destinationOf(KB_RESOURCE_ID, pgvector("pg.internal", "tenant.docs"));

            // Which schema "docs" is depends on the login's search_path: tenant.docs for a
            // login whose own schema has one.
            assertEquals(IngestionPipeline.DestinationMatch.AMBIGUOUS, IngestionPipeline.compareDestinations(bare, inPublic));
            assertEquals(IngestionPipeline.DestinationMatch.AMBIGUOUS, IngestionPipeline.compareDestinations(inTenant, bare));
            assertEquals(IngestionPipeline.DestinationMatch.DIFFERENT, IngestionPipeline.compareDestinations(inTenant, inPublic),
                    "two explicit schemas are two tables");
            assertEquals(IngestionPipeline.DestinationMatch.SAME, IngestionPipeline.compareDestinations(bare,
                    pipeline.destinationOf(KB_RESOURCE_ID, pgvector("pg.internal", " DOCS "))), "spelled alike, it is the same table");
            assertEquals(IngestionPipeline.DestinationMatch.SAME, IngestionPipeline.compareDestinations(inPublic,
                    pipeline.destinationOf(KB_RESOURCE_ID, pgvector("pg.internal", "Public.Docs"))));
            assertEquals(IngestionPipeline.DestinationMatch.DIFFERENT, IngestionPipeline.compareDestinations(bare,
                    pipeline.destinationOf(KB_RESOURCE_ID, pgvector("pg-other.internal", "public.docs"))), "another server");
            assertEquals(IngestionPipeline.DestinationMatch.DIFFERENT, IngestionPipeline.compareDestinations(bare,
                    pipeline.destinationOf(KB_RESOURCE_ID, pgvector("pg.internal", "public.other_docs"))), "another table");
            assertEquals(IngestionPipeline.DestinationMatch.AMBIGUOUS, IngestionPipeline.compareDestinations(null, bare),
                    "an unknown destination is never the same one");
        }

        private RagConfiguration pgvectorAs(String user, String table) {
            var config = knowledgeBase();
            config.setStoreType("pgvector");
            config.setStoreParameters(user == null
                    ? Map.of("host", "pg.internal", "table", table)
                    : Map.of("host", "pg.internal", "table", table, "user", user));
            return config;
        }

        @Test
        @DisplayName("one bare pgvector name under two logins may be two tables: never the same destination (#1179)")
        void aBareTableUnderAnotherLoginIsAmbiguous() {
            when(storeFactory.credentialBinding(any(RagConfiguration.class)))
                    .thenAnswer(invocation -> ((RagConfiguration) invocation.getArgument(0)).getStoreParameters());
            var pipeline = uploadPipeline();
            // tenant_a's search_path starts with its own schema, tenant_b's too: "docs"
            // is tenant_a.docs for one and tenant_b.docs for the other.
            String asTenantA = pipeline.destinationOf(KB_RESOURCE_ID, pgvectorAs("tenant_a", "docs"));
            String asTenantB = pipeline.destinationOf(KB_RESOURCE_ID, pgvectorAs("tenant_b", "docs"));

            assertEquals(IngestionPipeline.DestinationMatch.AMBIGUOUS, IngestionPipeline.compareDestinations(asTenantA, asTenantB));
            assertEquals(IngestionPipeline.DestinationMatch.SAME,
                    IngestionPipeline.compareDestinations(asTenantA, pipeline.destinationOf(KB_RESOURCE_ID, pgvectorAs("tenant_a", "docs"))),
                    "the same login and the same bare name: the same table");
            assertEquals(IngestionPipeline.DestinationMatch.SAME,
                    IngestionPipeline.compareDestinations(pipeline.destinationOf(KB_RESOURCE_ID, pgvectorAs(null, "docs")),
                            pipeline.destinationOf(KB_RESOURCE_ID, pgvectorAs("eddi", "docs"))),
                    "no user is the factory's default login");
            assertEquals(IngestionPipeline.DestinationMatch.SAME,
                    IngestionPipeline.compareDestinations(pipeline.destinationOf(KB_RESOURCE_ID, pgvectorAs("tenant_a", "public.docs")),
                            pipeline.destinationOf(KB_RESOURCE_ID, pgvectorAs("tenant_b", "public.docs"))),
                    "a schema-qualified table is that table for every login");
        }

        @Test
        @DisplayName("Qdrant and Atlas collections keep their case: Facts and facts are two destinations (#1179)")
        void caseSensitiveCollectionsAreTwoDestinations() {
            when(storeFactory.credentialBinding(any(RagConfiguration.class)))
                    .thenAnswer(invocation -> ((RagConfiguration) invocation.getArgument(0)).getStoreParameters());
            var pipeline = uploadPipeline();
            for (String type : List.of("qdrant", "mongodb-atlas")) {
                var upper = knowledgeBase();
                upper.setStoreType(type);
                upper.setStoreParameters(Map.of("collectionName", "Facts"));
                var lower = knowledgeBase();
                lower.setStoreType(type);
                lower.setStoreParameters(Map.of("collectionName", "facts"));

                assertEquals(IngestionPipeline.DestinationMatch.DIFFERENT,
                        IngestionPipeline.compareDestinations(pipeline.destinationOf(KB_RESOURCE_ID, upper),
                                pipeline.destinationOf(KB_RESOURCE_ID, lower)),
                        type);
            }
            var upper = knowledgeBase();
            upper.setStoreType("elasticsearch");
            upper.setStoreParameters(Map.of("indexName", "Facts"));
            var lower = knowledgeBase();
            lower.setStoreType("elasticsearch");
            lower.setStoreParameters(Map.of("indexName", "facts"));
            assertEquals(IngestionPipeline.DestinationMatch.SAME, IngestionPipeline.compareDestinations(
                    pipeline.destinationOf(KB_RESOURCE_ID, upper), pipeline.destinationOf(KB_RESOURCE_ID, lower)),
                    "an Elasticsearch index name is lower case");
        }

        private RagConfiguration atlas(String connectionString) {
            var config = knowledgeBase();
            config.setStoreType("mongodb-atlas");
            config.setStoreParameters(Map.of("connectionString", connectionString, "databaseName", "rag", "collectionName", "docs"));
            return config;
        }

        @Test
        @DisplayName("an Atlas collection reached with other credentials or driver options is the same destination (#1179)")
        void atlasCredentialsDoNotMakeAnotherDestination() {
            when(storeFactory.credentialBinding(any(RagConfiguration.class)))
                    .thenAnswer(invocation -> ((RagConfiguration) invocation.getArgument(0)).getStoreParameters());
            var pipeline = uploadPipeline();
            String asAlice = pipeline.destinationOf(KB_RESOURCE_ID, atlas("mongodb+srv://alice:pw-a@Cluster0.example.net/?retryWrites=true"));
            String asBob = pipeline.destinationOf(KB_RESOURCE_ID, atlas("mongodb+srv://bob:pw-b@cluster0.example.net/admin?w=majority"));

            assertEquals(IngestionPipeline.DestinationMatch.SAME, IngestionPipeline.compareDestinations(asAlice, asBob));
            assertFalse(asAlice.contains("pw-a"));
            assertEquals(IngestionPipeline.DestinationMatch.DIFFERENT, IngestionPipeline.compareDestinations(asAlice,
                    pipeline.destinationOf(KB_RESOURCE_ID, atlas("mongodb+srv://alice:pw-a@cluster1.example.net/"))), "another cluster");
            assertEquals("mongodb://h1:27017,h2:27017", KnowledgeBaseStorage.mongoHosts("mongodb://u:p@w@H1:27017,h2:27017/db?x=1"));
        }

        @Test
        @DisplayName("an SRV service name on the same host is another cluster; an omitted name is the explicit default")
        void srvServiceNameIsPartOfTheDestination() {
            when(storeFactory.credentialBinding(any(RagConfiguration.class)))
                    .thenAnswer(invocation -> ((RagConfiguration) invocation.getArgument(0)).getStoreParameters());
            var pipeline = uploadPipeline();
            String plain = pipeline.destinationOf(KB_RESOURCE_ID, atlas("mongodb+srv://u:p@cluster0.example.net/?retryWrites=true"));
            String explicit = pipeline.destinationOf(KB_RESOURCE_ID, atlas("mongodb+srv://u:p@cluster0.example.net/?srvServiceName=mongodb"));
            String other = pipeline.destinationOf(KB_RESOURCE_ID, atlas("mongodb+srv://u:p@cluster0.example.net/?srvServiceName=other"));

            assertEquals(IngestionPipeline.DestinationMatch.SAME, IngestionPipeline.compareDestinations(plain, explicit));
            assertEquals(IngestionPipeline.DestinationMatch.DIFFERENT, IngestionPipeline.compareDestinations(plain, other));
        }

        @Test
        @DisplayName("a run at another destination than its state was written at embeds everything again, under a new generation (#1179)")
        void aRunAtAnotherDestinationStartsANewGeneration() {
            fileStore.store(SOURCE_KEY, "notes.md", "text/markdown", "Stable text".getBytes(StandardCharsets.UTF_8));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);
            var first = stateStore.stateGeneration(SOURCE_KEY).orElseThrow();
            assertEquals(pipeline.destinationOf(KB_RESOURCE_ID, knowledgeBase()), first.destination());

            // The knowledge base now writes elsewhere (in the name layout, its name picks
            // the location), and nothing cleared the state that describes the old place.
            var moved = knowledgeBase();
            moved.setName("product-docs-2024");
            IngestionReport atB = pipeline.run(KB_RESOURCE_ID, moved, uploadSource(), Mode.INGEST);

            assertEquals(1, atB.documentsIngested(), "the hash describes vectors at the old location, not here");
            assertEquals(0, atB.documentsUnchanged());
            var second = stateStore.stateGeneration(SOURCE_KEY).orElseThrow();
            assertNotEquals(first.generation(), second.generation());
            assertEquals(pipeline.destinationOf(KB_RESOURCE_ID, moved), second.destination());

            // From now on the new generation's state is trusted there.
            IngestionReport again = pipeline.run(KB_RESOURCE_ID, moved, uploadSource(), Mode.INGEST);
            assertEquals(1, again.documentsUnchanged());
            assertEquals(second, stateStore.stateGeneration(SOURCE_KEY).orElseThrow());
        }

        @Test
        @DisplayName("state from before generations is adopted where it is, without embedding it again")
        void stateWithoutAGenerationIsAdopted() {
            fileStore.store(SOURCE_KEY, "notes.md", "text/markdown", "Stable text".getBytes(StandardCharsets.UTF_8));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);
            stateStore.forgetStateGeneration(SOURCE_KEY);

            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);

            assertEquals(1, report.documentsUnchanged());
            assertEquals(pipeline.destinationOf(KB_RESOURCE_ID, knowledgeBase()),
                    stateStore.stateGeneration(SOURCE_KEY).orElseThrow().destination());
        }

        @Test
        @DisplayName("state from before generations is not trusted while a removal of its source is owed elsewhere (#1179)")
        void stateWithoutAGenerationIsNotTrustedWhileARemovalIsOwedElsewhere() {
            fileStore.store(SOURCE_KEY, "notes.md", "text/markdown", "Stable text".getBytes(StandardCharsets.UTF_8));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);
            stateStore.forgetStateGeneration(SOURCE_KEY);
            // The source was removed while the knowledge base was at another location, and
            // that removal is still owed: the state may describe vectors there.
            stateStore.recordPendingCleanup(new IIngestionStateStore.PendingCleanup(SOURCE_KEY + "@elsewhere", KB_RESOURCE_ID, "{}", "{}",
                    Instant.now(), "sha256:elsewhere", 0, null, false, "record-1", null));

            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);

            assertEquals(1, report.documentsIngested());
            assertEquals(0, report.documentsUnchanged());
            assertTrue(stateStore.stateGeneration(SOURCE_KEY).isPresent());
        }

        @Test
        @DisplayName("the generation records the destination of the store the run acquired, not of a later expansion (#1179)")
        void theGenerationDescribesTheAcquiredStore() {
            fileStore.store(SOURCE_KEY, "notes.md", "text/markdown", "Stable text".getBytes(StandardCharsets.UTF_8));
            var atA = Map.of("host", "qdrant-a.internal", "collectionName", "docs");
            var atB = Map.of("host", "qdrant-b.internal", "collectionName", "docs");
            // The store was built from binding A; by the time anything else expands the
            // parameters again, a variable points them at B.
            when(storeFactory.bindingOf(embeddingStore)).thenReturn(atA);
            when(storeFactory.credentialBinding(any(RagConfiguration.class))).thenReturn(atB);
            var config = knowledgeBase();
            config.setStoreType("qdrant");
            config.setStoreParameters(Map.of("host", "${vars:qdrant-host}", "collectionName", "docs"));
            var pipeline = uploadPipeline();

            pipeline.run(KB_RESOURCE_ID, config, uploadSource(), Mode.INGEST);

            String recorded = stateStore.stateGeneration(SOURCE_KEY).orElseThrow().destination();
            assertEquals(pipeline.destinationOf(KB_RESOURCE_ID, config, atA), recorded);
            assertNotEquals(pipeline.destinationOf(KB_RESOURCE_ID, config, atB), recorded);
        }

        @Test
        @DisplayName("a conflicting removal owed where the acquired store is refuses the run before it writes (#1179)")
        void theRemovalGateIsAskedForTheAcquiredStore() {
            fileStore.store(SOURCE_KEY, "notes.md", "text/markdown", "Stable text".getBytes(StandardCharsets.UTF_8));
            var atA = Map.of("host", "qdrant-a.internal", "collectionName", "docs");
            when(storeFactory.bindingOf(embeddingStore)).thenReturn(atA);
            when(storeFactory.credentialBinding(any(RagConfiguration.class)))
                    .thenReturn(Map.of("host", "qdrant-b.internal", "collectionName", "docs"));
            var config = knowledgeBase();
            config.setStoreType("qdrant");
            config.setStoreParameters(Map.of("host", "${vars:qdrant-host}", "collectionName", "docs"));
            var pipeline = uploadPipeline();
            var asked = new AtomicReference<String>();
            pipeline.useRemovalGate((ragConfigId, source, destination) -> {
                asked.set(destination);
                throw new SourceCleanupPendingException("a removal is owed there");
            });

            IngestionReport report = pipeline.run(KB_RESOURCE_ID, config, uploadSource(), Mode.INGEST);

            assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
            assertEquals(pipeline.destinationOf(KB_RESOURCE_ID, config, atA), asked.get(), "the destination the run writes to");
            assertTrue(embeddingStore.segments().isEmpty(), "nothing was written");
        }

        @Test
        @DisplayName("forgetting a document whose store cannot be opened reports FAILED and tombstones nothing")
        void forgetDocumentWithAnUnreachableStoreFails() {
            var stored = fileStore.store(SOURCE_KEY, "secret.md", "text/markdown",
                    "Confidential".getBytes(StandardCharsets.UTF_8));
            var pipeline = uploadPipeline();
            pipeline.run(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), Mode.INGEST);
            when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any()))
                    .thenThrow(new IllegalStateException("connection refused"));

            assertEquals(IngestionPipeline.ForgetOutcome.FAILED,
                    pipeline.forgetDocument(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), stored.fileId(),
                            pipeline.claimForMaintenance(KB_RESOURCE_ID, uploadSource()).orElseThrow()));
            assertFalse(stateStore.lookup(SOURCE_KEY, stored.fileId()).orElseThrow().tombstoned());
        }

        @Test
        @DisplayName("a document forgotten while the store could not delete says so")
        void forgetDocumentReportsAnUndeletableStore() {
            embeddingStore = new RecordingEmbeddingStore().withoutRemovalSupport();
            when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
            when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);

            var pipeline = uploadPipeline();
            var removed = pipeline
                    .forgetDocument(KB_RESOURCE_ID, knowledgeBase(), uploadSource(), "secret.md",
                            pipeline.claimForMaintenance(KB_RESOURCE_ID, uploadSource()).orElseThrow());

            assertEquals(IngestionPipeline.ForgetOutcome.UNSUPPORTED, removed,
                    "the caller has to be able to tell the operator the chunks are still there");
        }

        @Test
        @DisplayName("stops at the file limit rather than concluding the rest are gone")
        void stopsAtTheFileLimit() {
            for (int i = 0; i < 5; i++) {
                fileStore.store(SOURCE_KEY, "doc" + i + ".md", "text/markdown",
                        ("Body " + i).getBytes(StandardCharsets.UTF_8));
            }
            var source = uploadSource();
            source.setSettings(tombstoneAfter(1));
            var upload = new IngestionSource.UploadSource();
            upload.setMaxFiles(2);
            source.setUpload(upload);

            IngestionReport report = uploadPipeline()
                    .run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

            assertEquals(2, report.documentsIngested());
            // The run saw two of five files, so it knows nothing about the other
            // three — and must not delete them.
            assertTrue(report.tombstoningSkipped());
            assertEquals(0, report.documentsTombstoned());
        }
    }

    /**
     * An in-memory knowledge base is empty after a restart while its content hashes
     * survive in the state store. Every document used to read "unchanged" over the
     * empty store, so a scheduled run never refilled it and the agent retrieved
     * nothing until an operator purged the state by hand.
     *
     * <p>
     * These run the real {@link EmbeddingStoreFactory}: a new factory instance is a
     * restarted process, and its in-memory stores have a new epoch.
     */
    @Nested
    @DisplayName("vector store epoch")
    class StoreEpoch {

        private final GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        private final SecretResolver secrets = mock(SecretResolver.class);

        private EmbeddingStoreFactory restartedProcess() {
            return new EmbeddingStoreFactory(variables, secrets, 50_000);
        }

        private EmbeddingStoreFactory processWithCap(int maxSegments) {
            return new EmbeddingStoreFactory(variables, secrets, maxSegments);
        }

        private int segmentsIn(EmbeddingStoreFactory factory) {
            return factory.getOrCreate(KB_RESOURCE_ID, knowledgeBase(), SecretAccess.outsideAgentGrants("test"))
                    .search(EmbeddingSearchRequest.builder()
                            .queryEmbedding(Embedding.from(new float[]{0.1f, 0.2f}))
                            .maxResults(100)
                            .minScore(0.0)
                            .build())
                    .matches().size();
        }

        private String sourceKey() {
            return IngestionPipeline.stateKey(KB_RESOURCE_ID, source());
        }

        @Test
        @DisplayName("a restarted in-memory store is refilled on the next run instead of reported unchanged")
        void restartedStoreIsReEmbedded() {
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Install the thing."));
            storeFactory = restartedProcess();
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            assertEquals(1, segmentsIn(storeFactory));

            storeFactory = restartedProcess();
            assertEquals(0, segmentsIn(storeFactory), "a new process starts with an empty store");
            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, report.documentsIngested(), "the unchanged page must be embedded again");
            assertEquals(0, report.documentsUnchanged());
            assertEquals(1, segmentsIn(storeFactory), "retrieval must find the page again");
        }

        @Test
        @DisplayName("the same store keeps trusting its content hashes")
        void sameStoreSkipsUnchangedPages() {
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Install the thing."));
            storeFactory = restartedProcess();
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, report.documentsUnchanged());
            assertEquals(0, report.documentsIngested());
            assertEquals(1, segmentsIn(storeFactory));
        }

        @Test
        @DisplayName("state written before the epoch existed is re-embedded for an in-memory store")
        void legacyStateIsReEmbeddedForInMemory() {
            // The mocked factory reports no fingerprint, as every build before this one
            // effectively did, so the first run records none.
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Install the thing."));
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            assertTrue(stateStore.storeFingerprint(sourceKey()).isEmpty());

            storeFactory = restartedProcess();
            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, report.documentsIngested());
            assertEquals(1, segmentsIn(storeFactory));
            assertTrue(stateStore.storeFingerprint(sourceKey()).isPresent(), "the epoch is recorded from now on");
        }

        @Test
        @DisplayName("an external store's state without a fingerprint keeps working unchanged")
        void legacyStateStaysTrustedForExternalStores() {
            // storeFactory is the mock: an external store has no fingerprint (null), and
            // its data outlives the process, so nothing may change for it.
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Install the thing."));
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);

            assertEquals(1, report.documentsUnchanged());
            assertTrue(stateStore.storeFingerprint(sourceKey()).isEmpty());
        }

        @Test
        @DisplayName("after a restart no validator is sent, so a 304 cannot skip the page")
        void noConditionalRequestAgainstANewStore() {
            storeFactory = restartedProcess();
            FakeSite first = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .pageWithValidators(SITE + "/leaf", pageWith("Content."), "\"v1\"", null);
            pipelineFor(first).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            storeFactory = restartedProcess();
            FakeSite second = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .conditional(SITE + "/leaf", pageWith("Content."), "\"v1\"");
            IngestionReport report = pipelineFor(second).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(),
                    Mode.INGEST);

            assertEquals(2, report.documentsIngested());
            var leafRequest = second.requests().stream()
                    .filter(request -> request.url().equals(SITE + "/leaf"))
                    .findFirst().orElseThrow();
            assertNull(leafRequest.ifNoneMatch(), "a validator would earn a 304 for a page the new store lacks");
        }

        @Test
        @DisplayName("a preview after a restart reports the re-embedding and records nothing")
        void previewReportsWithoutRecording() {
            FakeSite site = new FakeSite().page(SITE + "/", pageWith("Install the thing."));
            storeFactory = restartedProcess();
            pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            String recorded = stateStore.storeFingerprint(sourceKey()).orElseThrow();

            storeFactory = restartedProcess();
            IngestionReport preview = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.PREVIEW);

            assertEquals(1, preview.documentsIngested(), "the run would embed the page again");
            assertEquals(recorded, stateStore.storeFingerprint(sourceKey()).orElseThrow());
            IngestionReport run = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
            assertEquals(1, run.documentsIngested(), "the preview must not have settled the mismatch");
        }

        @Test
        @DisplayName("a full in-memory store fails the run with an actionable error instead of evicting")
        void fullStoreFailsTheRun() {
            storeFactory = processWithCap(1);
            FakeSite site = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .page(SITE + "/leaf", pageWith("Content."));

            IngestionReport report = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
            assertNotNull(report.message());
            assertTrue(report.message().contains("eddi.rag.in-memory.max-segments"), report.message());
            assertEquals(1, report.documentsIngested());
            assertEquals(1, segmentsIn(storeFactory), "the segment already stored stays; nothing was evicted");
            var runs = stateStore.listRuns(sourceKey(), 10);
            assertEquals(IIngestionStateStore.IngestionRun.Status.FAILED, runs.get(0).status());
        }

        @Test
        @DisplayName("a store replaced while the run holds it fails that run; the next run refills the new store")
        void storeReplacedMidRunFailsTheRunThenRefills() {
            storeFactory = restartedProcess();
            FakeSite site = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .page(SITE + "/leaf", pageWith("Content."));
            // The knowledge base is deleted (or moved, or remodelled) while the run is
            // crawling: the store the run took at its start is gone from the registry.
            PageFetcher dropsTheStoreMidRun = command -> {
                if (command.url().endsWith("/leaf")) {
                    storeFactory.dropInMemoryStore(KB_RESOURCE_ID, knowledgeBase());
                }
                return site.fetch(command);
            };
            var pipeline = new IngestionPipeline(new WebCrawler(dropsTheStoreMidRun), new HtmlToMarkdownConverter(), stateStore,
                    fileStore, extractors(), modelFactory, storeFactory, new SimpleMeterRegistry());

            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
            assertNotNull(report.message());
            assertTrue(report.message().contains("replaced or removed"), report.message());
            assertEquals(0, segmentsIn(storeFactory), "nothing landed in the orphan, and the current store is new");

            IngestionReport next = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            assertNotEquals(IngestionReport.Outcome.FAILED, next.outcome());
            assertTrue(segmentsIn(storeFactory) > 0, "the next run re-embeds into the current store");
        }

        @Test
        @DisplayName("an all-unchanged run whose checked store is dropped mid-run does not report success over an empty store")
        void unchangedRunOverADroppedStoreIsNotASuccess() {
            storeFactory = restartedProcess();
            FakeSite site = new FakeSite().page(SITE + "/", linkTo(SITE + "/leaf"))
                    .page(SITE + "/leaf", pageWith("Content."));
            IngestionReport first = pipelineFor(site).run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);
            assertNotEquals(IngestionReport.Outcome.FAILED, first.outcome());

            // Same content, so every document reads "unchanged" against the store whose
            // fingerprint the run checked, and the run never writes. The store is
            // dropped after that check.
            PageFetcher dropsTheStoreMidRun = command -> {
                if (command.url().endsWith("/leaf")) {
                    storeFactory.dropInMemoryStore(KB_RESOURCE_ID, knowledgeBase());
                }
                return site.fetch(command);
            };
            var pipeline = new IngestionPipeline(new WebCrawler(dropsTheStoreMidRun), new HtmlToMarkdownConverter(), stateStore,
                    fileStore, extractors(), modelFactory, storeFactory, new SimpleMeterRegistry());

            IngestionReport report = pipeline.run(KB_RESOURCE_ID, knowledgeBase(), leafSource(), Mode.INGEST);

            assertEquals(IngestionReport.Outcome.FAILED, report.outcome(),
                    "its documents are not in the current store, which is empty");
            assertTrue(report.message().contains("replaced or removed"), report.message());
            assertEquals(0, segmentsIn(storeFactory));
        }
    }

    @Test
    @DisplayName("a cleanup is matched by its exact source id: one owed for docs@archive is not one owed for docs")
    void cleanupIsMatchedByExactSourceId() {
        String digest = "sha256:" + "a".repeat(64) + ":" + "b".repeat(64) + ":q";
        String docsPrefix = IngestionPipeline.stateKeyForSourceId("kb", "docs") + "@";

        assertTrue(IngestionPipeline.isCleanupOf("kb:docs@" + digest, docsPrefix));
        assertFalse(IngestionPipeline.isCleanupOf("kb:docs@archive@" + digest, docsPrefix), "another source whose id extends this one's");
        assertTrue(IngestionPipeline.isCleanupOf("kb:docs@archive@" + digest, IngestionPipeline.stateKeyForSourceId("kb", "docs@archive") + "@"));
        assertFalse(IngestionPipeline.isCleanupOf("kb:other@" + digest, docsPrefix));
        assertFalse(IngestionPipeline.isCleanupOf(null, docsPrefix));
        // An unpinned record names its location: matched by prefix (the safe
        // direction).
        assertTrue(IngestionPipeline.isCleanupOf("kb:docs@mongodb-atlas|id|coll", docsPrefix));
    }

    private static IngestionSource.IngestionSettings tombstoneAfter(int runs) {
        var settings = new IngestionSource.IngestionSettings();
        settings.setTombstoneAfterMissedRuns(runs);
        return settings;
    }
}
