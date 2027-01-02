/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.OwedRemoval;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.EnqueueOutcome;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkCounts;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkRequest;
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
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.llm.impl.ProviderThrottledException;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.model.output.Response;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The pipeline over the durable work table: a listing queues, the drain claims
 * and processes, and whatever stops a run — a throttle, a crash, a partial
 * listing — leaves the documents in the table rather than losing, failing or
 * removing them.
 */
class IngestionWorkTableTest {

    private static final String KB = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String FOLDERS = "root,folder-a";

    private MortalStore stateStore;
    private RecordingEmbeddingStore embeddingStore;
    private EmbeddingStoreFactory storeFactory;
    private EmbeddingModelFactory modelFactory;
    private Drive drive;
    private Instant clock;
    /** Documents the provider refuses with a throttle, by id. */
    private Predicate<String> throttles = id -> false;
    private final List<String> embedded = new ArrayList<>();
    /** Runs after each embedding call; a test moves the clock with it. */
    private Runnable afterEmbedding = () -> {
    };
    private int maxAttempts = 5;

    @BeforeEach
    void setUp() {
        stateStore = new MortalStore();
        embeddingStore = new RecordingEmbeddingStore();
        storeFactory = mock(EmbeddingStoreFactory.class);
        modelFactory = mock(EmbeddingModelFactory.class);
        clock = Instant.now();
        drive = new Drive();
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any()))
                .thenReturn(new Provider());
    }

    /** Embeds anything, except a document the test says the quota refuses. */
    private final class Provider implements EmbeddingModel {
        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            String documentId = segments.get(0).metadata().getString(IngestionPipeline.METADATA_DOCUMENT_ID);
            if (throttles.test(documentId)) {
                throw new ProviderThrottledException("gemini", Duration.ofMinutes(10), false, null, null);
            }
            embedded.add(documentId);
            afterEmbedding.run();
            return Response.from(segments.stream().map(s -> Embedding.from(new float[]{0.1f})).toList());
        }
    }

    /**
     * A Drive-like source: lists by version token with a folder chain, fetches on
     * demand.
     */
    private static final class Drive implements SourceConnector {
        final Map<String, String> versions = new LinkedHashMap<>();
        final List<String> fetched = new ArrayList<>();
        Coverage coverage = Coverage.FULL_LISTING;
        int discoveries;
        /** Thrown by fetch for these ids. */
        final Map<String, Error> crashes = new LinkedHashMap<>();
        final Set<String> transientFailures = new HashSet<>();
        /** Documents listed with no version token, only the source's own validator. */
        final Map<String, String> validators = new LinkedHashMap<>();
        /**
         * Documents the change feed reports deleted, after everything it lists as
         * changed.
         */
        final List<String> deletes = new ArrayList<>();
        /**
         * Documents the feed reports deleted before it lists the same ones as live
         * again.
         */
        final List<String> deletesBefore = new ArrayList<>();
        /** Documents discovery has already read, so they are processed in place. */
        final List<String> inline = new ArrayList<>();
        /** Those documents have no text. */
        boolean blank;

        @Override
        public String type() {
            return IngestionSource.TYPE_WEB;
        }

        @Override
        public List<Partition> listPartitions(SourceContext context) {
            return List.of(Partition.IMPLICIT);
        }

        @Override
        public DiscoveryResult discover(DiscoveryContext context) {
            discoveries++;
            deletesBefore.forEach(id -> context.accept(WorkItem.delete(id, context.partition())));
            inline.forEach(id -> context.accept(WorkItem.prefetched(new SourceDocument(id, new Content.Text(blank ? "" : "Body of " + id),
                    "v1", null, false, Map.of(SourceMetadataKeys.CITATION_URL, "doc:" + id)), context.partition())));
            versions.forEach((id, version) -> context.accept(WorkItem.upsert(id, version, context.partition(),
                    Map.of("name", id + ".txt"), new WorkItem.Citation("T-" + id, "doc:" + id, FOLDERS))));
            validators.forEach((id, validator) -> context.accept(WorkItem.upsert(id, null, context.partition(),
                    Map.of("name", id + ".txt", "version", validator),
                    new WorkItem.Citation("T-" + id, "doc:" + id, FOLDERS))));
            deletes.forEach(id -> context.accept(WorkItem.delete(id, context.partition())));
            return new DiscoveryResult(coverage == Coverage.PARTIAL ? StopReason.TIME_LIMIT : StopReason.COMPLETED,
                    coverage, coverage == Coverage.PARTIAL ? "stopped early" : null, null, null);
        }

        @Override
        public SourceDocument fetch(WorkItem item, SourceContext context) throws SourceException {
            fetched.add(item.documentId());
            Error crash = crashes.get(item.documentId());
            if (crash != null) {
                throw crash;
            }
            if (transientFailures.contains(item.documentId())) {
                throw new SourceException(new SourceError.Transient("503", null));
            }
            // The hints and the citation made it through the table.
            assertEquals(item.documentId() + ".txt", item.hints().get("name"));
            assertEquals(FOLDERS, item.citation().folderIds());
            return new SourceDocument(item.documentId(), new Content.Text("Body of " + item.documentId() + " "
                    + item.versionToken()), item.versionToken(), null, false,
                    Map.of(SourceMetadataKeys.TITLE, "T-" + item.documentId(), SourceMetadataKeys.CITATION_URL,
                            "doc:" + item.documentId(), SourceMetadataKeys.FOLDER_IDS, FOLDERS));
        }
    }

    private IngestionPipeline pipeline() {
        var pipeline = new IngestionPipeline(SourceConnectors.of(drive), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), modelFactory, storeFactory,
                new SimpleMeterRegistry());
        pipeline.clock = () -> clock;
        pipeline.maxWorkAttempts = maxAttempts;
        pipeline.claimBatch = 2;
        pipeline.continuations = continuations;
        return pipeline;
    }

    // === removals that are delayed or fail (#1573, #1745) ===

    /** Takes the source from the run in flight, as the reaper does. */
    private void reap() {
        String stale = stateStore.activeRun(sourceKey()).orElseThrow().runId();
        stateStore.finishRun(new IngestionRun(stale, sourceKey(), IngestionRun.Status.CANCELLED, null, clock,
                0, 0, 0, 0, 0, 0, 0.0, "reaped"));
    }

    private boolean tombstoned(String documentId) {
        return stateStore.lookup(sourceKey(), documentId).orElseThrow().tombstoned();
    }

    @Test
    @DisplayName("a deletion that reaches the vector store after a later run published the document again leaves it alone")
    void aDelayedDeletionSparesTheSuccessorsDocument() {
        list("v1", "a", "b");
        run();
        // The first run that misses nothing sweeps what a purge may have left.
        run();
        list("v1", "b");
        embeddingStore.beforeNextRemoval(() -> {
            reap();
            list("v2", "a", "b");
            assertEquals(IngestionReport.Outcome.COMPLETED, run().outcome());
        });

        run();

        assertEquals(1, embeddingStore.segmentsOf("a").size(), "the version the successor published");
        assertTrue(embeddingStore.segmentsOf("a").get(0).text().contains("v2"));
        assertFalse(tombstoned("a"), "nor is it marked gone");
    }

    @Test
    @DisplayName("the same for a deletion the change feed reported")
    void aDelayedFeedDeletionSparesTheSuccessorsDocument() {
        list("v1", "a");
        run();
        list("v1");
        drive.coverage = Coverage.INCREMENTAL;
        drive.deletes.add("a");
        embeddingStore.beforeNextRemoval(() -> {
            reap();
            drive.deletes.clear();
            list("v2", "a");
            run();
        });

        run();

        assertEquals(1, embeddingStore.segmentsOf("a").size());
        assertFalse(tombstoned("a"));
    }

    @Test
    @DisplayName("what a stalled run stores of a known document after its successor is taken back at once")
    void aLatePublishIsTakenBack() {
        list("v1", "a");
        run();
        // As ingested by a release that kept no list of runs.
        stateStore.forgetChunkRuns(sourceKey(), "a");
        list("v2", "a");
        embeddingStore.beforeNextAdd(() -> {
            reap();
            list("v3", "a");
            run();
        });
        run();
        assertEquals(1, embeddingStore.segmentsOf("a").size());
        assertTrue(embeddingStore.segmentsOf("a").getFirst().text().contains("v3"));
        assertFalse(tombstoned("a"));

        list("v3");
        run();

        assertTrue(embeddingStore.segmentsOf("a").isEmpty());
        assertTrue(tombstoned("a"));
    }

    @Test
    @DisplayName("replacing a document late does not take the chunks of the run that took over")
    void aDelayedReplacementSparesTheSuccessorsDocument() {
        list("v1", "a");
        run();
        list("v2", "a");
        embeddingStore.beforeNextRemoval(() -> {
            reap();
            list("v3", "a");
            run();
        });

        run();

        assertTrue(embeddingStore.segmentsOf("a").stream().anyMatch(segment -> segment.text().contains("v3")));
    }

    @Test
    @DisplayName("a document from before its runs were recorded: what a delayed deletion takes is embedded again")
    void aDelayedDeletionOfAnOlderRowIsRepaired() {
        list("v1", "a");
        run();
        run();
        list("v1");
        stateStore.forgetChunkRuns(sourceKey(), "a");
        embeddingStore.beforeNextRemoval(() -> {
            reap();
            list("v2", "a");
            run();
        });
        run();
        assertTrue(embeddingStore.segmentsOf("a").isEmpty(), "matched by its id alone, as before");

        run();

        assertEquals(1, embeddingStore.segmentsOf("a").size());
        assertFalse(tombstoned("a"));
    }

    @Test
    @DisplayName("a delayed sweep names no run it may remove: what it takes from the run that took over is embedded again")
    void aDelayedSweepIsRepaired() {
        list("v1", "a");
        run();
        embeddingStore.beforeNextRemoval(() -> {
            reap();
            list("v2", "a");
            run();
        });
        run();

        run();

        assertEquals(1, embeddingStore.segmentsOf("a").size());
        assertFalse(tombstoned("a"));
    }

    @Test
    @DisplayName("a removal that fails after a complete listing is queued and finished by a continuation")
    void aFailedReconciledRemovalIsRetried() {
        list("v1", "a", "b");
        run();
        list("v1", "b");
        embeddingStore.withFailingRemoval();
        run();
        assertFalse(embeddingStore.segmentsOf("a").isEmpty());
        assertFalse(tombstoned("a"), "still retrievable, so not reported gone");
        assertEquals(1, counts().outstanding());

        embeddingStore.withWorkingRemoval();
        clock = clock.plus(Duration.ofHours(1));
        drive.discoveries = 0;
        run(IngestionRun.Trigger.CONTINUATION);

        assertEquals(0, drive.discoveries);
        assertTrue(embeddingStore.segmentsOf("a").isEmpty());
        assertTrue(tombstoned("a"));
        assertEquals(0, counts().outstanding());
    }

    @Test
    @DisplayName("a page that became empty and could not be removed is finished by a continuation")
    void aFailedBlankedRemovalIsRetried() {
        drive.inline.add("a");
        drive.coverage = Coverage.INCREMENTAL;
        run();
        drive.blank = true;
        embeddingStore.withFailingRemoval();
        run();
        assertFalse(embeddingStore.segmentsOf("a").isEmpty());

        embeddingStore.withWorkingRemoval();
        clock = clock.plus(Duration.ofHours(1));
        run(IngestionRun.Trigger.CONTINUATION);

        assertTrue(embeddingStore.segmentsOf("a").isEmpty());
        assertTrue(tombstoned("a"));
    }

    @Test
    @DisplayName("a queued removal is out of date once the page is crawled again with text")
    void aPageThatCameBackDropsItsQueuedRemoval() {
        drive.inline.add("a");
        drive.coverage = Coverage.INCREMENTAL;
        run();
        drive.blank = true;
        embeddingStore.withFailingRemoval();
        run();
        drive.blank = false;
        embeddingStore.withWorkingRemoval();
        clock = clock.plus(Duration.ofHours(1));

        run();

        assertEquals(1, embeddingStore.segmentsOf("a").size());
        assertFalse(tombstoned("a"));
        assertEquals(0, counts().outstanding());
    }

    @Test
    @DisplayName("a deletion is never given up: past the attempts other work gets, it is tried once a day")
    void deletionsAreNotPoisoned() {
        maxAttempts = 2;
        list("v1", "a");
        run();
        list("v1");
        drive.coverage = Coverage.INCREMENTAL;
        drive.deletes.add("a");
        embeddingStore.withFailingRemoval();
        run();
        for (int day = 0; day < 4; day++) {
            clock = clock.plus(IngestionPipeline.DELETION_RETRY_INTERVAL);
            run(IngestionRun.Trigger.CONTINUATION);
        }
        assertEquals(0, counts().failed());
        assertEquals(1, counts().waiting());
        assertEquals(clock.plus(IngestionPipeline.DELETION_RETRY_INTERVAL), counts().nextAttemptAt());

        embeddingStore.withWorkingRemoval();
        clock = clock.plus(IngestionPipeline.DELETION_RETRY_INTERVAL);
        run(IngestionRun.Trigger.CONTINUATION);

        assertTrue(tombstoned("a"));
    }

    /** "a" is queued with a change nobody got to, then reported deleted. */
    private void aQueuedChangeThenADeletion() {
        list("v1", "a");
        run();
        throttles = id -> true;
        list("v2", "a");
        run();
        throttles = id -> false;
        clock = clock.plus(Duration.ofHours(1));
        assertEquals(1, counts().outstanding());
        list("v2");
        drive.coverage = Coverage.PARTIAL;
        drive.deletes.add("a");
        embedded.clear();
        recordContinuations();
    }

    @Test
    @DisplayName("a deletion that could not be queued is applied by a continuation, which never indexes the older work")
    void anUnqueuedDeletionIsOwed() {
        aQueuedChangeThenADeletion();
        stateStore.queueingDeletionsFails = true;
        run();
        assertEquals(List.of(OwedRemoval.document("a")), stateStore.owedRemovals(sourceKey()));
        assertTrue(embedded.isEmpty());
        assertNotNull(armed.getLast(), "a source without a schedule is woken for it");

        stateStore.queueingDeletionsFails = false;
        clock = clock.plus(Duration.ofHours(1));
        drive.discoveries = 0;
        run(IngestionRun.Trigger.CONTINUATION);

        assertEquals(0, drive.discoveries);
        assertTrue(embedded.isEmpty(), "the queued change is older than the deletion");
        assertTrue(embeddingStore.segmentsOf("a").isEmpty());
        assertTrue(tombstoned("a"));
        assertEquals(List.of(), stateStore.owedRemovals(sourceKey()));
    }

    @Test
    @DisplayName("while the deletion still cannot be queued, no later run indexes the older work")
    void anOwedDeletionHoldsTheOlderWorkBack() {
        aQueuedChangeThenADeletion();
        stateStore.queueingDeletionsFails = true;
        stateStore.cancelFails = true;
        run();
        clock = clock.plus(Duration.ofHours(1));

        run(IngestionRun.Trigger.CONTINUATION);

        assertTrue(embedded.isEmpty());
        assertEquals(List.of(OwedRemoval.document("a")), stateStore.owedRemovals(sourceKey()));
    }

    @Test
    @DisplayName("an owed deletion is not settled by withdrawing the older work while the deletion itself cannot be queued")
    void aWithdrawalAloneDoesNotSettleADeletion() {
        list("v1", "a");
        run();
        list("v1");
        drive.coverage = Coverage.PARTIAL;
        recordContinuations();
        String run = stateStore.startRun(sourceKey()).orElseThrow();
        assertTrue(stateStore.oweRemovals(sourceKey(), run, List.of(OwedRemoval.document("a"))));
        reap();
        stateStore.queueingDeletionsFails = true;

        run();

        assertEquals(List.of(OwedRemoval.document("a")), stateStore.owedRemovals(sourceKey()));
        stateStore.queueingDeletionsFails = false;
        clock = clock.plus(Duration.ofHours(1));
        run(IngestionRun.Trigger.CONTINUATION);
        assertTrue(embeddingStore.segmentsOf("a").isEmpty());
        assertEquals(List.of(), stateStore.owedRemovals(sourceKey()));
    }

    @Test
    @DisplayName("an owed deletion the work table did not take stays owed")
    void aFencedDeletionStaysOwed() {
        aQueuedChangeThenADeletion();
        stateStore.queueingDeletionsFails = true;
        run();
        stateStore.queueingDeletionsFails = false;
        stateStore.deletionsAreFenced = true;
        clock = clock.plus(Duration.ofHours(1));

        run();

        assertEquals(List.of(OwedRemoval.document("a")), stateStore.owedRemovals(sourceKey()));
    }

    @Test
    @DisplayName("a document listed live after its owed deletion is indexed, and the deletion is dropped")
    void aDocumentThatCameBackSettlesItsOwedDeletion() {
        aQueuedChangeThenADeletion();
        stateStore.queueingDeletionsFails = true;
        run();
        stateStore.queueingDeletionsFails = false;
        clock = clock.plus(Duration.ofHours(1));
        drive.deletes.clear();
        list("v3", "a");

        run();

        assertEquals(List.of("a"), embedded);
        assertFalse(tombstoned("a"));
        assertEquals(List.of(), stateStore.owedRemovals(sourceKey()));
    }

    /**
     * What the pipeline armed and withdrew, in order: an instant, or null for a
     * withdrawal.
     */
    private final List<Instant> armed = new ArrayList<>();
    private RagIngestionContinuations continuations = null;

    @Test
    @DisplayName("a page that fails to queue owes no deletion for a document listed live again after it")
    void aDeletionSupersededOnTheSamePageIsNotOwed() {
        list("v1", "a", "b");
        run();
        list("v2", "a");
        drive.deletesBefore.add("a");
        drive.deletesBefore.add("b");
        stateStore.enqueueFailure = new IllegalStateException("page failed");

        assertEquals(IngestionReport.Outcome.FAILED, run().outcome());

        assertEquals(List.of(OwedRemoval.document("b")), stateStore.owedRemovals(sourceKey()));
    }

    private void recordContinuations() {
        continuations = new RagIngestionContinuations(mock(IScheduleStore.class)) {
            @Override
            public void arm(String ragConfigId, String sourceId, Instant at) {
                assertEquals(KB, ragConfigId);
                assertEquals("src-1", sourceId);
                armed.add(at);
            }

            @Override
            public void disarm(String ragConfigId, String sourceId) {
                armed.add(null);
            }
        };
    }

    private IngestionReport run(IngestionRun.Trigger trigger) {
        return pipeline().run(KB, knowledgeBase(), source(), Mode.INGEST, null, trigger);
    }

    private IngestionReport run() {
        return run(IngestionRun.Trigger.MANUAL);
    }

    private void list(String version, String... ids) {
        drive.versions.clear();
        for (String id : ids) {
            drive.versions.put(id, version);
        }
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
        source.setName("work-table");
        source.setWeb(web);
        var settings = new IngestionSource.IngestionSettings();
        settings.setTombstoneAfterMissedRuns(1);
        settings.setVisibleTextOnly(true);
        source.setSettings(settings);
        return source;
    }

    private static String sourceKey() {
        return IngestionPipeline.stateKeyForSourceId(KB, "src-1");
    }

    private WorkCounts counts() {
        return stateStore.workCounts(sourceKey(), clock);
    }

    @Test
    @DisplayName("a listing queues, the drain ingests in the same run, and the chunks keep their folder chain")
    void listingQueuesAndTheDrainIngests() {
        list("v1", "a", "b", "c");

        IngestionReport report = run();

        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome());
        assertEquals(3, report.documentsIngested());
        assertEquals(new WorkCounts(0, 0, 0, 3, 0, null), counts());
        assertEquals(FOLDERS, embeddingStore.segmentsOf("a").get(0).metadata().getString(SourceMetadataKeys.FOLDER_IDS),
                "the retrieval-time folder filter reads this off every drained chunk");

        // Unchanged next time: nothing is queued again or fetched.
        drive.fetched.clear();
        IngestionReport second = run();
        assertEquals(3, second.documentsUnchanged());
        assertTrue(drive.fetched.isEmpty());
    }

    @Test
    @DisplayName("a run whose time ends with documents still queued says TIME_LIMIT, and the last continuation COMPLETED")
    void aDrainCutByTheDeadlineSaysSo() {
        list("v1", "a", "b", "c");
        afterEmbedding = () -> clock = clock.plus(Duration.ofDays(1));

        IngestionReport cut = run();

        assertEquals(IngestionReport.Outcome.COMPLETED, cut.outcome(), "what is left is a continuation's");
        assertEquals(1, cut.documentsIngested());
        assertEquals(2, counts().queued());
        assertEquals(WebCrawler.StopReason.TIME_LIMIT, cut.stopReason());

        run(IngestionRun.Trigger.CONTINUATION);
        IngestionReport last = run(IngestionRun.Trigger.CONTINUATION);

        assertEquals(0, counts().outstanding());
        assertEquals(WebCrawler.StopReason.COMPLETED, last.stopReason(), "the deadline passed with nothing left to do");
    }

    @Test
    @DisplayName("a throttle defers the drained documents to the provider's time: none failed, none removed")
    void aThrottleDefersAndNeverFails() {
        list("v1", "a", "b", "c", "gone");
        run();
        assertEquals(4, embedded.size());

        // Everything changed, "gone" left the source, and the provider now refuses "b".
        list("v2", "a", "b", "c");
        throttles = id -> id.equals("b");
        embedded.clear();
        IngestionReport throttled = run();

        assertEquals(IngestionReport.Outcome.THROTTLED, throttled.outcome());
        assertEquals(WebCrawler.StopReason.THROTTLED, throttled.stopReason());
        assertEquals(0, throttled.documentsFailed(), "a quota is not a document failure");
        assertEquals(1, throttled.documentsThrottled());
        assertNotNull(throttled.resumeAfter());
        assertEquals(1, throttled.documentsTombstoned(),
                "the listing was complete, so the document that left the source is removed regardless");
        assertTrue(stateStore.lookup(sourceKey(), "gone").orElseThrow().tombstoned());
        assertFalse(stateStore.lookup(sourceKey(), "b").orElseThrow().tombstoned(),
                "the deferred document keeps its old vectors");
        assertFalse(stateStore.lookup(sourceKey(), "c").orElseThrow().tombstoned());
        WorkCounts deferred = counts();
        assertEquals(0, deferred.failed());
        assertEquals(1, deferred.waiting(), "b waits for the provider's time");
        assertEquals(1, deferred.queued(), "c, never reached, is still due");
        assertEquals(throttled.resumeAfter(), deferred.nextAttemptAt(),
                "due exactly when the provider takes calls again, not after a failure's backoff");

        // A listing in the meantime must not undo b's deferral.
        throttles = id -> false;
        embedded.clear();
        run();
        assertEquals(List.of("c"), embedded, "re-listing equal work does not make b due early");

        // Once the provider's time has passed, a continuation drains the rest.
        clock = clock.plus(Duration.ofMinutes(15));
        drive.discoveries = 0;
        IngestionReport resumed = run(IngestionRun.Trigger.CONTINUATION);
        assertEquals(0, drive.discoveries, "a continuation drains and lists nothing");
        assertEquals(1, resumed.documentsIngested());
        assertEquals(0, counts().outstanding());
    }

    @Test
    @DisplayName("a run that dies mid-drain loses no document and duplicates none")
    void aCrashLosesNothing() {
        list("v1", "a", "b", "c", "d");
        // The node dies while it fetches "c": nothing after it runs, not even the
        // release of its claims.
        drive.crashes.put("c", new NodeDied());
        stateStore.dead = true;
        var dyingPipeline = pipeline();
        dyingPipeline.claimBatch = 4;
        assertThrows(NodeDied.class, () -> dyingPipeline.run(KB, knowledgeBase(), source(), Mode.INGEST, null,
                IngestionRun.Trigger.MANUAL));
        stateStore.dead = false;
        // What the reaper does to a dead run's row; its claims stay as they were.
        String dead = stateStore.listRuns(sourceKey(), 1).get(0).runId();
        stateStore.finishRun(new IngestionRun(dead, sourceKey(), IngestionRun.Status.FAILED, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, "abandoned"));
        assertEquals(List.of("a", "b"), embedded, "a and b were embedded before the node died");

        // Long after the dead run's claim lease, the next run takes over.
        drive.crashes.clear();
        clock = clock.plus(Duration.ofDays(1));
        IngestionReport next = run(IngestionRun.Trigger.CONTINUATION);

        assertEquals(List.of("a", "b", "c", "d"), embedded.stream().sorted().toList(),
                "every document embedded exactly once");
        assertEquals(2, next.documentsIngested());
        for (String id : List.of("a", "b", "c", "d")) {
            assertEquals(1, embeddingStore.segmentsOf(id).size(), id + " has one set of chunks");
        }
        assertEquals(0, counts().outstanding());
    }

    @Test
    @DisplayName("a deletion listed after a queued change of the same document wins: the content is gone and never fetched")
    void aDeletionWinsOverAQueuedUpsert() {
        list("v1", "a");
        run();
        assertFalse(embeddingStore.segmentsOf("a").isEmpty());

        // The feed reports a changed, then deleted, in one listing; n is new and
        // deleted at once.
        list("v2", "a", "n");
        drive.deletes.addAll(List.of("a", "n"));
        drive.fetched.clear();
        run();

        assertTrue(embeddingStore.segmentsOf("a").isEmpty(), "the deleted document is not retrievable");
        assertTrue(embeddingStore.segmentsOf("n").isEmpty());
        assertFalse(drive.fetched.contains("a") || drive.fetched.contains("n"), "the queued upsert was replaced");
        assertTrue(stateStore.lookup(sourceKey(), "a").orElseThrow().tombstoned());
        assertEquals(0, counts().outstanding());
    }

    @Test
    @DisplayName("a deletion still buffered when the document is found live again, unchanged, is replaced by it: the file survives")
    void aLiveRediscoveryReplacesABufferedDeletion() {
        list("v1", "a");
        run();
        assertFalse(embeddingStore.segmentsOf("a").isEmpty());

        // The feed reports a deleted, then a subtree listing finds it live at the same
        // version.
        drive.deletesBefore.add("a");
        list("v1", "a");
        run();

        assertFalse(embeddingStore.segmentsOf("a").isEmpty(), "the live rediscovery wins over the buffered deletion");
        assertFalse(stateStore.lookup(sourceKey(), "a").orElseThrow().tombstoned());
    }

    @Test
    @DisplayName("a partial listing withdraws no queued work and removes no document")
    void aPartialListingRemovesNothing() {
        list("v1", "a", "b");
        run();
        // "b" changes, but its drain is throttled, so its new version stays queued.
        list("v2", "a", "b");
        throttles = id -> id.equals("b");
        run();
        assertEquals(1, counts().waiting());

        // A listing that stopped early and did not get to "a" or "b".
        throttles = id -> false;
        list("v2");
        drive.coverage = Coverage.PARTIAL;
        IngestionReport partial = run();

        assertEquals(0, partial.documentsTombstoned());
        assertTrue(partial.tombstoningSkipped());
        assertFalse(stateStore.lookup(sourceKey(), "a").orElseThrow().tombstoned());
        assertEquals(1, counts().waiting(), "b's queued work survives a listing that never looked at it");

        // A complete listing that no longer has b withdraws its work.
        drive.coverage = Coverage.FULL_LISTING;
        list("v2", "a");
        run();
        assertEquals(0, counts().outstanding());
    }

    @Test
    @DisplayName("a document that keeps failing is poisoned, and retry-failed queues it again")
    void repeatedFailuresPoison() {
        maxAttempts = 2;
        list("v1", "a", "bad");
        drive.transientFailures.add("bad");

        IngestionReport first = run();
        assertEquals(1, first.documentsFailed());
        assertEquals(1, counts().waiting(), "after one failure it waits for its backoff");

        clock = clock.plus(Duration.ofHours(2));
        run(IngestionRun.Trigger.CONTINUATION);
        assertEquals(1, counts().failed(), "the second failure reaches the cap");
        assertEquals(0, counts().outstanding());
        assertEquals("503", stateStore.lastWorkError(sourceKey(), "bad"));

        drive.transientFailures.clear();
        assertEquals(1, stateStore.retryFailedWork(sourceKey(), clock));
        run(IngestionRun.Trigger.CONTINUATION);
        assertTrue(embedded.contains("bad"));
        assertEquals(0, counts().failed());
    }

    @Test
    @DisplayName("a document with no version token is queued under its validator, so an edit is new work")
    void aNativeDocumentIsQueuedUnderItsValidator() {
        drive.validators.put("native", "rev-1");
        run();
        drive.validators.put("native", "rev-2");
        run();

        List<String> tokens = stateStore.enqueued.stream().map(IngestionWorkQueue.WorkRequest::versionToken).toList();
        assertTrue(tokens.stream().anyMatch(t -> t.contains("rev-1"))
                && tokens.stream().anyMatch(t -> t.contains("rev-2")), String.valueOf(tokens));
    }

    @Test
    @DisplayName("a preview queues nothing")
    void previewQueuesNothing() {
        list("v1", "a", "b");
        pipeline().run(KB, knowledgeBase(), source(), Mode.PREVIEW);
        assertEquals(WorkCounts.NONE, counts());
    }

    @Test
    @DisplayName("continuations: a safety net while listing, then withdrawn once nothing is left")
    void continuationIsArmedAsASafetyNetThenWithdrawn() {
        recordContinuations();
        list("v1", "a", "b");

        run();

        assertTrue(armed.size() >= 2, String.valueOf(armed));
        assertNotNull(armed.get(0), "armed at the first queued document, before any claim");
        assertTrue(armed.get(0).isAfter(clock.plus(Duration.ofMinutes(10))), "for after the claim lease");
        assertNull(armed.get(armed.size() - 1), "withdrawn: the drain finished everything");
    }

    @Test
    @DisplayName("continuations: a page that fails to queue still arms the wake-up before the run fails")
    void aFailedPageStillArmsTheContinuation() {
        recordContinuations();
        list("v1", "a", "b");
        stateStore.enqueueFailure = new IllegalStateException("page failed");

        assertEquals(IngestionReport.Outcome.FAILED, run().outcome());

        assertFalse(armed.isEmpty(), "rows an earlier batch of the page re-armed must have a wake-up");
        assertNotNull(armed.get(armed.size() - 1), "and nothing withdrew it afterwards");
    }

    @Test
    @DisplayName("continuations: after a throttle, armed for when the provider takes calls again")
    void continuationAfterAThrottleWaitsForTheProvider() {
        recordContinuations();
        list("v1", "a", "b");
        throttles = id -> id.equals("a");

        IngestionReport report = run();

        Instant last = armed.get(armed.size() - 1);
        assertNotNull(last, "work is left, so a continuation is armed");
        assertEquals(report.resumeAfter(), last, "not before the provider's time: it would be refused again");
    }

    @Test
    @DisplayName("continuations: none after a budget stop, which leaves the rest to the next run")
    void noContinuationAfterABudgetStop() {
        recordContinuations();
        list("v1", "a", "b", "c");
        IngestionSource budgeted = source();
        budgeted.getSettings().setMaxSegmentsPerRun(1);

        pipeline().run(KB, knowledgeBase(), budgeted, Mode.INGEST, null, IngestionRun.Trigger.MANUAL);

        assertTrue(counts().outstanding() > 0, "the budget left work queued");
        assertNull(armed.get(armed.size() - 1), "and the run withdrew its safety net instead of re-arming");
    }

    @Test
    @DisplayName("a queued deletion is applied by a run whose budget stops on older queued upserts")
    void aDeletionDoesNotWaitBehindBudgetStoppedUpserts() {
        list("v1", "a", "b", "c", "d");
        run();
        list("v2", "a", "b", "c");
        // Still listed, so only the feed's deletion can remove it.
        drive.versions.put("d", "v1");
        IngestionSource budgeted = source();
        budgeted.getSettings().setMaxSegmentsPerRun(1);
        pipeline().run(KB, knowledgeBase(), budgeted, Mode.INGEST, null, IngestionRun.Trigger.MANUAL);
        assertTrue(counts().outstanding() > 0, "upserts stay queued");
        assertFalse(embeddingStore.segmentsOf("d").isEmpty());

        drive.deletes.add("d");
        pipeline().run(KB, knowledgeBase(), budgeted, Mode.INGEST, null, IngestionRun.Trigger.MANUAL);

        assertTrue(embeddingStore.segmentsOf("d").isEmpty(), "the deleted document is not retrievable");
        assertTrue(stateStore.lookup(sourceKey(), "d").orElseThrow().tombstoned());
    }

    @Test
    @DisplayName("a run whose budget was spent while listing still applies its queued deletions")
    void aBudgetSpentWhileListingStillAppliesDeletions() {
        list("v1", "d");
        run();
        list("v1");
        drive.inline.add("a");
        drive.deletes.add("d");
        IngestionSource budgeted = source();
        budgeted.getSettings().setMaxSegmentsPerRun(1);

        pipeline().run(KB, knowledgeBase(), budgeted, Mode.INGEST, null, IngestionRun.Trigger.MANUAL);

        assertFalse(embeddingStore.segmentsOf("a").isEmpty(), "the inline document spent the budget");
        assertTrue(embeddingStore.segmentsOf("d").isEmpty());
        assertEquals(0, counts().outstanding());
    }

    @Test
    @DisplayName("claims a failed release left behind are taken over by the next run at once")
    void strandedClaimsAreTakenOverByTheNextRun() {
        list("v1", "a", "b", "c", "d");
        drive.crashes.put("b", new NodeDied());
        stateStore.releaseFails = true;
        var failing = pipeline();
        failing.claimBatch = 4;
        assertThrows(NodeDied.class, () -> failing.run(KB, knowledgeBase(), source(), Mode.INGEST, null,
                IngestionRun.Trigger.MANUAL));
        stateStore.releaseFails = false;
        drive.crashes.clear();
        assertTrue(counts().inFlight() > 0, "the release did not land: rows are left claimed");

        // No time passes: the leases have not run out.
        IngestionReport next = run(IngestionRun.Trigger.CONTINUATION);

        assertEquals(3, next.documentsIngested(), "b, c and d are taken over, not left to their lease");
        assertEquals(0, counts().outstanding());
    }

    @Test
    @DisplayName("a document that ends the process every time is given up after as many attempts as any other, and the rest are ingested")
    void aDocumentThatKeepsEndingTheProcessIsParked() {
        maxAttempts = 3;
        list("v1", "a", "bad", "c");
        drive.crashes.put("bad", new NodeDied());

        for (int crash = 1; crash <= maxAttempts; crash++) {
            stateStore.dead = true;
            var dying = pipeline();
            assertThrows(NodeDied.class, () -> dying.run(KB, knowledgeBase(), source(), Mode.INGEST, null,
                    IngestionRun.Trigger.MANUAL));
            stateStore.dead = false;
            // Nobody closes the run of a dead process: its lease runs out and the next
            // claimant reaps it.
            stateStore.expireClaimDeadlines(sourceKey());
        }
        run(IngestionRun.Trigger.CONTINUATION);

        assertEquals(maxAttempts, drive.fetched.stream().filter("bad"::equals).count(), "not looked at again");
        assertEquals(1, counts().failed());
        assertEquals(0, counts().outstanding());
        assertTrue(stateStore.lastWorkError(sourceKey(), "bad").contains("was lost"), stateStore.lastWorkError(sourceKey(), "bad"));
        assertEquals(List.of("a", "c"), embedded.stream().sorted().toList());
        assertNull(stateStore.lastWorkError(sourceKey(), "c"), "what the dead runs had claimed besides is not blamed");
    }

    @Test
    @DisplayName("a document at its limit is parked by the count alone, also when the run that noticed stopped before it got there")
    void aParkedDocumentStaysParkedAfterAClaimThatWasOnlyReleased() {
        maxAttempts = 1;
        list("v1", "bad");
        drive.crashes.put("bad", new NodeDied());
        stateStore.dead = true;
        assertThrows(NodeDied.class, () -> pipeline().run(KB, knowledgeBase(), source(), Mode.INGEST, null, IngestionRun.Trigger.MANUAL));
        stateStore.dead = false;
        stateStore.expireClaimDeadlines(sourceKey());
        // A run that claims it and stops at once: the mark goes, the count stays.
        stateStore.reapStaleRuns(sourceKey(), clock);
        String stopped = stateStore.startRun(sourceKey()).orElseThrow();
        assertEquals(1, stateStore.claimWork(sourceKey(), stopped, 10, clock, clock.plusSeconds(600)).getFirst().attempts());
        stateStore.finishRun(new IngestionRun(stopped, sourceKey(), IngestionRun.Status.CANCELLED, null, clock, 0, 0, 0, 0, 0, 0, 0.0, null));

        run(IngestionRun.Trigger.CONTINUATION);

        assertEquals(1, drive.fetched.size(), "only the time it ended the process");
        assertEquals(1, counts().failed());
    }

    /** Stands for the JVM going away: not caught as a document failure. */
    private static final class NodeDied extends Error {
    }

    /**
     * The in-memory store, able to stand for a node that dies: it then releases and
     * records nothing.
     */
    private static final class MortalStore extends InMemoryIngestionStateStore {
        boolean dead;

        /**
         * Withdrawing queued work fails, as when the database is briefly unreachable.
         */
        boolean cancelFails;
        /** So does queueing a page that holds a deletion. */
        boolean queueingDeletionsFails;
        /** A queued deletion is reported as fenced. */
        boolean deletionsAreFenced;

        @Override
        public synchronized boolean cancelWork(String sourceId, String documentId, String runId) {
            if (cancelFails) {
                throw new IllegalStateException("state store is unwell");
            }
            return super.cancelWork(sourceId, documentId, runId);
        }

        @Override
        public synchronized List<EnqueueOutcome> enqueueWork(String sourceId, String runId, List<WorkRequest> requests,
                                                             Instant notBefore) {
            if (queueingDeletionsFails
                    && requests.stream().anyMatch(request -> IngestionWorkQueue.DELETE_TOKEN.equals(request.versionToken()))) {
                throw new IllegalStateException("state store is unwell");
            }
            List<EnqueueOutcome> outcomes = super.enqueueWork(sourceId, runId, requests, notBefore);
            return !deletionsAreFenced
                    ? outcomes
                    : requests.stream().map(request -> IngestionWorkQueue.DELETE_TOKEN.equals(request.versionToken())
                            ? EnqueueOutcome.FENCED
                            : EnqueueOutcome.QUEUED).toList();
        }

        /** The release does not land, as when the database is briefly unreachable. */
        boolean releaseFails;

        @Override
        public synchronized int releaseClaims(String sourceId, String claimer) {
            return dead || releaseFails ? 0 : super.releaseClaims(sourceId, claimer);
        }

        @Override
        public synchronized void finishRun(IngestionRun run) {
            if (!dead) {
                super.finishRun(run);
            }
        }
    }
}
