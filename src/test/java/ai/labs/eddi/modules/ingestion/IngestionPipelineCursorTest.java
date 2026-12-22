/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.PartitionCursor;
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
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Stored cursors and multi-partition runs in {@link IngestionPipeline}: where a
 * partition resumes, when the cursor may move, and when it is ignored.
 */
class IngestionPipelineCursorTest {

    private static final String KB_RESOURCE_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";

    /** The in-memory store, with two failures a test can switch on. */
    private static class FaultyStore extends InMemoryIngestionStateStore {
        boolean failMarkTombstoned;
        boolean failActiveRun;
        boolean failSeen;
        /** A successor took the source over: the run's fenced clear matches nothing. */
        boolean runLost;
        /** Makes every stored cursor read as a listing begun long ago. */
        boolean cursorsAged;

        @Override
        public synchronized List<PartitionCursor> cursors(String sourceId) {
            var stored = super.cursors(sourceId);
            return !cursorsAged
                    ? stored
                    : stored.stream().map(cursor -> new PartitionCursor(cursor.partitionId(), cursor.cursor(), Instant.EPOCH,
                            cursor.updatedAt())).toList();
        }

        @Override
        public synchronized boolean clearCursorOwnedBy(String sourceId, String partitionId, String runId) {
            return !runLost && super.clearCursorOwnedBy(sourceId, partitionId, runId);
        }

        @Override
        public synchronized void recordSeen(String sourceId, String documentId, String runId) {
            if (failSeen) {
                throw new IllegalStateException("state store unavailable");
            }
            super.recordSeen(sourceId, documentId, runId);
        }
        /** The outstanding work rows of the source at each cursor save, in order. */
        final List<Long> outstandingAtSave = new ArrayList<>();

        @Override
        public synchronized boolean saveCursor(String sourceId, String partitionId, String cursor, Instant listingStartedAt,
                                               String runId) {
            if (runLost) {
                return false;
            }
            outstandingAtSave.add(workCounts(sourceId, Instant.now()).outstanding());
            return super.saveCursor(sourceId, partitionId, cursor, listingStartedAt, runId);
        }

        @Override
        public synchronized void markTombstoned(String sourceId, List<String> documentIds) {
            if (failMarkTombstoned) {
                throw new IllegalStateException("state store unavailable");
            }
            super.markTombstoned(sourceId, documentIds);
        }

        @Override
        public synchronized Optional<String> startRun(String sourceId, Instant staleAfter) {
            // The double's own claim reads activeRun; the failure is meant for the
            // pipeline's ownership checks, not for claiming the run.
            boolean armed = failActiveRun;
            failActiveRun = false;
            try {
                return super.startRun(sourceId, staleAfter);
            } finally {
                failActiveRun = armed;
            }
        }

        @Override
        public synchronized Optional<IngestionRun> activeRun(String sourceId) {
            if (failActiveRun) {
                throw new IllegalStateException("state store unavailable");
            }
            return super.activeRun(sourceId);
        }
    }

    private FaultyStore stateStore;
    private RecordingEmbeddingStore embeddingStore;
    private EmbeddingStoreFactory storeFactory;
    private EmbeddingModelFactory modelFactory;
    private SimpleMeterRegistry meters;

    @BeforeEach
    void setUp() {
        stateStore = new FaultyStore();
        embeddingStore = new RecordingEmbeddingStore();
        storeFactory = mock(EmbeddingStoreFactory.class);
        modelFactory = mock(EmbeddingModelFactory.class);
        meters = new SimpleMeterRegistry();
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

    /** One entry of a page: a document to upsert, or a deletion. */
    private record Entry(String id, boolean delete) {
        static Entry upsert(String id) {
            return new Entry(id, false);
        }

        static Entry delete(String id) {
            return new Entry(id, true);
        }
    }

    /**
     * A delta-style connector (Graph's shape): a partition is a list of pages, the
     * cursor is the index of the next page, and discovery from no cursor is a full
     * listing. A checkpoint follows every page.
     */
    private static class Feed implements SourceConnector {
        final Map<String, List<List<Entry>>> pages = new HashMap<>();
        List<Partition> partitions = List.of(Partition.IMPLICIT);
        final Set<String> transientIds = new HashSet<>();
        /** Documents whose download now has no text at all. */
        final Set<String> blankIds = new HashSet<>();
        /** Items too large to queue: processed where they are found. */
        final Set<String> hugeIds = new HashSet<>();
        /** Documents whose text changed since the first run. */
        final Set<String> changedIds = new HashSet<>();
        final Set<String> failingPartitions = new HashSet<>();
        /** Partitions whose stored cursor the provider no longer accepts. */
        final Set<String> expiredCursors = new HashSet<>();
        final List<String> cursorsSeen = new ArrayList<>();
        /** Reports a full listing even when it resumed from a cursor. */
        boolean claimsFullWhenResumed;
        /**
         * Reports FULL_TRAVERSAL rather than FULL_LISTING for a discovery from nothing.
         */
        boolean traversal;
        /**
         * Catches a per-item exception and carries on, as a lenient connector might.
         */
        boolean swallowItemErrors;
        /** Checkpoints a cursor longer than the store keeps. */
        boolean oversizedCursors;
        /**
         * Throws THROTTLED when discovery reaches this page index of a partition;
         * negative for never.
         */
        int throttleAtPage = -1;
        /** Documents whose download the provider throttles past every retry. */
        final Set<String> throttledIds = new HashSet<>();
        /** Documents whose download says they are not there. */
        final Set<String> goneIds = new HashSet<>();
        /**
         * Documents whose download answers as Google Drive's does for a 404: a failure
         * to look, caused by not-found.
         */
        final Set<String> unreadableIds = new HashSet<>();
        /** Documents whose download the credential itself is refused for. */
        final Set<String> refusedIds = new HashSet<>();
        /** Every document fetched, in order. */
        final List<String> fetched = new ArrayList<>();

        private String cursorFor(int next) {
            return oversizedCursors ? "x".repeat(IIngestionStateStore.MAX_CURSOR_LENGTH + 1) : String.valueOf(next);
        }

        Feed page(String partitionId, Entry... entries) {
            pages.computeIfAbsent(partitionId, k -> new ArrayList<>()).add(List.of(entries));
            return this;
        }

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
            String partitionId = context.partition().id();
            if (failingPartitions.contains(partitionId)) {
                throw new SourceException(new SourceError.Auth("access revoked"));
            }
            Optional<String> cursor = context.cursor();
            cursorsSeen.add(partitionId + "=" + cursor.orElse("none"));
            if (cursor.isPresent() && expiredCursors.remove(partitionId)) {
                throw new SourceException(new SourceError.CursorInvalid("resyncRequired"));
            }
            List<List<Entry>> feed = pages.getOrDefault(partitionId, List.of());
            int start = cursor.map(Integer::parseInt).orElse(0);
            for (int i = start; i < feed.size(); i++) {
                if (context.isCancelled()) {
                    return new DiscoveryResult(StopReason.CANCELLED, Coverage.PARTIAL, null, null);
                }
                if (i == throttleAtPage) {
                    throw new SourceException(new SourceError.Throttled("429 past the retry budget", Duration.ofSeconds(60)));
                }
                for (Entry entry : feed.get(i)) {
                    try {
                        context.accept(entry.delete()
                                ? WorkItem.delete(entry.id(), context.partition())
                                : WorkItem.upsert(entry.id(), null, context.partition(),
                                        hugeIds.contains(entry.id()) ? Map.of("name", "x".repeat(20_000)) : null));
                    } catch (RuntimeException e) {
                        if (!swallowItemErrors) {
                            throw e;
                        }
                    }
                }
                context.checkpoint(cursorFor(i + 1));
            }
            Coverage full = traversal ? Coverage.FULL_TRAVERSAL : Coverage.FULL_LISTING;
            return new DiscoveryResult(StopReason.COMPLETED,
                    cursor.isPresent() && !claimsFullWhenResumed ? Coverage.INCREMENTAL : full, null,
                    cursorFor(feed.size()));
        }

        @Override
        public SourceDocument fetch(WorkItem item, SourceContext context) throws SourceException {
            fetched.add(item.documentId());
            if (throttledIds.contains(item.documentId())) {
                throw new SourceException(new SourceError.Throttled("429 on the download", Duration.ofSeconds(30)));
            }
            if (goneIds.contains(item.documentId())) {
                throw new SourceException(new SourceError.NotFound("404"));
            }
            if (unreadableIds.contains(item.documentId())) {
                throw new SourceException(new SourceError.Auth("no longer served (404)"),
                        new SourceException(new SourceError.NotFound("404")));
            }
            if (refusedIds.contains(item.documentId())) {
                throw new SourceException(new SourceError.Auth("credential refused"));
            }
            if (transientIds.contains(item.documentId())) {
                throw new SourceException(new SourceError.Transient("timeout"));
            }
            if (blankIds.contains(item.documentId())) {
                return new SourceDocument(item.documentId(), new Content.Text(""), null, null, false, Map.of());
            }
            return new SourceDocument(item.documentId(),
                    new Content.FileBytes(((changedIds.contains(item.documentId()) ? "New text of " : "Text of ") + item.documentId())
                            .getBytes(StandardCharsets.UTF_8),
                            "text/plain"),
                    null, null, false,
                    Map.of(SourceMetadataKeys.TITLE, "Title " + item.documentId(),
                            SourceMetadataKeys.CITATION_URL, "doc:" + item.documentId()));
        }
    }

    /**
     * Whether listing queues what it finds for the drain (the default) or processes
     * each document where it was found — the path a preview and an item too large
     * to queue still take, and the one a held cursor is about.
     */
    private boolean queueWork = true;

    private IngestionPipeline pipeline(SourceConnector connector) {
        IngestionPipeline pipeline = new IngestionPipeline(SourceConnectors.of(connector), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), modelFactory, storeFactory, meters);
        pipeline.queueWork = queueWork;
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
        return source(null);
    }

    private static IngestionSource source(Integer maxSegmentsPerRun) {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        var source = new IngestionSource();
        source.setId("src-1");
        source.setName("feed");
        source.setWeb(web);
        var settings = new IngestionSource.IngestionSettings();
        settings.setTombstoneAfterMissedRuns(1);
        settings.setMaxSegmentsPerRun(maxSegmentsPerRun);
        source.setSettings(settings);
        return source;
    }

    private static String key() {
        return IngestionPipeline.stateKey(KB_RESOURCE_ID, source());
    }

    private IngestionReport run(Feed feed) {
        return run(feed, source());
    }

    private IngestionReport run(Feed feed, IngestionSource source) {
        return pipeline(feed).run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);
    }

    private String storedCursor(String partitionId) {
        return stateStore.cursors(key()).stream().filter(c -> c.partitionId().equals(partitionId))
                .map(PartitionCursor::cursor).findFirst().orElse(null);
    }

    private double resets(String reason) {
        Counter counter = meters.find("eddi.ingestion.cursor.resets").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private boolean tombstoned(String documentId) {
        return stateStore.lookup(key(), documentId).orElseThrow().tombstoned();
    }

    @Test
    @DisplayName("the cursor a run ends with is handed back next run, which applies only the changes")
    void cursorIsStoredAndResumed() {
        var feed = new Feed().page("default", Entry.upsert("a")).page("default", Entry.upsert("b"));
        IngestionReport first = run(feed);
        assertEquals(2, first.documentsIngested());
        assertEquals("2", storedCursor("default"));

        feed.page("default", Entry.upsert("c"));
        IngestionReport second = run(feed);

        assertEquals(List.of("default=none", "default=2"), feed.cursorsSeen);
        assertEquals(1, second.documentsSeen(), "only the new page is discovered");
        assertEquals(1, second.documentsIngested());
        assertEquals("3", storedCursor("default"));
    }

    @Test
    @DisplayName("an incremental run concludes nothing from absence; a delete in the feed tombstones at once")
    void incrementalRunTombstonesOnlyExplicitDeletes() {
        var feed = new Feed().page("default", Entry.upsert("a"), Entry.upsert("b"));
        run(feed);

        feed.page("default", Entry.delete("b"));
        IngestionReport second = run(feed);

        assertFalse(tombstoned("a"), "a was not in the feed, which is not evidence it is gone");
        assertTrue(tombstoned("b"));
        assertEquals(1, second.documentsTombstoned());
    }

    @Test
    @DisplayName("a transient failure where the document was found holds the cursor at the page before it")
    void transientFailureHoldsTheCursor() {
        queueWork = false;
        var feed = new Feed().page("default", Entry.upsert("a"))
                .page("default", Entry.upsert("b"))
                .page("default", Entry.upsert("c"));
        feed.transientIds.add("b");

        run(feed);

        // Page 0 settled, so "1" is stored; b failed on page 1, so neither "2", "3"
        // nor the final cursor may pass it.
        assertEquals("1", storedCursor("default"));
        assertEquals(1, meters.find("eddi.ingestion.cursor.held").counter().count());

        feed.transientIds.clear();
        IngestionReport replay = run(feed);
        assertEquals("default=1", feed.cursorsSeen.get(1), "the next run replays from the held checkpoint");
        assertEquals(1, replay.documentsIngested(), "b, now readable");
        assertEquals(1, replay.documentsUnchanged(), "c, recorded last run, costs no embedding");
        assertEquals("3", storedCursor("default"));
    }

    @Test
    @DisplayName("a document deferred by the segment budget where it was found holds the cursor")
    void budgetDeferralHoldsTheCursor() {
        queueWork = false;
        var feed = new Feed().page("default", Entry.upsert("a"), Entry.upsert("b"))
                .page("default", Entry.upsert("c"));

        IngestionReport first = run(feed, source(1));
        assertEquals(1, first.documentsIngested());
        assertNull(storedCursor("default"), "b was deferred on page 0, so no cursor may pass it");

        IngestionReport second = run(feed, source(1));
        assertEquals(1, second.documentsIngested(), "b");
        assertEquals("1", storedCursor("default"), "page 0 is settled now; c waits for the next run");

        run(feed, source(1));
        assertEquals("default=1", feed.cursorsSeen.get(2), "the third run resumes from the checkpoint");
        assertFalse(embeddingStore.segmentsOf("c").isEmpty());
    }

    @Test
    @DisplayName("a change feed's cursor does not pass a document the budget deferred where it was found")
    void budgetDeferralHoldsACommittedCursor() {
        List<Boolean> committed = new ArrayList<>();
        var connector = new Feed() {
            @Override
            public DiscoveryResult discover(DiscoveryContext context) {
                for (String id : List.of("a", "b")) {
                    context.accept(WorkItem.prefetched(new SourceDocument(id, new Content.Text("Text of " + id), "v1",
                            null, false, Map.of(SourceMetadataKeys.CITATION_URL, "doc:" + id)), context.partition()));
                }
                committed.add(context.commitCursor("1"));
                return new DiscoveryResult(StopReason.COMPLETED, Coverage.INCREMENTAL, null, null, null);
            }
        };

        run(connector, source(1));

        assertEquals(List.of(false), committed, "b was deferred, and a change feed reports it only once");
        assertNull(storedCursor("default"));
    }

    @Test
    @DisplayName("a change feed's cursor does not pass a document whose processing threw and was swallowed")
    void aSwallowedItemErrorHoldsACommittedCursor() {
        List<Boolean> committed = new ArrayList<>();
        var connector = new Feed() {
            @Override
            public DiscoveryResult discover(DiscoveryContext context) {
                try {
                    context.accept(WorkItem.unchanged("a", context.partition()));
                } catch (RuntimeException ignored) {
                    // A lenient connector carries on.
                }
                committed.add(context.commitCursor("1"));
                return new DiscoveryResult(StopReason.COMPLETED, Coverage.INCREMENTAL, null, null, null);
            }
        };
        stateStore.failSeen = true;

        run(connector, source());

        assertEquals(List.of(false), committed);
    }

    @Test
    @DisplayName("a preview reads the stored cursor but never writes one")
    void previewWritesNoCursor() {
        var feed = new Feed().page("default", Entry.upsert("a"));
        pipeline(feed).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.PREVIEW);
        assertTrue(stateStore.cursors(key()).isEmpty());

        run(feed);
        feed.page("default", Entry.upsert("b"));
        pipeline(feed).run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.PREVIEW);
        assertEquals("default=1", feed.cursorsSeen.get(2));
        assertEquals("1", storedCursor("default"));
    }

    @Test
    @DisplayName("a cursor the provider rejects is cleared and the partition listed in full in the same run")
    void invalidCursorRelistsInFull() {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);
        feed.expiredCursors.add("default");

        IngestionReport report = run(feed);

        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome());
        assertEquals(List.of("default=none", "default=1", "default=none"), feed.cursorsSeen);
        assertEquals(1, report.documentsUnchanged());
        assertEquals("1", storedCursor("default"));
        assertEquals(1.0, resets(IngestionPipeline.CURSOR_RESET_INVALID));
    }

    @Test
    @DisplayName("a cursor continuing a listing older than fullResyncEveryDays is ignored, and absence reconciled")
    void fullResyncWhenDue() {
        var feed = new Feed().page("default", Entry.upsert("a"), Entry.upsert("b"));
        run(feed);
        // b vanished without the feed ever reporting it: only a full listing notices.
        feed.pages.put("default", new ArrayList<>(List.of(List.of(Entry.upsert("a")))));
        backdateListing("default", "1", Duration.ofDays(8));

        IngestionReport report = run(feed);

        assertEquals("default=none", feed.cursorsSeen.get(1));
        assertTrue(tombstoned("b"));
        assertEquals(1, report.documentsTombstoned());
        assertEquals(1.0, resets(IngestionPipeline.CURSOR_RESET_RESYNC));
        PartitionCursor fresh = stateStore.cursors(key()).get(0);
        assertTrue(fresh.listingStartedAt().isAfter(Instant.now().minus(Duration.ofMinutes(5))),
                "the new listing starts the resync clock again");
    }

    @Test
    @DisplayName("a cursor younger than fullResyncEveryDays is resumed, and the listing start is carried over")
    void noResyncBeforeItIsDue() {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);
        Instant started = backdateListing("default", "1", Duration.ofDays(6));

        run(feed);

        assertEquals("default=1", feed.cursorsSeen.get(1));
        assertEquals(started.toEpochMilli(), stateStore.cursors(key()).get(0).listingStartedAt().toEpochMilli(),
                "advancing a cursor does not restart the listing it continues");
    }

    /** Rewrites a stored cursor as if its listing began {@code age} ago. */
    private Instant backdateListing(String partitionId, String cursor, Duration age) {
        Instant started = Instant.now().minus(age);
        String claim = stateStore.startRun(key()).orElseThrow();
        stateStore.saveCursor(key(), partitionId, cursor, started, claim);
        stateStore.finishRun(new IngestionRun(claim, key(), IngestionRun.Status.MAINTENANCE, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));
        return started;
    }

    @Test
    @DisplayName("several partitions run in one run, each with a cursor of its own")
    void partitionsKeepTheirOwnCursors() {
        var feed = new Feed().page("p1", Entry.upsert("a")).page("p2", Entry.upsert("b"), Entry.upsert("c"));
        feed.partitions = List.of(new Partition("p1", null), new Partition("p2", null));

        IngestionReport first = run(feed);
        assertEquals(3, first.documentsIngested());
        assertEquals("1", storedCursor("p1"));
        assertEquals("1", storedCursor("p2"));

        feed.page("p2", Entry.upsert("d"));
        run(feed);
        assertEquals(List.of("p1=none", "p2=none", "p1=1", "p2=1"), feed.cursorsSeen);
        assertEquals("2", storedCursor("p2"));
    }

    @Test
    @DisplayName("an unreadable partition does not stop the others, and nothing is concluded from absence")
    void failedPartitionIsPartial() {
        var feed = new Feed().page("p1", Entry.upsert("a")).page("p2", Entry.upsert("b"));
        feed.partitions = List.of(new Partition("p1", null), new Partition("p2", null));
        run(feed);
        stateStore.clearCursors(key());

        feed.failingPartitions.add("p1");
        IngestionReport report = run(feed);

        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome());
        assertEquals(1, report.documentsUnchanged(), "p2 still ran");
        assertFalse(tombstoned("a"), "a full listing of p2 says nothing about p1");
        assertTrue(report.tombstoningSkipped());
    }

    @Test
    @DisplayName("when every partition fails, the run fails as a single-partition source always has")
    void everyPartitionFailedFailsTheRun() {
        var feed = new Feed();
        feed.partitions = List.of(new Partition("p1", null), new Partition("p2", null));
        feed.failingPartitions.addAll(List.of("p1", "p2"));

        IngestionReport report = run(feed);

        assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        assertTrue(report.message().contains("access revoked"), report.message());
    }

    @Test
    @DisplayName("one partition listed in full beside one applying a feed trusts no absence anywhere")
    void mixedCoverageTombstonesNothing() {
        var feed = new Feed().page("p1", Entry.upsert("a")).page("p2", Entry.upsert("b"));
        feed.partitions = List.of(new Partition("p1", null), new Partition("p2", null));
        run(feed);
        // p1 lists in full (no cursor), p2 resumes its feed; b is absent from both.
        stateStore.clearCursor(key(), "p1");

        IngestionReport report = run(feed);

        assertFalse(tombstoned("b"));
        assertEquals(0, report.documentsTombstoned());
    }

    @Test
    @DisplayName("the cursor of a partition the source no longer lists is dropped")
    void removedPartitionLosesItsCursor() {
        var feed = new Feed().page("p1", Entry.upsert("a")).page("p2", Entry.upsert("b"));
        feed.partitions = List.of(new Partition("p1", null), new Partition("p2", null));
        run(feed);

        feed.partitions = List.of(new Partition("p1", null));
        run(feed);

        assertNull(storedCursor("p2"), "re-adding p2 must list it in full, not resume past its tombstones");
        assertEquals("1", storedCursor("p1"));
        assertEquals(1.0, resets(IngestionPipeline.CURSOR_RESET_PARTITION_REMOVED));
    }

    @Test
    @DisplayName("the run that first misses a partition deletes nothing of it; a partition that stays gone is reconciled next run")
    void droppedPartitionIsNotDeletedOnTheFirstMiss() {
        var feed = new Feed().page("p1", Entry.upsert("a")).page("p2", Entry.upsert("b"));
        feed.partitions = List.of(new Partition("p1", null), new Partition("p2", null));
        run(feed);

        // p1 lists in full, so only the missing partition can stop the sweep.
        stateStore.clearCursor(key(), "p1");
        feed.partitions = List.of(new Partition("p1", null));
        IngestionReport first = run(feed);

        assertFalse(tombstoned("b"), "a drive left out of one listing is not deleted");
        assertTrue(first.tombstoningSkipped());

        stateStore.clearCursor(key(), "p1");
        run(feed);

        assertTrue(tombstoned("b"), "a partition still gone a run later is reconciled");
    }

    @Test
    @DisplayName("a resync clears every stale cursor, so one unreadable partition does not resync the rest for ever")
    void resyncDoesNotRepeatForAFailingPartition() {
        var feed = new Feed().page("p1", Entry.upsert("a")).page("p2", Entry.upsert("b"));
        feed.partitions = List.of(new Partition("p1", null), new Partition("p2", null));
        run(feed);
        backdateListing("p1", "1", Duration.ofDays(8));
        backdateListing("p2", "1", Duration.ofDays(8));
        feed.failingPartitions.add("p1");

        run(feed);
        assertNull(storedCursor("p1"), "the unreadable partition's stale cursor is gone");
        assertEquals("1", storedCursor("p2"));

        feed.cursorsSeen.clear();
        run(feed);
        assertEquals(List.of("p2=1"), feed.cursorsSeen, "p2 resumes; the resync is not due again");
    }

    @Test
    @DisplayName("a discovery resumed from a cursor is never a full listing, whatever the connector reports")
    void resumedDiscoveryIsIncremental() {
        var feed = new Feed().page("default", Entry.upsert("a"), Entry.upsert("b"));
        run(feed);

        feed.claimsFullWhenResumed = true;
        feed.page("default", Entry.upsert("c"));
        IngestionReport report = run(feed);

        assertFalse(tombstoned("a"), "a and b were listed by the earlier run, not missing from this one");
        assertFalse(tombstoned("b"));
        assertEquals(0, report.documentsTombstoned());
    }

    @Test
    @DisplayName("a state store failing inside accept holds the cursor, even when the connector carries on")
    void failureInsideAcceptHoldsTheCursor() {
        // Inline, not queued: a queued deletion is durable and the drain retries it, so
        // the cursor may pass it.
        queueWork = false;
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);

        feed.swallowItemErrors = true;
        feed.page("default", Entry.delete("a")).page("default", Entry.upsert("b"));
        stateStore.failMarkTombstoned = true;
        run(feed);

        assertEquals("1", storedCursor("default"), "the deletion of a was never recorded");
    }

    @Test
    @DisplayName("a deletion dropped because ownership could not be verified holds the cursor")
    void unverifiedDeletionHoldsTheCursor() {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);

        feed.page("default", Entry.delete("a"));
        stateStore.failActiveRun = true;
        run(feed);
        stateStore.failActiveRun = false;

        assertFalse(tombstoned("a"));
        assertEquals("1", storedCursor("default"), "the next run must see the deletion again");
    }

    @Test
    @DisplayName("a crawl partition that learned nothing is not covered because another partition ingested")
    void learnedSomethingIsPerPartition() {
        var feed = new Feed().page("p1", Entry.upsert("a")).page("p2", Entry.upsert("x"));
        feed.partitions = List.of(new Partition("p1", null), new Partition("p2", null));
        feed.traversal = true;
        run(feed);
        stateStore.clearCursors(key());

        // p2 now answers with nothing at all — a challenge page, not a deletion.
        feed.pages.put("p2", new ArrayList<>());
        IngestionReport report = run(feed);

        assertFalse(tombstoned("x"));
        assertEquals(0, report.documentsTombstoned());
    }

    @Test
    @DisplayName("a cursor too long to store clears the old one, so the next run lists in full instead of stalling")
    void oversizedCursorClearsTheOldOne() {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);
        assertEquals("1", storedCursor("default"));

        feed.oversizedCursors = true;
        feed.page("default", Entry.upsert("b"));
        run(feed);

        assertNull(storedCursor("default"));
        assertEquals(1, meters.find("eddi.ingestion.cursor.held").counter().count());
    }

    @Test
    @DisplayName("an oversized cursor from a run that lost the source leaves the successor's checkpoint")
    void oversizedCursorOfALostRunClearsNothing() {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);
        feed.oversizedCursors = true;
        feed.page("default", Entry.upsert("b"));
        stateStore.runLost = true;

        run(feed);

        assertEquals("1", storedCursor("default"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"partition removed", "resync due", "cursor no longer valid"})
    @DisplayName("a run that lost the source clears nothing of its successor's checkpoint")
    void aLostRunKeepsTheSuccessorsCheckpoint(String reason) {
        var feed = new Feed().page("default", Entry.upsert("a")).page("gone", Entry.upsert("g"));
        feed.partitions = List.of(new Partition("default", null), new Partition("gone", null));
        run(feed);
        assertEquals("1", storedCursor("gone"));
        switch (reason) {
            case "partition removed" -> feed.partitions = List.of(new Partition("default", null));
            case "resync due" -> stateStore.cursorsAged = true;
            default -> feed.expiredCursors.add("gone");
        }
        stateStore.runLost = true;

        run(feed);

        assertEquals("1", storedCursor("gone"));
    }

    @Test
    @DisplayName("a refused removal of a document that now has no text keeps its work queued")
    void aRefusedWithdrawalKeepsTheWork() {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);
        feed.page("default", Entry.upsert("a"));
        feed.blankIds.add("a");
        embeddingStore.withRefusedRemoval();

        run(feed);

        assertEquals(1, stateStore.workCounts(key(), Instant.now()).outstanding());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    @DisplayName("a live item too large to queue withdraws the deletion queued before it")
    void anInlineLiveItemWithdrawsTheDeletion(boolean samePage, boolean changed) {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);
        if (samePage) {
            feed.page("default", Entry.delete("a"), Entry.upsert("a"));
        } else {
            feed.page("default", Entry.delete("a")).page("default", Entry.upsert("a"));
        }
        feed.hugeIds.add("a");
        if (changed) {
            feed.changedIds.add("a");
        }

        run(feed);

        assertFalse(embeddingStore.segmentsOf("a").isEmpty());
        assertEquals(0, stateStore.workCounts(key(), Instant.now()).outstanding());
    }

    @ParameterizedTest
    @CsvSource({"gone,false", "gone,true", "unreadable,false", "unreadable,true"})
    @DisplayName("a live item too large to queue that the source no longer serves keeps the deletion queued before it")
    void anInlineItemNoLongerServedKeepsItsDeletion(String how, boolean samePage) {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);
        if (samePage) {
            feed.page("default", Entry.delete("a"), Entry.upsert("a"));
        } else {
            feed.page("default", Entry.delete("a")).page("default", Entry.upsert("a"));
        }
        feed.hugeIds.add("a");
        ("gone".equals(how) ? feed.goneIds : feed.unreadableIds).add("a");

        run(feed);

        assertTrue(embeddingStore.segmentsOf("a").isEmpty(), "deleted or revoked at the source: withdrawn in this run");
        assertTrue(tombstoned("a"));
        assertEquals(0, stateStore.workCounts(key(), Instant.now()).outstanding());
    }

    @ParameterizedTest
    @ValueSource(strings = {"transient", "throttled", "refused"})
    @DisplayName("a fetch that says nothing about the file leaves the live item's chunks, and no deletion behind")
    void anInlineItemThatCouldNotBeFetchedKeepsItsChunks(String how) {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);
        feed.page("default", Entry.delete("a"), Entry.upsert("a"));
        feed.hugeIds.add("a");
        switch (how) {
            case "transient" -> feed.transientIds.add("a");
            case "throttled" -> feed.throttledIds.add("a");
            default -> feed.refusedIds.add("a");
        }

        run(feed);

        assertFalse(embeddingStore.segmentsOf("a").isEmpty());
        assertFalse(tombstoned("a"));
        assertEquals(0, stateStore.workCounts(key(), Instant.now()).outstanding());
    }

    @Test
    @DisplayName("a deletion reported after a live item whose fetch failed still removes the document")
    void aDeletionAfterAFailedInlineFetchRemovesTheDocument() {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);
        feed.page("default", Entry.upsert("a"), Entry.delete("a"));
        feed.hugeIds.add("a");
        feed.transientIds.add("a");

        run(feed);

        assertTrue(embeddingStore.segmentsOf("a").isEmpty());
        assertTrue(tombstoned("a"));
    }

    @Test
    @DisplayName("a live item too large to queue that is gone, with no deletion queued, is left to the listing")
    void anInlineItemGoneWithoutAQueuedDeletionIsLeftAlone() {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);
        feed.page("default", Entry.upsert("a"));
        feed.hugeIds.add("a");
        feed.goneIds.add("a");

        run(feed);

        assertFalse(embeddingStore.segmentsOf("a").isEmpty());
        assertFalse(tombstoned("a"));
    }

    @Test
    @DisplayName("throttling past the retry budget is a clean partial stop: cursor kept, nothing deleted, no more partitions")
    void throttledIsACleanStop() {
        var feed = new Feed().page("p1", Entry.upsert("a")).page("p1", Entry.upsert("b")).page("p2", Entry.upsert("c"));
        feed.partitions = List.of(new Partition("p1", null), new Partition("p2", null));
        run(feed);
        feed.cursorsSeen.clear();
        stateStore.clearCursors(key());
        feed.throttleAtPage = 1;

        IngestionReport report = run(feed);

        assertEquals(IngestionReport.Outcome.THROTTLED, report.outcome(), report.message());
        assertEquals(WebCrawler.StopReason.THROTTLED, report.stopReason());
        assertEquals(0, report.documentsFailed(), "a throttle is not a failed document");
        assertEquals("1", storedCursor("p1"), "the page before the throttle is kept");
        assertEquals(List.of("p1=none"), feed.cursorsSeen, "p2 is not asked while the provider pushes back");
        assertFalse(tombstoned("c"), "p2 was not looked at");
        assertTrue(report.tombstoningSkipped());
        assertEquals(1.0, meters.find("eddi.ingestion.throttled").counter().count());
    }

    @Test
    @DisplayName("a throttled listing does not start the drain: what it queued waits until the source takes calls again")
    void throttledListingSkipsTheDrain() {
        var feed = new Feed().page("default", Entry.upsert("a")).page("default", Entry.upsert("b"));
        feed.throttleAtPage = 1;

        Instant before = Instant.now();
        IngestionReport report = run(feed);

        assertEquals(List.of(), feed.fetched, "nothing is downloaded from a source that answered 429");
        assertEquals(WebCrawler.StopReason.THROTTLED, report.stopReason());
        assertEquals(IngestionReport.Outcome.THROTTLED, report.outcome());
        assertEquals(0, report.documentsThrottled(), "no document was fetched, so none was throttled");
        assertEquals(1, stateStore.workCounts(key(), Instant.now()).outstanding(), "a stays queued");
        assertNotNull(report.resumeAfter());
        assertFalse(report.resumeAfter().isBefore(before.plus(Duration.ofSeconds(60))),
                "resumes no earlier than the provider asked: " + report.resumeAfter());
        assertEquals("1", storedCursor("default"), "the page before the throttle is kept");
    }

    @Test
    @DisplayName("a throttled download stops the run: nothing more is fetched, the cursor holds, nothing is deleted")
    void throttledFetchStopsTheRun() {
        // A download where the document was found: a preview, or an item too large to
        // queue. Queued downloads are the drain's; see the test below.
        queueWork = false;
        var feed = new Feed().page("p1", Entry.upsert("a")).page("p2", Entry.upsert("z"));
        feed.partitions = List.of(new Partition("p1", null), new Partition("p2", null));
        run(feed);
        assertEquals("1", storedCursor("p1"));
        feed.page("p1", Entry.upsert("b"), Entry.upsert("c"), Entry.upsert("d")).page("p1", Entry.upsert("e"));
        feed.throttledIds.add("c");
        feed.fetched.clear();
        feed.cursorsSeen.clear();

        IngestionReport report = run(feed);

        assertEquals(List.of("b", "c"), feed.fetched, "nothing is asked of a provider that answered 429");
        assertEquals(WebCrawler.StopReason.THROTTLED, report.stopReason());
        assertEquals("1", storedCursor("p1"), "the cursor stays before the throttled document");
        assertEquals(List.of("p1=1"), feed.cursorsSeen, "p2 is not asked either");
        assertFalse(tombstoned("z"));
        assertTrue(report.tombstoningSkipped());
    }

    @Test
    @DisplayName("a checkpoint writes the work its page queued before the cursor passes it")
    void checkpointWritesQueuedWorkFirst() {
        var feed = new Feed().page("default", Entry.upsert("a"), Entry.upsert("b"))
                .page("default", Entry.upsert("c"));

        run(feed);

        // Written in pages of up to 1,000 otherwise: a crash after the first checkpoint
        // would leave a cursor past a and b with nothing queued for them, and a change
        // feed never reports them again.
        assertEquals(2L, stateStore.outstandingAtSave.get(0), "a and b are in the work table at the first checkpoint");
        assertEquals("2", storedCursor("default"));
        assertFalse(embeddingStore.segmentsOf("c").isEmpty(), "the drain then embedded them");
    }

    @Test
    @DisplayName("a queued document that fails transiently does not hold the cursor; the work table retries it")
    void queuedTransientFailureLeavesTheCursorToTheWorkTable() {
        var feed = new Feed().page("default", Entry.upsert("a"))
                .page("default", Entry.upsert("b"))
                .page("default", Entry.upsert("c"));
        feed.transientIds.add("b");

        run(feed);

        assertEquals("3", storedCursor("default"), "b is durable in the work table, so the cursor moves on");
        assertEquals(1, stateStore.workCounts(key(), Instant.now()).outstanding(), "b waits for its retry");
        assertNull(meters.find("eddi.ingestion.cursor.held").counter());
        assertTrue(embeddingStore.segmentsOf("b").isEmpty());
        assertFalse(embeddingStore.segmentsOf("c").isEmpty());
    }

    @Test
    @DisplayName("a queued download the source throttles is deferred, and the drain stops")
    void queuedThrottledDownloadIsDeferred() {
        var feed = new Feed().page("p1", Entry.upsert("a")).page("p2", Entry.upsert("z"));
        feed.partitions = List.of(new Partition("p1", null), new Partition("p2", null));
        run(feed);
        feed.page("p1", Entry.upsert("b"), Entry.upsert("c"), Entry.upsert("d")).page("p1", Entry.upsert("e"));
        feed.throttledIds.add("c");
        feed.fetched.clear();

        IngestionReport report = run(feed);

        assertEquals(List.of("b", "c"), feed.fetched, "nothing more is asked of a source that answered 429");
        assertEquals(WebCrawler.StopReason.THROTTLED, report.stopReason());
        assertEquals("3", storedCursor("p1"), "the listing queued c, d and e; the cursor does not wait for the drain");
        assertEquals(3, stateStore.workCounts(key(), Instant.now()).outstanding(), "c deferred, d and e still queued");
        assertFalse(tombstoned("z"));
    }

    @Test
    @DisplayName("every ingestion meter name keeps one set of tag keys, which Prometheus requires")
    void meterTagKeysAreConsistentForPrometheus() {
        var prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var feed = new Feed().page("default", Entry.upsert("a"));
        IngestionPipeline pipeline = new IngestionPipeline(SourceConnectors.of(feed), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), modelFactory, storeFactory, prometheus);
        pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST);
        feed.expiredCursors.add("default");
        feed.transientIds.add("b");
        feed.page("default", Entry.upsert("b"));
        // A pipeline reset (invalid cursor), an operator reset, an error and a held
        // cursor
        // register under their names from two different code paths.
        assertDoesNotThrow(() -> pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source(), Mode.INGEST));
        assertDoesNotThrow(() -> pipeline.resetCursors(KB_RESOURCE_ID, knowledgeBase(), source()));

        String scrape = prometheus.scrape();
        assertTrue(scrape.contains("eddi_ingestion_cursor_resets_total{knowledgeBase=\"kb\",reason=\"operator\",source=\"feed\",sourceType=\"web\""),
                scrape);
        assertTrue(scrape.contains("reason=\"invalid\""), scrape);
        assertTrue(scrape.contains("eddi_ingestion_errors_total{knowledgeBase=\"kb\",source=\"feed\",sourceType=\"web\""), scrape);
    }

    @Test
    @DisplayName("an operator reset clears every cursor, and is refused while a run holds the source")
    void operatorReset() {
        var feed = new Feed().page("default", Entry.upsert("a"));
        run(feed);
        IngestionPipeline pipeline = pipeline(feed);

        String running = stateStore.startRun(key()).orElseThrow();
        assertFalse(pipeline.resetCursors(KB_RESOURCE_ID, knowledgeBase(), source()), "a run in flight would write it back");
        assertEquals("1", storedCursor("default"));
        stateStore.finishRun(new IngestionRun(running, key(), IngestionRun.Status.COMPLETED, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));

        assertTrue(pipeline.resetCursors(KB_RESOURCE_ID, knowledgeBase(), source()));
        assertTrue(stateStore.cursors(key()).isEmpty());
        assertEquals(1.0, resets(IngestionPipeline.CURSOR_RESET_OPERATOR));

        run(feed);
        assertEquals("default=none", feed.cursorsSeen.get(1));
    }
}
