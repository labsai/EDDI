/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doNothing;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import ai.labs.eddi.secrets.SecretResolver;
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
import ai.labs.eddi.modules.ingestion.connector.SourceCredentials;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument.Content;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.connector.StopReason;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The connector seam of {@link IngestionPipeline}: what the framework does with
 * each kind of work item, content and coverage — the paths the two built-in
 * sources do not exercise. The built-in sources' behaviour is pinned by
 * {@code IngestionPipelineTest}, unchanged.
 */
class IngestionPipelineConnectorTest {

    private static final String KB_RESOURCE_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";

    private InMemoryIngestionStateStore stateStore;
    private RecordingEmbeddingStore embeddingStore;
    private EmbeddingStoreFactory storeFactory;
    private EmbeddingModelFactory modelFactory;

    @BeforeEach
    void setUp() {
        stateStore = new InMemoryIngestionStateStore();
        embeddingStore = new RecordingEmbeddingStore();
        storeFactory = mock(EmbeddingStoreFactory.class);
        modelFactory = mock(EmbeddingModelFactory.class);
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any()))
                .thenReturn(embeddingStore);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any()))
                .thenReturn(embeddingModel);
        when(embeddingModel.embedAll(any())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f})).toList());
        });
    }

    /**
     * A scripted connector. Registered as the {@code web} type only because a
     * source must pass validation; the framework never looks at the type again.
     */
    private static class Scripted implements SourceConnector {
        Consumer<DiscoveryContext> discovery = context -> {
        };
        Coverage coverage = Coverage.FULL_LISTING;
        List<Partition> partitions = List.of(Partition.IMPLICIT);
        SourceException discoveryFailure;
        SourceException fetchFailure;
        String summary;
        SourceContext lastContext;
        final List<String> fetched = new ArrayList<>();

        @Override
        public String type() {
            return IngestionSource.TYPE_WEB;
        }

        @Override
        public List<Partition> listPartitions(SourceContext context) {
            return partitions;
        }

        @Override
        public DiscoveryResult discover(DiscoveryContext context) throws SourceException {
            if (discoveryFailure != null) {
                throw discoveryFailure;
            }
            lastContext = context.source();
            discovery.accept(context);
            return new DiscoveryResult(StopReason.COMPLETED, coverage, null, null, summary);
        }

        @Override
        public SourceDocument fetch(WorkItem item, SourceContext context) throws SourceException {
            fetched.add(item.documentId());
            if (fetchFailure != null) {
                throw fetchFailure;
            }
            return new SourceDocument(item.documentId(),
                    new Content.FileBytes(("Text of " + item.documentId()).getBytes(StandardCharsets.UTF_8),
                            "text/plain"),
                    item.versionToken(), null, false,
                    Map.of(SourceMetadataKeys.TITLE, "Title " + item.documentId(),
                            SourceMetadataKeys.CITATION_URL, "doc:" + item.documentId()));
        }
    }

    private IngestionPipeline pipeline(SourceConnector connector) {
        return new IngestionPipeline(SourceConnectors.of(connector), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), modelFactory, storeFactory,
                new SimpleMeterRegistry());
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
        source.setName("scripted");
        source.setWeb(web);
        var settings = new IngestionSource.IngestionSettings();
        settings.setTombstoneAfterMissedRuns(1);
        source.setSettings(settings);
        return source;
    }

    private static SourceDocument text(String id, String body) {
        return new SourceDocument(id, new Content.Text(body), null, null, false,
                Map.of(SourceMetadataKeys.TITLE, "T-" + id, SourceMetadataKeys.CITATION_URL, "doc:" + id));
    }

    private IngestionReport run(Scripted connector) {
        return pipeline(connector).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
    }

    @Test
    @DisplayName("prefetched text is embedded with its title and citation, and is unchanged next time")
    void prefetchedText() {
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha body"),
                context.partition()));

        IngestionReport first = run(connector);
        assertEquals(1, first.documentsIngested());
        TextSegment segment = embeddingStore.segmentsOf("a").get(0);
        assertEquals("T-a", segment.metadata().getString(IngestionPipeline.METADATA_TITLE));
        assertEquals("doc:a", segment.metadata().getString(IngestionPipeline.METADATA_URL));

        IngestionReport second = run(connector);
        assertEquals(0, second.documentsIngested());
        assertEquals(1, second.documentsUnchanged());
        assertTrue(connector.fetched.isEmpty(), "a prefetched document is never fetched");
    }

    @Test
    @DisplayName("a vault grant refused for the embedding key fails the run with its message and tombstones nothing, run after run (#1179)")
    void grantRefusalFailsTheRunAndTombstonesNothing() {
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha body"), context.partition()));
        assertEquals(1, run(connector).documentsIngested());

        // The text changes, so it must be embedded again; the key is no longer granted.
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha body, revised"), context.partition()));
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any()))
                .thenThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:embed-key} is not resolved for no agent"));

        for (int attempt = 0; attempt < 3; attempt++) {
            IngestionReport refused = run(connector);
            assertTrue(String.valueOf(refused.message()).contains("is not resolved for"), refused.message());
            assertEquals(0, refused.documentsTombstoned(), "a document the run could not process is not missing");
        }
        assertFalse(embeddingStore.segmentsOf("a").isEmpty(), "the chunks of the last good run stay");
        assertFalse(stateStore.lookup(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()), "a").orElseThrow().tombstoned());
    }

    @Test
    @DisplayName("a held model is re-checked against the binding it was built with, not a fresh expansion (#1179)")
    void heldModelRecheckedAgainstItsOwnBinding() {
        Map<String, String> builtWith = Map.of("apiKey", "${vault:key-a}");
        when(modelFactory.bindingOf(any())).thenReturn(builtWith);
        doThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:key-a} is not resolved for no agent"))
                .when(modelFactory).requireGranted(any(RagConfiguration.class), eq(builtWith), any());
        var connector = new Scripted();
        connector.discovery = context -> {
            context.accept(WorkItem.prefetched(text("a", "Alpha body"), context.partition()));
            context.accept(WorkItem.prefetched(text("b", "Beta body"), context.partition()));
        };

        IngestionReport report = run(connector);

        // The first document acquires the model; the second re-checks it, against
        // key-a.
        assertEquals(1, report.documentsIngested());
        assertTrue(String.valueOf(report.message()).contains("key-a"), report.message());
    }

    @Test
    @DisplayName("a held store whose binding cannot be read back stops the run: a fresh expansion could name another secret")
    void missingBindingFailsClosed() {
        when(storeFactory.bindingOf(any())).thenReturn(null);
        when(storeFactory.credentialBinding(any())).thenReturn(Map.of("password", "${vault:store-key}"));
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha body"), context.partition()));

        IngestionReport report = run(connector);

        assertEquals(0, report.documentsIngested());
        assertTrue(String.valueOf(report.message()).contains("could not be verified"), report.message());
        // Never re-checked against the fresh expansion in its place.
        // any() matches a null binding too, the fallback this test exists to rule out.
        verify(storeFactory, never()).requireGranted(any(RagConfiguration.class), any(), any());
    }

    @Test
    @DisplayName("a grant narrowed while addAll runs stops the delete that follows it")
    void refusalAfterAddAllStopsTheDelete() {
        Map<String, String> builtWith = Map.of("password", "${vault:store-key}");
        when(storeFactory.bindingOf(any())).thenReturn(builtWith);
        // The re-checks before embedding, after embedding (before the vector space is
        // recorded) and before addAll pass; the one before removeAll, after the vectors
        // were added, refuses.
        doNothing().doNothing().doNothing()
                .doThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"))
                .when(storeFactory).requireGranted(any(RagConfiguration.class), eq(builtWith), any());
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha body"), context.partition()));
        var source = source();
        source.settings().setCostPerThousandSegments(1000.0);

        IngestionReport report = pipeline(connector).run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

        assertTrue(String.valueOf(report.message()).contains("store-key"), report.message());
        assertFalse(embeddingStore.segmentsOf("a").isEmpty(), "addAll ran before the refusal");
        assertTrue(embeddingStore.removeFilters().isEmpty(), "no removeAll after the refusal");
        verify(storeFactory, times(4)).requireGranted(any(RagConfiguration.class), eq(builtWith), any());
        assertEquals(embeddingStore.segmentsOf("a").size() * 1.0, report.costUsd(), 1e-9,
                "the embeddings the provider computed are paid for, refusal or not");
    }

    @Test
    @DisplayName("the embeddings of a document whose superseded-chunk removal fails are paid for")
    void failedRemovalIsCharged() {
        embeddingStore.withFailingRemoval();
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha body"), context.partition()));
        var source = source();
        source.settings().setCostPerThousandSegments(1000.0);

        IngestionReport report = pipeline(connector).run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

        assertEquals(0, report.documentsIngested(), "a replacement that could not remove what it superseded is not done");
        assertFalse(embeddingStore.segmentsOf("a").isEmpty(), "addAll ran before the removal failed");
        assertEquals(embeddingStore.segmentsOf("a").size() * 1.0, report.costUsd(), 1e-9,
                "the embeddings the provider computed are paid for, removal failure or not");
    }

    @Test
    @DisplayName("blank text is skipped, not failed")
    void blankTextSkipped() {
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "  "), context.partition()));

        IngestionReport report = run(connector);
        assertEquals(1, report.documentsSkipped());
        assertEquals(0, report.documentsFailed());
    }

    @Test
    @DisplayName("a matching version token skips the fetch entirely")
    void versionTokenSkipsFetch() {
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.upsert("f", "rev-1", context.partition(), null));

        assertEquals(1, run(connector).documentsIngested());
        assertEquals(List.of("f"), connector.fetched);

        IngestionReport second = run(connector);
        assertEquals(1, second.documentsUnchanged());
        assertEquals(List.of("f"), connector.fetched, "not fetched again");

        connector.discovery = context -> context.accept(WorkItem.upsert("f", "rev-2", context.partition(), null));
        assertEquals(1, run(connector).documentsIngested());
        assertEquals(List.of("f", "f"), connector.fetched);
    }

    @Test
    @DisplayName("a document gone by fetch time is skipped silently; a transient failure keeps its chunks")
    void fetchFailures() {
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.upsert("f", "rev-1", context.partition(), null));
        run(connector);

        connector.discovery = context -> context.accept(WorkItem.upsert("f", "rev-2", context.partition(), null));
        connector.fetchFailure = new SourceException(new SourceError.NotFound("gone"));
        // Partial, so this run's miss is not reconciled: what is pinned is that
        // nothing is counted.
        connector.coverage = Coverage.PARTIAL;
        IngestionReport vanished = run(connector);
        assertEquals(0, vanished.documentsFailed());
        assertEquals(0, vanished.documentsSeen());

        connector.fetchFailure = new SourceException(new SourceError.Transient("timeout"));
        // A complete listing: the document would be tombstoned as missed if the
        // failure did not count as having looked at it.
        connector.coverage = Coverage.FULL_LISTING;
        IngestionReport failed = run(connector);
        assertEquals(1, failed.documentsFailed());
        assertEquals(0, failed.documentsTombstoned(), "could not look is not gone");
        assertFalse(embeddingStore.segmentsOf("f").isEmpty());
        assertFalse(stateStore.lookup(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()), "f").orElseThrow()
                .tombstoned());
    }

    @Test
    @DisplayName("a DELETE item removes the document's chunks and tombstones it at once")
    void explicitDelete() {
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha"), context.partition()));
        run(connector);
        assertFalse(embeddingStore.segmentsOf("a").isEmpty());

        connector.coverage = Coverage.INCREMENTAL;
        connector.discovery = context -> context.accept(WorkItem.delete("a", context.partition()));
        IngestionReport report = run(connector);

        assertEquals(1, report.documentsTombstoned());
        assertTrue(embeddingStore.segmentsOf("a").isEmpty());
        assertTrue(stateStore.lookup(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()), "a").orElseThrow()
                .tombstoned());
    }

    @Test
    @DisplayName("under INCREMENTAL coverage absence means nothing, and nothing is reported skipped")
    void incrementalNeverReconcilesAbsence() {
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha"), context.partition()));
        run(connector);

        connector.coverage = Coverage.INCREMENTAL;
        connector.discovery = context -> {
        };
        IngestionReport report = run(connector);

        assertEquals(0, report.documentsTombstoned());
        assertFalse(report.tombstoningSkipped());
        assertFalse(embeddingStore.segmentsOf("a").isEmpty());
    }

    @Test
    @DisplayName("a FULL_LISTING without the document tombstones it; PARTIAL does not")
    void fullListingReconciles() {
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha"), context.partition()));
        run(connector);

        connector.discovery = context -> {
        };
        connector.coverage = Coverage.PARTIAL;
        IngestionReport partial = run(connector);
        assertTrue(partial.tombstoningSkipped());
        assertEquals(0, partial.documentsTombstoned());

        connector.coverage = Coverage.FULL_LISTING;
        IngestionReport full = run(connector);
        assertEquals(1, full.documentsTombstoned());
        assertTrue(embeddingStore.segmentsOf("a").isEmpty());
    }

    @Test
    @DisplayName("a request the provider rejects as made keeps the document, even under a complete listing")
    void rejectedRequestKeepsTheDocument() {
        // A malformed request is a fault in the connector, not an answer about the
        // document. Were it definitive, a connector bug or an API change would
        // tombstone every document it touched on the next complete listing.
        var connector = new Scripted();
        connector.discovery = context -> context.accept(WorkItem.upsert("f", "rev-1", context.partition(), null));
        run(connector);

        connector.discovery = context -> context.accept(WorkItem.upsert("f", "rev-2", context.partition(), null));
        connector.fetchFailure = new SourceException(new SourceError.Rejected("400 invalid field mask"));
        connector.coverage = Coverage.FULL_LISTING;
        IngestionReport report = run(connector);

        assertEquals(1, report.documentsFailed());
        assertEquals(0, report.documentsTombstoned());
        assertFalse(embeddingStore.segmentsOf("f").isEmpty());
        assertFalse(stateStore.lookup(IngestionPipeline.stateKey(KB_RESOURCE_ID, source()), "f").orElseThrow()
                .tombstoned());
    }

    @Test
    @DisplayName("a FULL_TRAVERSAL that met only a source-level failure concludes nothing")
    void sourceLevelFailureIsNoTraversalEvidence() {
        // The guard against a blank site used to read "failed minus unreachable" as
        // definitive answers. A failure with no document id was counted as failed but
        // never as unreachable, so a traversal that learned nothing about any document
        // passed for one that saw the corpus gone, and reconciled it away.
        var connector = new Scripted();
        connector.coverage = Coverage.FULL_TRAVERSAL;
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha"), context.partition()));
        run(connector);

        // Permanent is definitive about a document, but this one names none.
        connector.discovery = context -> context.reportFailure(null, "robots.txt",
                new SourceError.Permanent("the whole site refused"));
        IngestionReport report = run(connector);

        assertEquals(1, report.documentsFailed());
        assertEquals(0, report.documentsTombstoned());
        assertTrue(report.tombstoningSkipped(), "the run must say it concluded nothing");
        assertFalse(embeddingStore.segmentsOf("a").isEmpty());
    }

    @Test
    @DisplayName("a FULL_TRAVERSAL whose only answer is a document-level 404 still reconciles")
    void documentLevelGoneIsTraversalEvidence() {
        // The other side of the guard: a site whose pages are genuinely gone yields
        // nothing usable either, and that is exactly when absence must count.
        var connector = new Scripted();
        connector.coverage = Coverage.FULL_TRAVERSAL;
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha"), context.partition()));
        run(connector);

        connector.discovery = context -> context.reportFailure("b", "doc:b", new SourceError.NotFound("404"));
        IngestionReport report = run(connector);

        assertFalse(report.tombstoningSkipped());
        assertEquals(1, report.documentsTombstoned());
        assertTrue(embeddingStore.segmentsOf("a").isEmpty());
    }

    @Test
    @DisplayName("a source-level failure fails the run with its reason and releases the claim")
    void discoveryFailure() {
        var connector = new Scripted();
        connector.discoveryFailure = new SourceException(new SourceError.Auth("The grant was revoked"));

        IngestionReport report = run(connector);

        assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        assertEquals("The grant was revoked", report.message());
        assertTrue(stateStore.activeRun(IngestionPipeline.stateKey(KB_RESOURCE_ID, source())).isEmpty());
    }

    @Test
    @DisplayName("more than one partition is refused rather than half-run")
    void severalPartitionsRefused() {
        var connector = new Scripted();
        connector.partitions = List.of(new Partition("a", null), new Partition("b", null));

        IngestionReport report = run(connector);

        assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        assertTrue(report.message().contains("2 partitions"), report.message());
    }

    @Test
    @DisplayName("the connector's stop reason reaches the report under the same name")
    void stopReasonMapped() {
        var connector = new Scripted() {
            @Override
            public DiscoveryResult discover(DiscoveryContext context) {
                return DiscoveryResult.of(StopReason.BYTE_LIMIT, Coverage.PARTIAL);
            }
        };
        assertEquals(WebCrawler.StopReason.BYTE_LIMIT, run(connector).stopReason());
    }
    @Test
    @DisplayName("a document the connector skips is counted as skipped, not failed or seen")
    void reportedSkipsAreCounted() {
        var connector = new Scripted();
        connector.discovery = context -> {
            context.reportSkipped("img", "files of type image/png are not read");
            context.accept(WorkItem.prefetched(text("a", "Alpha"), context.partition()));
        };

        IngestionReport report = run(connector);

        assertEquals(1, report.documentsSkipped());
        assertEquals(0, report.documentsFailed());
        assertEquals(1, report.documentsSeen());
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome());
    }

    @Test
    @DisplayName("a preview returns the connector's listing summary as its message; a run does not record it")
    void previewCarriesSummary() {
        var connector = new Scripted();
        connector.summary = "Google Drive listing: 1 file(s) to read";
        connector.discovery = context -> context.accept(WorkItem.prefetched(text("a", "Alpha"), context.partition()));

        IngestionReport preview = pipeline(connector).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.PREVIEW);
        assertEquals(IngestionReport.Outcome.PREVIEW, preview.outcome());
        assertEquals("Google Drive listing: 1 file(s) to read", preview.message());

        IngestionReport run = run(connector);
        assertEquals(IngestionReport.Outcome.COMPLETED, run.outcome());
        assertNull(run.message(), "a run's message is its error column");
    }

    @Test
    @DisplayName("the pipeline hands its credential resolver to the connector; by hand it refuses")
    void credentialsReachTheConnector() {
        var connector = new Scripted();
        IngestionPipeline pipeline = pipeline(connector);
        pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
        assertSame(SourceCredentials.NONE, connector.lastContext.credentials());

        SourceCredentials service = (name, url) -> null;
        pipeline.sourceCredentials = service;
        pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
        assertSame(service, connector.lastContext.credentials());
    }
}
