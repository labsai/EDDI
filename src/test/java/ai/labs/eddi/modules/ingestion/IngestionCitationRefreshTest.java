/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.connector.Coverage;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryResult;
import ai.labs.eddi.modules.ingestion.connector.Partition;
import ai.labs.eddi.modules.ingestion.connector.SourceConnector;
import ai.labs.eddi.modules.ingestion.connector.SourceConnectors;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument.Content;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument.ResponseValidators;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.connector.StopReason;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import ai.labs.eddi.modules.ingestion.connector.WorkItem.Citation;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.llm.impl.SegmentMetadataUpdates;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

/**
 * A document renamed at its source without a change to its content: its chunks
 * get the new title and URL as their citation, without being embedded again
 * where the store can update metadata in place, and by embedding that one
 * document again where it cannot.
 */
class IngestionCitationRefreshTest {

    private static final String KB_RESOURCE_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";

    private InMemoryIngestionStateStore stateStore;
    private RecordingEmbeddingStore embeddingStore;
    private EmbeddingStoreFactory storeFactory;
    private EmbeddingModelFactory modelFactory;
    private final AtomicInteger embedCalls = new AtomicInteger();
    private Versioned connector;

    @BeforeEach
    void setUp() {
        stateStore = new InMemoryIngestionStateStore();
        embeddingStore = new RecordingEmbeddingStore();
        storeFactory = mock(EmbeddingStoreFactory.class);
        modelFactory = mock(EmbeddingModelFactory.class);
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.updatesMetadataInPlace(any(RagConfiguration.class))).thenReturn(true);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);
        when(model.embedAll(any())).thenAnswer(invocation -> {
            embedCalls.incrementAndGet();
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(Collections.nCopies(segments.size(), Embedding.from(new float[]{0.1f})));
        });
        connector = new Versioned();
    }

    /**
     * One file, listed with a version token and its citation, the way the Drive and
     * upload connectors list a stored file.
     */
    private static class Versioned implements SourceConnector {
        String name = "notes.txt";
        String link = "https://drive.example/notes";
        String version = "md5:aaa";
        boolean withCitation = true;
        final List<String> fetched = new ArrayList<>();

        @Override
        public String type() {
            return IngestionSource.TYPE_WEB;
        }

        @Override
        public boolean reportsCitationAtDiscovery() {
            return true;
        }

        @Override
        public List<Partition> listPartitions(SourceContext context) {
            return List.of(Partition.IMPLICIT);
        }

        @Override
        public DiscoveryResult discover(DiscoveryContext context) {
            context.accept(WorkItem.upsert("f1", version, context.partition(), Map.of(),
                    withCitation ? new Citation(name, link) : null));
            return new DiscoveryResult(StopReason.COMPLETED, Coverage.FULL_LISTING, null, null, null);
        }

        @Override
        public SourceDocument fetch(WorkItem item, SourceContext context) {
            fetched.add(item.documentId());
            return new SourceDocument(item.documentId(),
                    new Content.FileBytes("Travel is booked through the portal.".getBytes(StandardCharsets.UTF_8),
                            "text/plain"),
                    item.versionToken(), null, false,
                    Map.of(SourceMetadataKeys.TITLE, name, SourceMetadataKeys.CITATION_URL, link));
        }
    }

    /**
     * How far the pipeline's clock runs ahead, to get past a failed document's
     * retry delay.
     */
    private Duration clockOffset = Duration.ZERO;

    private IngestionPipeline pipeline(SourceConnector sourceConnector) {
        IngestionPipeline pipeline = new IngestionPipeline(SourceConnectors.of(sourceConnector),
                new HtmlToMarkdownConverter(), stateStore, new DocumentExtractors(List.of(new PlainTextExtractor())),
                modelFactory, storeFactory, new SimpleMeterRegistry());
        Duration offset = clockOffset;
        pipeline.clock = () -> Instant.now().plus(offset);
        return pipeline;
    }

    private static RagConfiguration knowledgeBase() {
        RagConfiguration config = new RagConfiguration();
        config.setName("kb");
        config.setChunkSize(400);
        config.setChunkOverlap(0);
        return config;
    }

    private static IngestionSource source() {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        var source = new IngestionSource();
        source.setId("src-1");
        source.setName("files");
        source.setWeb(web);
        return source;
    }

    private IngestionReport run(SourceConnector sourceConnector, Mode mode) {
        return pipeline(sourceConnector).run(KB_RESOURCE_ID, knowledgeBase(), source(), mode);
    }

    private IngestionReport run() {
        return run(connector, Mode.INGEST);
    }

    private String key() {
        return IngestionPipeline.stateKey(KB_RESOURCE_ID, source());
    }

    private TextSegment onlyChunk() {
        List<TextSegment> chunks = embeddingStore.segmentsOf("f1");
        assertEquals(1, chunks.size(), "one document, one chunk, no duplicate");
        return chunks.getFirst();
    }

    @Test
    @DisplayName("a renamed file with the same bytes gets its new title and link, unfetched and unembedded")
    void renameUpdatesTheCitationInPlace() {
        assertEquals(1, run().documentsIngested());
        String firstRun = onlyChunk().metadata().getString(IngestionPipeline.METADATA_RUN_ID);
        connector.name = "policy.txt";
        connector.link = "https://drive.example/policy";

        IngestionReport renamed = run();

        assertEquals(0, renamed.documentsIngested());
        assertEquals(1, renamed.documentsUnchanged());
        assertEquals(1, connector.fetched.size(), "fetched once, on the first run only");
        assertEquals(1, embedCalls.get(), "embedded once, on the first run only");
        TextSegment chunk = onlyChunk();
        assertEquals("policy.txt", chunk.metadata().getString(IngestionPipeline.METADATA_TITLE));
        assertEquals("https://drive.example/policy", chunk.metadata().getString(IngestionPipeline.METADATA_URL));
        // The orphan sweep and a removed source's cleanup both key on the run id.
        assertEquals(firstRun, chunk.metadata().getString(IngestionPipeline.METADATA_RUN_ID));
        assertEquals(1, embeddingStore.metadataUpdates());

        run();
        assertEquals(1, embeddingStore.metadataUpdates(), "a recorded citation is not written again");
    }

    @Test
    @DisplayName("a run superseded between its ownership check and its citation write changes nothing")
    void supersededRunDoesNotOverwriteANewerCitation() {
        run();
        String newer = ContentHashes.citation("newer.txt", "https://drive.example/newer");
        embeddingStore.beforeNextMetadataUpdate(() -> {
            // Another run takes the source and re-cites the chunks first.
            var stale = stateStore.activeRun(key()).orElseThrow();
            stateStore.finishRun(new IIngestionStateStore.IngestionRun(stale.runId(), key(),
                    IIngestionStateStore.IngestionRun.Status.FAILED, null, null, 0, 0, 0, 0, 0, 0, 0.0, null));
            stateStore.startRun(key()).orElseThrow();
            List<TextSegment> segments = embeddingStore.segments();
            for (int i = 0; i < segments.size(); i++) {
                var metadata = segments.get(i).metadata().copy()
                        .put(IngestionPipeline.METADATA_TITLE, "newer.txt")
                        .put(IngestionPipeline.METADATA_URL, "https://drive.example/newer")
                        .put(IngestionPipeline.METADATA_CITATION, newer);
                segments.set(i, TextSegment.from(segments.get(i).text(), metadata));
            }
        });
        connector.name = "stale.txt";

        run();

        TextSegment chunk = onlyChunk();
        assertEquals("newer.txt", chunk.metadata().getString(IngestionPipeline.METADATA_TITLE));
        assertEquals(newer, chunk.metadata().getString(IngestionPipeline.METADATA_CITATION));
        assertEquals(1, embedCalls.get(), "the superseded run embeds nothing either");
    }

    @Test
    @DisplayName("chunks written before they carried a citation fingerprint are embedded again on a rename, once")
    void chunksWithoutAFingerprintAreReembeddedOnce() {
        run();
        List<TextSegment> segments = embeddingStore.segments();
        for (int i = 0; i < segments.size(); i++) {
            var metadata = segments.get(i).metadata().copy();
            metadata.remove(IngestionPipeline.METADATA_CITATION);
            segments.set(i, TextSegment.from(segments.get(i).text(), metadata));
        }
        connector.name = "policy.txt";

        IngestionReport renamed = run();

        assertEquals(1, renamed.documentsIngested());
        assertEquals(2, embedCalls.get());
        assertEquals("policy.txt", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE));

        connector.name = "policy-v2.txt";
        IngestionReport again = run();
        assertEquals(0, again.documentsIngested(), "now carrying the fingerprint, a rename is an in-place update");
        assertEquals(2, embedCalls.get());
        assertEquals("policy-v2.txt", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE));
    }

    @Test
    @DisplayName("an unchanged file costs no metadata write, run after run")
    void unchangedCostsNothing() {
        run();
        run();
        run();
        assertEquals(0, embeddingStore.metadataUpdates());
        assertEquals(1, embedCalls.get());
    }

    @Test
    @DisplayName("a store without metadata updates marks the citation pending before it re-embeds: a failed state write cannot leave the old fingerprint")
    void reembeddingMarksTheCitationPendingFirst() {
        run();
        @SuppressWarnings("unchecked")
        EmbeddingStore<TextSegment> plain = mock(EmbeddingStore.class, delegatesTo(embeddingStore));
        assertTrue(!(plain instanceof SegmentMetadataUpdates));
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(plain);
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(plain);
        stateStore.failRecordIngested = true;
        connector.name = "policy.txt";

        try {
            run();
        } catch (RuntimeException expected) {
            // the state write failed after the chunks were replaced
        }

        assertEquals(IngestionPipeline.CITATION_PENDING, stateStore.lookup(key(), "f1").orElseThrow().citationHash(),
                "the row must not keep vouching for the old title");
        connector.name = "notes.txt";
        stateStore.failRecordIngested = false;
        int fetchedBefore = connector.fetched.size();
        // The failed document waits out its work-table retry delay before it is due
        // again.
        clockOffset = Duration.ofHours(1);

        run();

        assertTrue(connector.fetched.size() > fetchedBefore, "renamed back, the document is embedded again, not CURRENT");
        assertEquals("notes.txt", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE));
    }

    @Test
    @DisplayName("a store that cannot update metadata embeds the renamed document once more, then rests")
    void fallbackReembedsThatDocument() {
        embeddingStore.withoutMetadataUpdates();
        run();
        connector.name = "policy.txt";

        IngestionReport renamed = run();

        assertEquals(1, renamed.documentsIngested());
        assertEquals(2, connector.fetched.size());
        assertEquals("policy.txt", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE));

        IngestionReport after = run();
        assertEquals(0, after.documentsIngested());
        assertEquals(2, connector.fetched.size(), "the new citation was recorded with the re-embedding");
    }

    @Test
    @DisplayName("a row from before citations were recorded adopts the current one instead of rewriting")
    void legacyRowIsAdopted() {
        String runId = stateStore.startRun(key()).orElseThrow();
        stateStore.recordIngested(key(), "f1", "md5:aaa", null, null, runId);
        stateStore.finishRun(new IIngestionStateStore.IngestionRun(runId, key(),
                IIngestionStateStore.IngestionRun.Status.COMPLETED, null, null, 0, 0, 0, 0, 0, 0, 0.0, null));
        assertNull(stateStore.lookup(key(), "f1").orElseThrow().citationHash());

        IngestionReport report = run();

        assertEquals(1, report.documentsUnchanged());
        assertEquals(0, embeddingStore.metadataUpdates());
        assertEquals(ContentHashes.citation("notes.txt", "https://drive.example/notes"),
                stateStore.lookup(key(), "f1").orElseThrow().citationHash());
    }

    @Test
    @DisplayName("a connector that does not know the citation before fetching is left as it was")
    void noCitationNoChange() {
        connector.withCitation = false;
        run();
        connector.name = "policy.txt";

        IngestionReport second = run();

        assertEquals(1, second.documentsUnchanged());
        assertEquals(1, connector.fetched.size());
        assertEquals(0, embeddingStore.metadataUpdates());
    }

    @Test
    @DisplayName("a preview reports a rename as unchanged and writes nothing")
    void previewWritesNothing() {
        run();
        connector.name = "policy.txt";

        IngestionReport preview = run(connector, Mode.PREVIEW);

        assertEquals(1, preview.documentsUnchanged());
        assertEquals(0, embeddingStore.metadataUpdates());
        assertEquals("notes.txt", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE));
    }

    @Test
    @DisplayName("a preview counts a rename as a re-embedding where the store cannot update metadata, and writes nothing")
    void previewReportsTheReembeddingARunWouldPay() {
        run();
        connector.name = "policy.txt";
        when(storeFactory.updatesMetadataInPlace(any(RagConfiguration.class))).thenReturn(false);
        int writeStoreRequests = mockingDetails(storeFactory).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("getOrCreateForIngestion")).toList().size();

        IngestionReport preview = run(connector, Mode.PREVIEW);

        assertEquals(1, preview.documentsIngested(), "what an ingestion run would embed again");
        assertEquals(0, preview.documentsUnchanged());
        assertEquals(1, embedCalls.get(), "a preview embeds nothing");
        assertEquals("notes.txt", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE));
        assertEquals(writeStoreRequests, mockingDetails(storeFactory).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("getOrCreateForIngestion")).toList().size(),
                "a preview takes no write store");
    }

    @Test
    @DisplayName("a preview counts a document whose citation update was left pending as a re-embedding")
    void previewCountsAPendingCitationAsReembedding() {
        run();
        connector.name = "policy.txt";
        embeddingStore.failAfterNextMetadataUpdate();
        run();
        assertEquals(IngestionPipeline.CITATION_PENDING, stateStore.lookup(key(), "f1").orElseThrow().citationHash());

        IngestionReport preview = run(connector, Mode.PREVIEW);

        assertEquals(1, preview.documentsIngested(), "a run matches no chunk to the pending mark and embeds again");
        assertEquals(0, preview.documentsUnchanged());
        assertEquals(IngestionPipeline.CITATION_PENDING, stateStore.lookup(key(), "f1").orElseThrow().citationHash(),
                "a preview writes nothing");
        IngestionReport ingest = run();
        assertEquals(preview.documentsIngested(), ingest.documentsIngested(), "the preview said what the run did");
    }

    @Test
    @DisplayName("a rename that did not land is a failure of the run, not an unchanged document")
    void failedCitationRefreshIsReported() {
        run();
        connector.name = "policy.txt";
        embeddingStore.failAfterNextMetadataUpdate();

        IngestionReport report = run();

        assertEquals(0, report.documentsUnchanged());
        assertEquals(1, report.documentsFailed(), "the old title is still what retrieval returns");
        assertEquals(1, report.documentsSeen());
    }

    @Test
    @DisplayName("a pending citation is embedded again even when the next listing carries no citation")
    void pendingCitationWithoutACitationIsNotUnchanged() {
        run();
        connector.name = "policy.txt";
        embeddingStore.failAfterNextMetadataUpdate();
        run();
        assertEquals(IngestionPipeline.CITATION_PENDING, stateStore.lookup(key(), "f1").orElseThrow().citationHash());
        connector.withCitation = false;

        IngestionReport next = run();

        assertEquals(1, next.documentsIngested(), "the pending row vouches for nothing, citation or not");
        assertEquals(0, next.documentsUnchanged());
        assertEquals(2, connector.fetched.size(), "fetched on the first run and again now");
        assertNotEquals(IngestionPipeline.CITATION_PENDING, stateStore.lookup(key(), "f1").orElseThrow().citationHash(),
                "the re-embedding settles the pending mark");

        IngestionReport after = run();
        assertEquals(1, after.documentsUnchanged(), "and then the document rests");
        assertEquals(2, connector.fetched.size());
    }

    @Test
    @DisplayName("a page back at the validators of a row whose citation is pending is fetched, not revalidated")
    void pendingCitationIsNotRevalidated() {
        // A web page that answers 304 to the validators it was last stored with.
        var page = new Versioned() {
            String etag = "v1";
            String title = "Travel";

            @Override
            public DiscoveryResult discover(DiscoveryContext context) {
                if (context.knownVersion("f1").map(known -> etag.equals(known.etag())).orElse(false)) {
                    context.accept(WorkItem.unchanged("f1", context.partition()));
                } else {
                    context.accept(WorkItem.prefetched(new SourceDocument("f1", new Content.Text("Same body"), null,
                            new ResponseValidators(etag, null), false,
                            Map.of(SourceMetadataKeys.TITLE, title, SourceMetadataKeys.CITATION_URL, link)),
                            context.partition()));
                }
                return new DiscoveryResult(StopReason.COMPLETED, Coverage.FULL_LISTING, null, null, null);
            }
        };
        run(page, Mode.INGEST);
        page.etag = "v2";
        page.title = "Travel booking";
        embeddingStore.failAfterNextMetadataUpdate();
        run(page, Mode.INGEST);
        assertEquals("Travel booking", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE),
                "the update landed, its acknowledgement did not");
        assertEquals(IngestionPipeline.CITATION_PENDING, stateStore.lookup(key(), "f1").orElseThrow().citationHash());
        page.etag = "v1";
        page.title = "Travel";

        run(page, Mode.INGEST);

        assertEquals("Travel", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE));
    }

    @Test
    @DisplayName("fetched content that is unchanged but carries a new title updates the citation too")
    void unchangedContentWithNewTitle() {
        var pages = new Versioned() {
            @Override
            public DiscoveryResult discover(DiscoveryContext context) {
                context.accept(WorkItem.prefetched(new SourceDocument("f1", new Content.Text("Same body"), null, null,
                        false, Map.of(SourceMetadataKeys.TITLE, name, SourceMetadataKeys.CITATION_URL, link)),
                        context.partition()));
                return new DiscoveryResult(StopReason.COMPLETED, Coverage.FULL_LISTING, null, null, null);
            }
        };
        run(pages, Mode.INGEST);
        pages.name = "A page with a new <title>";

        IngestionReport second = run(pages, Mode.INGEST);

        assertEquals(0, second.documentsIngested());
        assertEquals(1, embedCalls.get());
        assertEquals("A page with a new <title>", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE));
    }

    /**
     * A crawled page: its title and URL are read from the fetch, not reported at
     * discovery.
     */
    private static class Crawled extends Versioned {
        @Override
        public boolean reportsCitationAtDiscovery() {
            return false;
        }

        @Override
        public DiscoveryResult discover(DiscoveryContext context) {
            context.accept(WorkItem.prefetched(new SourceDocument("f1", new Content.Text("Same body"), null, null, false,
                    Map.of(SourceMetadataKeys.TITLE, name, SourceMetadataKeys.CITATION_URL, link)), context.partition()));
            return new DiscoveryResult(StopReason.COMPLETED, Coverage.FULL_LISTING, null, null, null);
        }
    }

    @Test
    @DisplayName("an unchanged crawled page whose title varies is not embedded again where the store cannot update metadata")
    void crawledPageKeepsItsCitationWithoutMetadataUpdates() {
        embeddingStore.withoutMetadataUpdates();
        var page = new Crawled();
        run(page, Mode.INGEST);
        page.name = "Travel — updated 2026-12-08";
        page.link = "https://example.com/travel?utm=1";

        IngestionReport second = run(page, Mode.INGEST);
        IngestionReport third = run(page, Mode.INGEST);

        assertEquals(0, second.documentsIngested());
        assertEquals(1, second.documentsUnchanged());
        assertEquals(1, third.documentsUnchanged());
        assertEquals(1, embedCalls.get(), "the unchanged page is not embedded on every run");
        assertEquals("notes.txt", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE),
                "it keeps the citation it was embedded with");
        assertEquals(ContentHashes.citation("notes.txt", "https://drive.example/notes"),
                stateStore.lookup(key(), "f1").orElseThrow().citationHash(), "the chunks' fingerprint is kept");
    }

    @Test
    @DisplayName("a restore of the old fingerprint that lands and then throws embeds nothing in that run")
    void restoreThatLandsAndThrowsDoesNotLeaveTheOldFingerprintOverNewChunks() {
        embeddingStore.withoutMetadataUpdates();
        var page = new Crawled();
        run(page, Mode.INGEST);
        page.name = "Travel — updated 2026-12-08";
        // The restore is applied and its acknowledgement lost; a re-embedding in
        // the same run would then replace the chunks and fail to record them.
        stateStore.loseFingerprintAcknowledgement = true;
        stateStore.failRecordIngested = true;

        IngestionReport second = run(page, Mode.INGEST);

        assertEquals(1, embedCalls.get(), "nothing is embedded while the row's state is unknown");
        assertEquals(1, second.documentsFailed(), "and the document is reported, not counted as settled");
        assertEquals("notes.txt", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE));

        stateStore.loseFingerprintAcknowledgement = false;
        stateStore.failRecordIngested = false;
        page.name = "notes.txt";
        assertEquals(1, run(page, Mode.INGEST).documentsUnchanged(), "the old title matches chunks that still carry it");
        assertEquals("notes.txt", onlyChunk().metadata().getString(IngestionPipeline.METADATA_TITLE));
    }

    @Test
    @DisplayName("a crawled page whose citation was left pending is embedded again, not kept, where the store cannot update metadata")
    void crawledPageWithAPendingCitationIsEmbeddedAgain() {
        var page = new Crawled();
        run(page, Mode.INGEST);
        page.name = "Travel booking";
        embeddingStore.failAfterNextMetadataUpdate();
        run(page, Mode.INGEST);
        assertEquals(IngestionPipeline.CITATION_PENDING, stateStore.lookup(key(), "f1").orElseThrow().citationHash());
        embeddingStore.withoutMetadataUpdates();

        IngestionReport next = run(page, Mode.INGEST);

        assertEquals(1, next.documentsIngested(), "the pending row vouches for nothing");
        assertNotEquals(IngestionPipeline.CITATION_PENDING, stateStore.lookup(key(), "f1").orElseThrow().citationHash(),
                "the re-embedding settles the pending mark");
        page.name = "Travel booking — updated";
        assertEquals(1, run(page, Mode.INGEST).documentsUnchanged(), "and then the page rests");
    }

    @Test
    @DisplayName("a preview counts an unchanged crawled page with another title as unchanged where the store cannot update metadata")
    void previewOfACrawledPageWithoutMetadataUpdates() {
        var page = new Crawled();
        run(page, Mode.INGEST);
        page.name = "Travel — updated 2026-12-08";
        when(storeFactory.updatesMetadataInPlace(any(RagConfiguration.class))).thenReturn(false);

        IngestionReport preview = run(page, Mode.PREVIEW);

        assertEquals(0, preview.documentsIngested());
        assertEquals(1, preview.documentsUnchanged());
    }

    @Test
    @DisplayName("a title longer than the cap is compared as stored, so it is not rewritten every run")
    void longTitleIsComparedAsStored() {
        connector.name = "x".repeat(500);
        run();
        run();
        run();
        assertEquals(0, embeddingStore.metadataUpdates());
    }
}
