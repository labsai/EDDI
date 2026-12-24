/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseSizing;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.integrations.microsoft.graph.GraphClient;
import ai.labs.eddi.integrations.microsoft.graph.GraphException;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.connector.SourceConnectors;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.ingestion.microsoft.Microsoft365FilesSourceConnector;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The SharePoint connector through the real pipeline and cursor storage: a
 * library listed once, then followed through its delta link.
 */
class Microsoft365FilesIngestionPipelineTest {

    private static final String KB = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String DRIVE = "b!lib";
    private static final String START = "/drives/b!lib/root/delta";
    private static final String LINK_1 = "https://graph.microsoft.com/v1.0/drives/b!lib/root/delta?token=one";
    private static final String LINK_2 = "https://graph.microsoft.com/v1.0/drives/b!lib/root/delta?token=two";
    private static final ObjectMapper JSON = new ObjectMapper();

    private InMemoryIngestionStateStore stateStore;
    private RecordingEmbeddingStore embeddingStore;
    private EmbeddingModel model;
    private GraphClient graph;
    private IngestionPipeline pipeline;

    @BeforeEach
    void setUp() throws Exception {
        stateStore = new InMemoryIngestionStateStore();
        embeddingStore = new RecordingEmbeddingStore();
        var storeFactory = mock(EmbeddingStoreFactory.class);
        var modelFactory = mock(EmbeddingModelFactory.class);
        model = mock(EmbeddingModel.class);
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);
        when(model.embedAll(any())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(Collections.nCopies(segments.size(), Embedding.from(new float[]{0.1f})));
        });
        graph = mock(GraphClient.class);
        when(graph.getJson(any(), eq("/drives/b!lib?$select=id"))).thenReturn(json("{'id':'b!lib'}"));
        when(graph.downloadContent(any(), anyString(), anyLong())).thenAnswer(invocation -> {
            String path = invocation.getArgument(1);
            return ("Text of " + path).getBytes(StandardCharsets.UTF_8);
        });
        var extractors = new DocumentExtractors(List.of(new PlainTextExtractor()));
        pipeline = new IngestionPipeline(SourceConnectors.of(new Microsoft365FilesSourceConnector(graph, extractors, JSON)),
                new HtmlToMarkdownConverter(), stateStore, extractors, modelFactory, storeFactory, new SimpleMeterRegistry());
    }

    private static JsonNode json(String text) throws Exception {
        return JSON.readTree(text.replace('\'', '"'));
    }

    private static String file(String id, String name, String cTag) {
        return "{'id':'" + id + "','name':'" + name + "','cTag':'" + cTag + "','size':20,'file':{'mimeType':'text/plain'},"
                + "'webUrl':'https://contoso.sharepoint.com/HR/" + name + "'}";
    }

    private static IngestionSource source() {
        var block = new IngestionSource.Microsoft365FilesSource();
        block.setConnection("graph-app");
        block.setDriveId(DRIVE);
        var source = new IngestionSource();
        source.setId("sp");
        source.setName("hr-policies");
        source.setType(IngestionSource.TYPE_MICROSOFT_365_FILES);
        source.setMicrosoft365Files(block);
        var settings = new IngestionSource.IngestionSettings();
        settings.setTombstoneAfterMissedRuns(1);
        source.setSettings(settings);
        return source;
    }

    private static RagConfiguration knowledgeBase() {
        var config = new RagConfiguration();
        config.setName("kb");
        config.setChunkSize(400);
        config.setChunkOverlap(0);
        return config;
    }

    private IngestionReport run() {
        return pipeline.run(KB, knowledgeBase(), source(), Mode.INGEST);
    }

    private boolean tombstoned(String id) {
        return stateStore.lookup(IngestionPipeline.stateKey(KB, source()), id).orElseThrow().tombstoned();
    }

    @Test
    @DisplayName("a source refused for its size reads past maxFiles, and finds the deletions behind it")
    void aRefusedSizeReadsPastMaxFiles() throws Exception {
        when(graph.getJson(any(), eq(START))).thenReturn(json("{'value':[" + file("i1", "leave.txt", "c1") + ","
                + file("i2", "travel.txt", "c1") + "],'@odata.deltaLink':'" + LINK_1 + "'}"));
        run();
        when(graph.getJson(any(), eq(LINK_1))).thenReturn(json("{'value':[" + file("i1", "leave.txt", "c2")
                + "],'@odata.nextLink':'" + LINK_2 + "'}"));
        when(graph.getJson(any(), eq(LINK_2))).thenReturn(json("{'value':[{'id':'i2','deleted':{}}],'@odata.deltaLink':'"
                + LINK_2 + "'}"));
        // A second source too large for the in-memory store refuses the whole knowledge
        // base.
        var large = new IngestionSource();
        large.setId("large");
        large.setName("large");
        large.setWeb(new IngestionSource.WebSource());
        large.getWeb().setStartUrl("https://example.com/");
        large.getWeb().setMaxPages(KnowledgeBaseSizing.LARGE_SOURCE_DOCUMENTS + 1);
        RagConfiguration refused = knowledgeBase();
        refused.setSources(List.of(large));
        IngestionSource source = source();
        source.getMicrosoft365Files().setMaxFiles(1);

        String embeddedBefore = embeddingStore.segmentsOf("i1").get(0).text();
        clearInvocations(model);

        IngestionReport report = pipeline.run(KB, refused, source, Mode.INGEST);

        assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        assertTrue(report.message().contains("in-memory vector store cannot hold"), report.message());
        verify(model, never()).embedAll(any());
        assertEquals(embeddedBefore, embeddingStore.segmentsOf("i1").get(0).text());
        assertTrue(tombstoned("i2"));
        assertTrue(embeddingStore.segmentsOf("i2").isEmpty());
        assertTrue(stateStore.cursors(IngestionPipeline.stateKey(KB, source())).getFirst().cursor().contains("token=one"));
    }

    @Test
    @DisplayName("listed once, then followed by its delta link: only changes are fetched, deletions applied")
    void listOnceThenFollowTheDelta() throws Exception {
        when(graph.getJson(any(), eq(START))).thenReturn(json("{'value':[" + file("i1", "leave.txt", "c1") + ","
                + file("i2", "travel.txt", "c1") + "],'@odata.deltaLink':'" + LINK_1 + "'}"));

        IngestionReport first = run();
        assertEquals(IngestionReport.Outcome.COMPLETED, first.outcome(), first.message());
        assertEquals(2, first.documentsIngested());
        assertTrue(stateStore.cursors(IngestionPipeline.stateKey(KB, source())).getFirst().cursor().contains("token=one"));

        when(graph.getJson(any(), eq(LINK_1))).thenReturn(json("{'value':[{'id':'i2','deleted':{}},"
                + file("i3", "remote.txt", "c1") + "],'@odata.deltaLink':'" + LINK_2 + "'}"));
        IngestionReport second = run();

        assertEquals(1, second.documentsIngested(), "only the new file");
        assertEquals(1, second.documentsTombstoned());
        assertTrue(tombstoned("i2"));
        assertTrue(embeddingStore.segmentsOf("i2").isEmpty());
        assertFalse(tombstoned("i1"), "absent from a delta is not deleted");
        verify(graph, times(1)).downloadContent(any(), eq("/drives/b!lib/items/i1/content"), anyLong());
        assertTrue(stateStore.cursors(IngestionPipeline.stateKey(KB, source())).getFirst().cursor().contains("token=two"));
    }

    @Test
    @DisplayName("a file renamed without a content change gets its new title and link, and is not downloaded again")
    void renamedFileGetsItsNewCitation() throws Exception {
        when(graph.getJson(any(), eq(START)))
                .thenReturn(json("{'value':[" + file("i1", "leave.txt", "c1") + "],'@odata.deltaLink':'" + LINK_1 + "'}"));
        run();
        when(graph.getJson(any(), eq(LINK_1)))
                .thenReturn(json("{'value':[" + file("i1", "leave-policy.txt", "c1") + "],'@odata.deltaLink':'" + LINK_2 + "'}"));

        IngestionReport renamed = run();

        assertEquals(IngestionReport.Outcome.COMPLETED, renamed.outcome(), renamed.message());
        assertEquals(0, renamed.documentsIngested());
        verify(graph, times(1)).downloadContent(any(), eq("/drives/b!lib/items/i1/content"), anyLong());
        var metadata = embeddingStore.segmentsOf("i1").getFirst().metadata();
        assertEquals("leave-policy.txt", metadata.getString(IngestionPipeline.METADATA_TITLE));
        assertEquals("https://contoso.sharepoint.com/HR/leave-policy.txt", metadata.getString(IngestionPipeline.METADATA_URL));
    }

    @Test
    @DisplayName("startFromLatest starts from now on a fresh source, and lists in full once it holds documents")
    void startFromLatestOnlyWhileFresh() throws Exception {
        var source = source();
        source.getMicrosoft365Files().setStartFromLatest(true);
        when(graph.getJson(any(), eq(START + "?token=latest"))).thenReturn(json("{'value':[],'@odata.deltaLink':'" + LINK_1 + "'}"));
        when(graph.getJson(any(), eq(LINK_1)))
                .thenReturn(json("{'value':[" + file("i1", "a.txt", "c1") + "],'@odata.deltaLink':'" + LINK_2 + "'}"));
        pipeline.run(KB, knowledgeBase(), source, Mode.INGEST);
        pipeline.run(KB, knowledgeBase(), source, Mode.INGEST);
        assertFalse(tombstoned("i1"));

        // The operator resets the cursor: with a document held, "from now" would skip
        // whatever changed since, so the library is listed in full.
        assertTrue(pipeline.resetCursors(KB, knowledgeBase(), source));
        when(graph.getJson(any(), eq(START))).thenReturn(json("{'value':[" + file("i1", "a.txt", "c1") + "],"
                + "'@odata.deltaLink':'" + LINK_2 + "'}"));
        pipeline.run(KB, knowledgeBase(), source, Mode.INGEST);

        verify(graph, times(1)).getJson(any(), eq(START + "?token=latest"));
        verify(graph, times(1)).getJson(any(), eq(START));
    }

    @Test
    @DisplayName("files go through the work table: a throttled download is deferred and the delta cursor moves on")
    void throttledDownloadIsQueuedNotHeld() throws Exception {
        when(graph.getJson(any(), eq(START))).thenReturn(json("{'value':[" + file("i1", "a.txt", "c1") + ","
                + file("i2", "b.txt", "c1") + "," + file("i3", "c.txt", "c1") + "],'@odata.deltaLink':'" + LINK_1 + "'}"));
        when(graph.downloadContent(any(), eq("/drives/b!lib/items/i2/content"), anyLong()))
                .thenThrow(new GraphException(GraphException.Kind.THROTTLED, 429, null, Duration.ofSeconds(30), "throttled", null));

        IngestionReport report = run();

        assertEquals(WebCrawler.StopReason.THROTTLED, report.stopReason(), report.message());
        assertTrue(stateStore.cursors(IngestionPipeline.stateKey(KB, source())).getFirst().cursor().contains("token=one"),
                "the listing queued every file, so the cursor does not wait for the downloads");
        assertEquals(2, stateStore.workCounts(IngestionPipeline.stateKey(KB, source()), Instant.now()).outstanding(),
                "i2 deferred to the time Graph named, i3 still queued");
        verify(graph, never()).downloadContent(any(), eq("/drives/b!lib/items/i3/content"), anyLong());
    }

    @Test
    @DisplayName("an expired delta link lists the library again in the same run and reconciles what vanished")
    void expiredLinkListsAgain() throws Exception {
        when(graph.getJson(any(), eq(START)))
                .thenReturn(json("{'value':[" + file("i1", "a.txt", "c1") + "," + file("i2", "b.txt", "c1") + "],"
                        + "'@odata.deltaLink':'" + LINK_1 + "'}"))
                .thenReturn(json("{'value':[" + file("i1", "a.txt", "c1") + "],'@odata.deltaLink':'" + LINK_2 + "'}"));
        run();
        when(graph.getJson(any(), eq(LINK_1)))
                .thenThrow(new GraphException(GraphException.Kind.CURSOR_INVALID, 410, "resyncRequired", null, "gone", null));

        IngestionReport report = run();

        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), report.message());
        assertTrue(tombstoned("i2"), "the full listing that replaced the expired link no longer has it");
        assertEquals(1, report.documentsUnchanged(), "i1, unchanged by cTag, is not downloaded again");
    }
}
