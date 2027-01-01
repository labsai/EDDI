/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseSizing;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.pricing.ModelPriceCatalogs;
import ai.labs.eddi.engine.pricing.PriceCatalogSnapshot;
import ai.labs.eddi.engine.pricing.SpendEvent;
import ai.labs.eddi.engine.pricing.SpendSinks;
import ai.labs.eddi.engine.pricing.model.ModelPriceCatalog;
import ai.labs.eddi.engine.pricing.model.ModelPriceEntry;
import ai.labs.eddi.engine.pricing.model.UnpricedPolicy;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkCounts;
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
import ai.labs.eddi.modules.llm.impl.ProviderThrottledException;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Dollar budgets and Drive's daily unit budget, through the real pipeline and
 * work table: a budget stop never fails a document, never removes one, and
 * leaves what it did not reach in the table until the budget's window is over.
 *
 * <p>
 * Every document here is one segment, priced by {@code costPerThousandSegments}
 * at $1 per thousand — a thousandth of a dollar each.
 */
class IngestionBudgetPipelineTest {

    private static final String KB = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final double PER_DOCUMENT = 0.001;

    private InMemoryIngestionStateStore stateStore;
    private InMemoryIngestionBudgetStore ledger;
    private RecordingEmbeddingStore embeddingStore;
    private EmbeddingStoreFactory storeFactory;
    private EmbeddingModelFactory modelFactory;
    private Listing listing;
    private Instant clock;
    private final List<String> embedded = new ArrayList<>();
    private final List<Instant> armed = new ArrayList<>();
    private Set<String> throttled = Set.of();
    private IngestionBudgets budgets;

    @BeforeEach
    void setUp() {
        stateStore = new InMemoryIngestionStateStore();
        ledger = new InMemoryIngestionBudgetStore();
        budgets = IngestionBudgets.local(ledger);
        embeddingStore = new RecordingEmbeddingStore();
        storeFactory = mock(EmbeddingStoreFactory.class);
        modelFactory = mock(EmbeddingModelFactory.class);
        // Mid-morning UTC, so a day's window ends well after it.
        clock = Instant.parse("2026-11-23T09:00:00Z");
        listing = new Listing();
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any()))
                .thenReturn(new Provider());
    }

    /** Provider calls, in order: one per batch. */
    private int calls;
    /** The provider call (1-based) that is throttled, or 0 for none. */
    private int throttleCall;
    /** Input tokens the provider reports per call, or null for none. */
    private Integer reportedTokensPerCall;

    private final class Provider implements EmbeddingModel {
        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            calls++;
            String documentId = segments.get(0).metadata().getString(IngestionPipeline.METADATA_DOCUMENT_ID);
            if (throttled.contains(documentId) || calls == throttleCall) {
                throw new ProviderThrottledException("gemini", Duration.ofMinutes(10), false, null, null);
            }
            embedded.add(documentId);
            List<Embedding> vectors = segments.stream().map(s -> Embedding.from(new float[]{0.1f})).toList();
            return reportedTokensPerCall == null
                    ? Response.from(vectors)
                    : Response.from(vectors, new TokenUsage(reportedTokensPerCall, 0));
        }
    }

    /**
     * Lists by version, fetches a short text; fetches can be refused by a budget.
     */
    private static final class Listing implements SourceConnector {
        final Map<String, String> versions = new LinkedHashMap<>();
        /** Bodies other than the short default, by id. */
        final Map<String, String> bodies = new LinkedHashMap<>();
        /** Fetches refused for a spent Drive budget, by id. */
        Set<String> budgetSpentOnFetch = Set.of();
        /** What a fetch refused for a spent Drive budget says is left of the day. */
        Duration budgetSpentFor = Duration.ofHours(15);
        /** Every id a fetch was asked for. */
        final List<String> fetched = new ArrayList<>();
        /**
         * The listing itself is refused for a spent Drive budget, after the first id.
         */
        boolean budgetSpentWhileListing;
        /** The access check before any listing is refused for a spent Drive budget. */
        boolean budgetSpentOnAccessCheck;
        /** Ids the listing reports as deleted, as a change feed does. */
        List<String> deleted = List.of();
        /** Run once the listing has reported everything. */
        Runnable afterListing = () -> {
        };
        /** Listing the partitions itself is refused for a spent Drive budget. */
        boolean budgetSpentOnPartitions;
        /**
         * The listing's refusal is reported as a source throttle, as the change feed
         * does.
         */
        boolean reportedAsThrottle;
        /** The listing carries its documents, as a crawl does. */
        boolean prefetched;
        /** The source throttles once it has listed everything. */
        boolean throttleAfterListing;

        @Override
        public void verifyAccess(SourceContext context, Partition partition) throws SourceException {
            if (budgetSpentOnAccessCheck) {
                throw new SourceException(new SourceError.BudgetSpent("the daily units are spent",
                        Duration.ofHours(15)));
            }
        }

        @Override
        public String type() {
            return IngestionSource.TYPE_WEB;
        }

        @Override
        public List<Partition> listPartitions(SourceContext context) throws SourceException {
            if (budgetSpentOnPartitions) {
                throw new SourceException(new SourceError.BudgetSpent("the daily units are spent", Duration.ofHours(15)));
            }
            return List.of(Partition.IMPLICIT);
        }

        @Override
        public DiscoveryResult discover(DiscoveryContext context) {
            boolean first = true;
            for (var entry : versions.entrySet()) {
                if (!first && budgetSpentWhileListing) {
                    var spent = new SourceError.BudgetSpent("the daily units are spent", Duration.ofHours(15));
                    if (reportedAsThrottle) {
                        // As the Drive change feed reports any THROTTLED-kind refusal.
                        context.reportSourceThrottled(spent);
                    } else {
                        context.reportFailure(null, "a folder", spent);
                    }
                    return new DiscoveryResult(StopReason.CANCELLED, Coverage.PARTIAL, null, "stopped", null);
                }
                first = false;
                if (prefetched) {
                    context.accept(WorkItem.prefetched(new SourceDocument(entry.getKey(),
                            new Content.Text(bodies.getOrDefault(entry.getKey(), "Body " + entry.getKey())),
                            entry.getValue(), null, false,
                            Map.of(SourceMetadataKeys.TITLE, "T", SourceMetadataKeys.CITATION_URL, "doc:" + entry.getKey())),
                            context.partition()));
                } else {
                    context.accept(WorkItem.upsert(entry.getKey(), entry.getValue(), context.partition(), Map.of(),
                            new WorkItem.Citation("T", "doc:" + entry.getKey(), null)));
                }
            }
            if (throttleAfterListing) {
                context.reportSourceThrottled(new SourceError.Throttled("slow down", Duration.ofMinutes(10)));
            }
            deleted.forEach(id -> context.accept(WorkItem.delete(id, context.partition())));
            afterListing.run();
            if (!deleted.isEmpty()) {
                return new DiscoveryResult(StopReason.COMPLETED, Coverage.INCREMENTAL, null, null, null);
            }
            return new DiscoveryResult(StopReason.COMPLETED, Coverage.FULL_LISTING, null, null, null);
        }

        @Override
        public SourceDocument fetch(WorkItem item, SourceContext context) throws SourceException {
            fetched.add(item.documentId());
            if (budgetSpentOnFetch.contains(item.documentId())) {
                throw new SourceException(new SourceError.BudgetSpent("the daily units are spent", budgetSpentFor));
            }
            return new SourceDocument(item.documentId(),
                    new Content.Text(bodies.getOrDefault(item.documentId(), "Body " + item.documentId())),
                    item.versionToken(), null, false,
                    Map.of(SourceMetadataKeys.TITLE, "T", SourceMetadataKeys.CITATION_URL, "doc:" + item.documentId()));
        }
    }

    private IngestionPipeline pipeline() {
        var pipeline = new IngestionPipeline(SourceConnectors.of(listing), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), modelFactory, storeFactory,
                new SimpleMeterRegistry());
        pipeline.clock = () -> clock;
        pipeline.claimBatch = 2;
        pipeline.budgets = budgets;
        pipeline.continuations = new RagIngestionContinuations(mock(IScheduleStore.class)) {
            @Override
            public void arm(String ragConfigId, String sourceId, Instant at) {
                armed.add(at);
            }

            @Override
            public void disarm(String ragConfigId, String sourceId) {
                armed.add(null);
            }
        };
        return pipeline;
    }

    private static RagConfiguration knowledgeBase() {
        RagConfiguration config = new RagConfiguration();
        config.setName("kb");
        config.setChunkSize(400);
        config.setChunkOverlap(0);
        return config;
    }

    private static IngestionSource source(Double perRun, Double perDay) {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        var source = new IngestionSource();
        source.setId("src-1");
        source.setName("budgeted");
        source.setWeb(web);
        var settings = new IngestionSource.IngestionSettings();
        settings.setTombstoneAfterMissedRuns(1);
        settings.setCostPerMillionTokens(500.0);
        settings.setMaxCostPerRunUsd(perRun);
        settings.setMaxCostPerDayUsd(perDay);
        source.setSettings(settings);
        return source;
    }

    private IngestionReport run(IngestionSource source) {
        return pipeline().run(KB, knowledgeBase(), source, Mode.INGEST, null, IngestionRun.Trigger.MANUAL);
    }

    private void list(String... ids) {
        listing.versions.clear();
        for (String id : ids) {
            listing.versions.put(id, "v1");
        }
    }

    private static String sourceKey() {
        return IngestionPipeline.stateKeyForSourceId(KB, "src-1");
    }

    private WorkCounts counts() {
        return stateStore.workCounts(sourceKey(), clock);
    }

    private IngestionRun lastRun() {
        return stateStore.listRuns(sourceKey(), 1).get(0);
    }

    @Test
    @DisplayName("a run history that cannot be read for the run chain counts no attempt against a document")
    void aFailingChainLookupIsNotTheDocumentsFailure() {
        list("a", "b");
        throttleCall = 1;
        run(source(1.0, null));
        throttleCall = 0;
        clock = clock.plus(Duration.ofHours(1));
        var real = stateStore;
        stateStore = spy(real);
        doThrow(new IngestionStateStoreException("history down", null)).when(stateStore).listRuns(sourceKey(), 200);

        IngestionReport report = pipeline().run(KB, knowledgeBase(), source(1.0, null), Mode.INGEST, null,
                IngestionRun.Trigger.CONTINUATION);

        assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        // A year on: the throttle's deferral is measured on the wall clock.
        Instant due = clock.plus(Duration.ofDays(365));
        var claims = real.claimWork(sourceKey(), real.startRun(sourceKey()).orElseThrow(), 10, due, due.plusSeconds(60));
        assertEquals(2, claims.size());
        assertTrue(claims.stream().allMatch(claim -> claim.attempts() == 0), String.valueOf(claims));
    }

    @Test
    @DisplayName("a run stopped at its own ceiling reports no resume time, also when the source throttled too")
    void aRunCeilingStopReportsNoThrottleTime() {
        list("a", "b", "c");
        listing.prefetched = true;
        listing.throttleAfterListing = true;

        IngestionReport report = run(source(PER_DOCUMENT * 1.5, null));

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertNull(report.resumeAfter());
        assertNull(lastRun().resumeAfter());
    }

    // === the run's own ceiling ===

    @Test
    @DisplayName("the run ceiling stops before the document that would cross it; nothing failed, the rest is queued")
    void runCeilingStopsBeforeOverspending() {
        list("a", "b", "c", "d", "e");
        IngestionSource source = source(0.0025, null);

        IngestionReport report = run(source);

        assertEquals(List.of("a", "b"), embedded, "two thousandths fit under 0.0025; a third would cross it");
        assertTrue(report.costUsd() <= 0.0025 + 1e-12, "spent " + report.costUsd());
        assertEquals(2 * PER_DOCUMENT, report.costUsd(), 1e-12);
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), "a budget stop is not a failure");
        assertEquals(0, report.documentsFailed());
        assertNull(report.resumeAfter(), "a run ceiling waits for the next run, not for a time");
        assertEquals(0, counts().failed());
        assertEquals(3, counts().outstanding(), "c, d and e wait in the work table");
        assertEquals(Optional.empty(), pipeline().throttledUntil(KB, source),
                "a run ceiling holds no scheduled run back");
        assertEquals(null, armed.get(armed.size() - 1),
                "no continuation: it would be a new run with a fresh ceiling, which is no ceiling at all");

        embedded.clear();
        IngestionReport next = run(source);
        assertEquals(List.of("c", "d"), embedded, "the next run takes the rest, first come first");
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, next.stopReason());
    }

    @Test
    @DisplayName("a source processed where it is listed (a crawl) stops at the ceiling too, partial and unfailed")
    void inlineProcessingStopsAtTheCeiling() {
        list("a", "b", "c", "d", "e");
        IngestionPipeline inline = pipeline();
        inline.queueWork = false;

        IngestionReport report = inline.run(KB, knowledgeBase(), source(0.0025, null), Mode.INGEST, null,
                IngestionRun.Trigger.MANUAL);

        assertEquals(List.of("a", "b"), embedded);
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(0, report.documentsFailed());
        assertEquals(0, report.documentsTombstoned());
        assertTrue(report.tombstoningSkipped(), "the documents after the stop were not looked at");
    }

    @Test
    @DisplayName("a document that alone costs more than the run ceiling is failed with its price, not left to block")
    void aDocumentLargerThanTheCeilingIsFailed() {
        list("a", "b");
        IngestionSource source = source(0.0005, null);

        IngestionReport report = run(source);

        assertTrue(embedded.isEmpty());
        assertEquals(2, report.documentsFailed(), "each would stop every run at itself for ever");
        assertEquals(0, counts().outstanding(), "settled, so the source is not stuck behind them");
    }

    // === the daily ceiling ===

    @Test
    @DisplayName("the daily ceiling pauses until midnight UTC: deferred, not failed, and the next day goes on")
    void dailyCeilingDefersToTheEndOfTheDay() {
        list("a", "b", "c", "d", "e");
        IngestionSource source = source(null, 0.003);
        Instant midnight = Instant.parse("2026-11-24T00:00:00Z");

        IngestionReport report = run(source);

        assertEquals(List.of("a", "b", "c"), embedded);
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome());
        assertEquals(0, report.documentsFailed(), "a budget stop fails nothing");
        assertEquals(0, report.documentsTombstoned());
        assertEquals(midnight, report.resumeAfter());
        assertEquals("BUDGET_EXHAUSTED", lastRun().stopReason(), "the run history says why it stopped");
        assertEquals(midnight, lastRun().resumeAfter(), "and until when");
        assertEquals(3000L, ledger.spent(sourceKey() + "|usd|day|2026-11-23"), "three thousand micro-dollars");
        WorkCounts deferred = counts();
        assertEquals(0, deferred.failed());
        assertEquals(2, deferred.waiting(), "every document left over waits for the window's end");
        assertEquals(0, deferred.queued(), "none is due before it");
        assertEquals(midnight, deferred.nextAttemptAt());
        assertEquals(midnight, armed.get(armed.size() - 1), "the continuation wakes the source at midnight");
        assertEquals(Optional.empty(), pipeline().throttledUntil(KB, source),
                "no scheduled run is held: only a listing finds what was deleted or had its access revoked");

        // "Run now" the same day: nothing more is spent.
        embedded.clear();
        IngestionReport sameDay = run(source);
        assertTrue(embedded.isEmpty(), "the day's budget is spent, on this node or any other");
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, sameDay.stopReason());
        assertEquals(0, sameDay.documentsFailed());

        clock = midnight.plusSeconds(60);
        IngestionReport nextDay = run(source);
        assertEquals(List.of("d", "e"), embedded, "a new day, a new budget");
        assertEquals(WebCrawler.StopReason.COMPLETED, nextDay.stopReason());
        assertEquals(0, counts().outstanding());
    }

    @Test
    @DisplayName("a daily ceiling raised or removed takes the held queue at the next listing, not at midnight")
    void aRaisedDailyCeilingTakesTheHeldQueueAtTheNextListing() {
        list("a", "b", "c", "d", "e");
        run(source(null, 0.003));
        embedded.clear();

        run(source(null, 0.003));
        assertTrue(embedded.isEmpty());
        assertEquals(2, counts().waiting(), "a budget still spent holds them again");

        run(source(null, 0.004));
        assertEquals(List.of("d"), embedded, "raised by one document");

        embedded.clear();
        run(source(null, null));
        assertEquals(List.of("e"), embedded, "removed");
        assertEquals(0, counts().outstanding());
    }

    @Test
    @DisplayName("a spent run ceiling keeps the wake-up for a queued deletion in backoff, with no new budget")
    void aRunCeilingStopStillWakesForADeletionInBackoff() {
        list("a");
        IngestionSource source = source(0.0025, null);
        run(source);
        embedded.clear();
        list("b", "c", "d");
        listing.deleted = List.of("a");
        // The deletion is claimed first, so only its removal fails.
        embeddingStore.withFailingRemovals(1);
        run(source);
        assertEquals(List.of("b", "c"), embedded);
        assertEquals(1, counts().waiting(), "the deletion that failed waits for its retry");
        assertEquals(clock.plus(IngestionPipeline.WORK_RETRY_BACKOFF), armed.get(armed.size() - 1));

        clock = clock.plus(IngestionPipeline.WORK_RETRY_BACKOFF).plusSeconds(1);
        embedded.clear();
        IngestionReport drained = pipeline().run(KB, knowledgeBase(), source, Mode.INGEST, null,
                IngestionRun.Trigger.CONTINUATION);

        assertEquals(1, drained.documentsTombstoned());
        assertTrue(embedded.isEmpty(), "the chain's ceiling is still spent");
        assertNull(armed.get(armed.size() - 1), "nothing waits any more: disarmed");
    }

    @Test
    @DisplayName("a segment budget stop arms nothing: a continuation would get a segment budget of its own")
    void aSegmentBudgetStopStaysDisarmedWithADeletionInBackoff() {
        list("a");
        IngestionSource source = source(null, null);
        source.settings().setMaxSegmentsPerRun(1);
        run(source);
        list("b", "c");
        listing.deleted = List.of("a");
        embeddingStore.withFailingRemovals(1);

        run(source);

        assertEquals(1, counts().waiting());
        assertNull(armed.get(armed.size() - 1));
    }

    @Test
    @DisplayName("rows a spent unit budget held, released by a listing run the same day, are held again")
    void aSpentUnitBudgetHoldsReleasedRowsAgain() {
        list("a", "b");
        listing.budgetSpentOnFetch = Set.of("a", "b");
        // Measured from an earlier clock reading than the one the pipeline adds it to.
        listing.budgetSpentFor = Duration.ofHours(15).plusSeconds(2);
        run(source(null, null));
        assertEquals(0, counts().queued());
        listing.fetched.clear();

        run(source(null, null));

        assertFalse(listing.fetched.isEmpty(), "the listing run released a held row and tried it");
        assertEquals(0, counts().queued(), "nothing is left due");
        assertEquals(2, counts().waiting());
        assertTrue(armed.get(armed.size() - 1).isAfter(clock.plus(Duration.ofHours(1))), String.valueOf(armed));
    }

    @Test
    @DisplayName("a reservation whose call was refused by the provider is handed back")
    void aRefusedCallIsRefunded() {
        list("a", "b");
        throttled = Set.of("b");
        IngestionSource source = source(null, 0.01);

        run(source);

        assertEquals(List.of("a"), embedded);
        assertEquals(1000L, ledger.spent(sourceKey() + "|usd|day|2026-11-23"),
                "only a was paid for: b's reservation went back when the provider throttled it");
    }

    @Test
    @DisplayName("the day's ledger and the month's counter are one spend: the same figure, charged once")
    void dayLedgerAndMonthCounterAgree() {
        list("a", "b", "c");
        IngestionSource source = source(null, 1.0);
        source.settings().setMaxCostPerMonthUsd(1.0);

        IngestionReport report = run(source);

        assertEquals(List.of("a", "b", "c"), embedded);
        assertEquals(3 * PER_DOCUMENT, report.costUsd(), 1e-12);
        assertEquals(3000L, ledger.spent(sourceKey() + "|usd|day|2026-11-23"));
        assertEquals(3 * PER_DOCUMENT, stateStore.monthlySpend(sourceKey(), YearMonth.from(clock.atZone(ZoneOffset.UTC))),
                1e-12, "what the month's ceiling reads is what the day's was charged");
    }

    @Test
    @DisplayName("the monthly ceiling still stops a run before a day's or a run's does, with the same stop reason")
    void monthlyCeilingStillStopsFirst() {
        list("a", "b", "c", "d");
        IngestionSource source = source(1.0, 1.0);
        source.settings().setMaxCostPerMonthUsd(0.0025);

        IngestionReport report = run(source);

        assertEquals(List.of("a", "b"), embedded, "two thousandths fit under 0.0025 a month; a third would cross it");
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertNull(report.resumeAfter(), "a month names no time: the next run takes the rest");
        assertEquals(0, report.documentsFailed());
        assertEquals(2000L, ledger.spent(sourceKey() + "|usd|day|2026-11-23"), "only what was embedded is charged to the day");
    }

    @Test
    @DisplayName("a preview spends nothing of any budget")
    void previewReservesNothing() {
        list("a", "b");
        IngestionSource source = source(0.0015, 0.0015);

        IngestionReport preview = pipeline().run(KB, knowledgeBase(), source, Mode.PREVIEW, null, null);

        assertEquals(IngestionReport.Outcome.PREVIEW, preview.outcome());
        assertTrue(ledger.counters().isEmpty(), "a preview projects its cost but reserves none of it");
    }

    @Test
    @DisplayName("a dollar budget nothing prices is refused at the start, before anything is listed or spent")
    void anUnpricedBudgetIsRefusedAtTheStart() {
        list("a");
        IngestionSource source = source(1.0, null);
        source.settings().setCostPerMillionTokens(null);
        RagConfiguration kb = knowledgeBase();
        kb.setEmbeddingProvider("ollama");

        IngestionReport report = pipeline().run(KB, kb, source, Mode.INGEST, null, IngestionRun.Trigger.MANUAL);

        assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        assertTrue(report.message().contains("nothing prices its embedding"), report.message());
        assertTrue(embedded.isEmpty());
        assertEquals(WorkCounts.NONE, counts(), "nothing was listed");
    }

    // === a budget never holds back a deletion ===

    @Test
    @DisplayName("with the day's budget spent, a scheduled run still lists and removes what left the source")
    void aSpentDayStillRemovesWhatLeftTheSource() {
        list("a", "b", "c", "d", "e");
        IngestionSource source = source(null, 0.003);
        run(source);
        assertEquals(List.of("a", "b", "c"), embedded);
        embedded.clear();
        list("a", "c", "d", "e");

        assertEquals(Optional.empty(), pipeline().throttledUntil(KB, source));
        IngestionReport report = pipeline().run(KB, knowledgeBase(), source, Mode.INGEST, null,
                IngestionRun.Trigger.SCHEDULED);

        assertTrue(embedded.isEmpty(), "the day is spent");
        assertEquals(1, report.documentsTombstoned(), "b is gone from the source, and from the knowledge base");
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
    }

    @Test
    @DisplayName("a queued deletion is applied although the day's budget is spent")
    void aQueuedDeletionIsAppliedPastASpentDay() {
        list("a", "b", "c", "d", "e");
        IngestionSource source = source(null, 0.003);
        run(source);
        embedded.clear();
        list("d", "e");
        listing.deleted = List.of("a");

        IngestionReport report = run(source);

        assertTrue(embedded.isEmpty());
        assertEquals(1, report.documentsTombstoned());
        assertEquals(2, counts().waiting(), "only what has to be embedded waits for the next day");
        assertEquals(0, counts().queued());
    }

    @Test
    @DisplayName("a deletion the run had no time for is not deferred to the window's end: the drain wakes soon")
    void aDeletionLeftOverWakesTheSourceBeforeTheWindowEnds() {
        list("a", "b", "c", "d", "e");
        IngestionSource source = source(null, 0.003);
        source.settings().setTimeBudgetMinutes(10);
        run(source);
        embedded.clear();
        list("d", "e");
        listing.deleted = List.of("a");
        // The listing takes longer than the run may, so the drain applies nothing.
        listing.afterListing = () -> clock = clock.plus(Duration.ofMinutes(30));

        run(source);

        assertEquals(1, counts().queued(), "the deletion is still due, not moved to midnight");
        assertEquals(clock.plus(IngestionPipeline.CONTINUATION_DELAY), armed.get(armed.size() - 1));
    }

    @Test
    @DisplayName("the run ceiling still holds after more than 200 continuations")
    void aLongChainKeepsItsCeiling() {
        list("a", "b", "c", "d", "e");
        IngestionSource source = source(0.0025, null);
        run(source);
        for (int i = 0; i < 201; i++) {
            String id = stateStore.startRun(sourceKey()).orElseThrow();
            stateStore.finishRun(new IngestionRun(id, sourceKey(), IngestionRun.Status.COMPLETED, null, Instant.now(),
                    0, 0, 0, 0, 0, 0, 0.0, null, 0, null, IngestionRun.Trigger.CONTINUATION, 0, null));
        }
        embedded.clear();

        pipeline().run(KB, knowledgeBase(), source, Mode.INGEST, null, IngestionRun.Trigger.CONTINUATION);

        assertTrue(embedded.isEmpty(), "the chain's ceiling is spent, however long the chain");
    }

    @Test
    @DisplayName("raising a ceiling queues a document that never fitted again; the same ceiling does not")
    void aRaisedCeilingQueuesAPricedOutDocumentAgain() {
        list("big");
        listing.bodies.put("big", longBody());
        run(source(null, 0.003));
        assertTrue(embedded.isEmpty());

        assertEquals(0, run(source(null, 0.003)).documentsFailed(), "not downloaded again under the same ceiling");

        run(source(null, 1.0));
        assertFalse(embedded.isEmpty(), "it fits the raised ceiling");
    }

    @Test
    @DisplayName("raising a ceiling past a priced-out document lists in full, past any change cursor")
    void aRaisedCeilingDropsTheChangeCursors() {
        list("big");
        listing.bodies.put("big", longBody());
        run(source(null, 0.003));
        String id = stateStore.startRun(sourceKey()).orElseThrow();
        stateStore.saveCursor(sourceKey(), Partition.IMPLICIT.id(), "token", Instant.now(), id);
        stateStore.finishRun(new IngestionRun(id, sourceKey(), IngestionRun.Status.COMPLETED, null, Instant.now(), 0, 0, 0, 0, 0,
                0, 0.0, null, 0, null, IngestionRun.Trigger.MANUAL, 0, null));
        run(source(null, 0.003));
        assertEquals(1, stateStore.cursors(sourceKey()).size(), "an unchanged ceiling keeps the cursor");

        run(source(null, 1.0));

        assertTrue(stateStore.cursors(sourceKey()).isEmpty(), "a change feed would never report the unchanged file");
    }

    @Test
    @DisplayName("a ledger that fails ends the run and counts no attempt against the document")
    void aFailingLedgerIsNotTheDocumentsFailure() {
        list("a", "b");
        budgets = IngestionBudgets.local(new InMemoryIngestionBudgetStore() {
            @Override
            public boolean reserve(String budgetKey, long amount, long limit, Instant expiresAt) {
                throw new IllegalStateException("ledger down");
            }
        });

        IngestionReport report = run(source(null, 1.0));

        assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        assertTrue(embedded.isEmpty());
        var claims = stateStore.claimWork(sourceKey(), stateStore.startRun(sourceKey()).orElseThrow(), 10, clock,
                clock.plusSeconds(60));
        assertEquals(Set.of("a", "b"), claims.stream().map(claim -> claim.documentId()).collect(Collectors.toSet()));
        assertTrue(claims.stream().allMatch(claim -> claim.attempts() == 0));
        assertEquals(0, counts().failed());
    }

    // === Google Drive's daily units ===

    @Test
    @DisplayName("Drive's daily units spent on a download: the document waits until midnight, nothing is failed")
    void driveUnitsSpentOnAFetchDefer() {
        list("a", "b", "c");
        listing.budgetSpentOnFetch = Set.of("b", "c");
        IngestionSource source = source(null, null);

        IngestionReport report = run(source);

        assertEquals(List.of("a"), embedded);
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(0, report.documentsFailed(), "a spent unit budget is not a document's failure");
        assertEquals(0, counts().failed());
        assertEquals(2, counts().waiting());
        assertEquals(clock.plus(Duration.ofHours(15)), report.resumeAfter());
    }

    @Test
    @DisplayName("Drive's daily units spent before the listing starts: a budget stop, not a failed run")
    void driveUnitsSpentOnTheAccessCheck() {
        list("a");
        listing.budgetSpentOnAccessCheck = true;
        IngestionSource source = source(null, null);

        IngestionReport report = run(source);

        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), report.message());
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(0, report.documentsFailed());
        assertEquals(clock.plus(Duration.ofHours(15)), report.resumeAfter());
        assertEquals(Optional.empty(), pipeline().throttledUntil(KB, source),
                "no scheduled run is held: each one stops cleanly while the units are spent");
    }

    @Test
    @DisplayName("Drive's daily units spent before the partitions are listed: a budget stop, not a failed run")
    void driveUnitsSpentOnThePartitionListing() {
        list("a", "b");
        listing.budgetSpentOnPartitions = true;

        IngestionReport report = run(source(null, null));

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), "never a failed run");
        assertEquals(0, report.documentsFailed());
        assertTrue(embedded.isEmpty());
    }

    @Test
    @DisplayName("Drive's daily units spent in the change feed, reported as a throttle: still a budget stop")
    void driveUnitsSpentReportedAsAThrottle() {
        list("a", "b", "c");
        IngestionSource source = source(null, null);
        run(source);

        listing.budgetSpentWhileListing = true;
        listing.reportedAsThrottle = true;
        IngestionReport report = run(source);

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason(), "the source's budget, not a throttle");
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome());
        assertEquals(0, report.documentsFailed());
        assertEquals(0, report.documentsTombstoned());
        assertEquals(clock.plus(Duration.ofHours(15)), report.resumeAfter());
    }

    @Test
    @DisplayName("Drive's daily units spent while listing: partial, nothing failed and nothing removed")
    void driveUnitsSpentWhileListing() {
        list("a", "b", "c");
        IngestionSource source = source(null, null);
        run(source);
        assertEquals(3, embedded.size());

        listing.budgetSpentWhileListing = true;
        IngestionReport report = run(source);

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(0, report.documentsFailed(), "the listing's refusal is not counted as a failure");
        assertEquals(0, report.documentsTombstoned(), "b and c were not listed, which says nothing about them");
        assertTrue(report.tombstoningSkipped(), "a listing a budget cut short concludes nothing about what is gone");
    }

    // === review fixes ===

    private static String longBody() {
        // Paragraphs the recursive splitter keeps apart at a 400-character chunk size.
        StringBuilder body = new StringBuilder();
        for (int p = 0; p < 4; p++) {
            body.append("Paragraph ").append(p).append(' ').append("word ".repeat(70)).append("\n\n");
        }
        return body.toString();
    }

    private long spentToday() {
        return ledger.spent(sourceKey() + "|usd|day|2026-11-23");
    }

    @Test
    @DisplayName("the run ceiling holds across continuations: a continuation does not start it afresh")
    void runCeilingCarriesAcrossTheContinuationChain() {
        list("a", "b", "c", "d", "e");
        IngestionSource source = source(0.0025, null);
        run(source);
        assertEquals(List.of("a", "b"), embedded);

        embedded.clear();
        IngestionReport continuation = pipeline().run(KB, knowledgeBase(), source, Mode.INGEST, null,
                IngestionRun.Trigger.CONTINUATION);
        assertTrue(embedded.isEmpty(), "the chain's ceiling is spent: the continuation drains nothing");
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, continuation.stopReason());

        IngestionReport nextRun = run(source);
        assertEquals(List.of("c", "d"), embedded, "a new run starts a new chain, and a new ceiling");
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, nextRun.stopReason());
    }

    @Test
    @DisplayName("when the provider reports usage, the charge is settled at it, not at the estimate")
    void reportedUsageSettlesTheCharge() {
        PriceCatalogSnapshot previous = ModelPriceCatalogs.current();
        ModelPriceCatalogs.publish(PriceCatalogSnapshot.of(new ModelPriceCatalog(1, UnpricedPolicy.ALLOW, null, null,
                List.of(ModelPriceEntry.of("openai", "text-embedding-3-small", 1.0, null))), UnpricedPolicy.ALLOW));
        try {
            list("a", "b");
            reportedTokensPerCall = 1000;
            IngestionSource source = source(null, 1.0);
            source.settings().setCostPerMillionTokens(null);

            IngestionReport report = run(source);

            // 1,000 tokens at $1 per million: a thousand micro-dollars a call.
            assertEquals(2, calls);
            assertEquals(2000L, spentToday(), "settled at the 1,000 tokens reported, not the handful estimated");
            assertEquals(0.002, report.costUsd(), 1e-9);
        } finally {
            ModelPriceCatalogs.publish(previous);
        }
    }

    @Test
    @DisplayName("a document too costly for any budget, then a budget stop: the run completed, it did not fail")
    void neverFitsThenBudgetStopIsCompleted() {
        list("big", "a");
        listing.bodies.put("big", longBody());
        budgets.reserveDailyUsd(sourceKey(), 0.0025, 0.003, clock);
        // Processed where listed, so the costly document is reached first.
        IngestionPipeline inline = pipeline();
        inline.queueWork = false;

        IngestionReport report = inline.run(KB, knowledgeBase(), source(null, 0.003), Mode.INGEST, null,
                IngestionRun.Trigger.MANUAL);

        assertTrue(embedded.isEmpty());
        assertEquals(1, report.documentsFailed(), "the costly document is failed with its price");
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(IIngestionStateStore.IngestionRun.Status.COMPLETED, lastRun().status(),
                "the rest waits for the next day: not a failed run");
    }

    @Test
    @DisplayName("an in-memory knowledge base that already holds more than 20,000 documents is refused at run start")
    void storedDocumentsCountAtRunStart() {
        String run = stateStore.startRun(sourceKey()).orElseThrow();
        for (int i = 0; i <= KnowledgeBaseSizing.LARGE_SOURCE_DOCUMENTS; i++) {
            stateStore.recordIngested(sourceKey(), "doc-" + i, "hash", null, null, run, "cite");
        }
        stateStore.finishRun(new IngestionRun(run, sourceKey(), IngestionRun.Status.COMPLETED, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));
        list("a");
        listing.deleted = List.of("doc-7");

        IngestionReport report = run(source(null, null));

        assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        assertTrue(report.message().contains("holds or has queued more than 20000"), report.message());
        assertTrue(embedded.isEmpty());
        assertTrue(stateStore.lookup(sourceKey(), "doc-7").orElseThrow().tombstoned(), "a deletion needs no room");
    }

    /** The in-memory store cannot take a source of this size, whatever it holds. */
    private static RagConfiguration oversized(IngestionSource source) {
        source.getWeb().setMaxPages(KnowledgeBaseSizing.LARGE_SOURCE_DOCUMENTS + 1);
        RagConfiguration config = knowledgeBase();
        config.setSources(List.of(source));
        return config;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("a source refused for its size lists and removes, embeds and queues nothing, and fails with the reason")
    void aSourceRefusedForItsSizeStillRemoves(boolean crawled) {
        listing.prefetched = crawled;
        list("a", "b");
        assertEquals(2, run(source(null, null)).documentsIngested());
        embedded.clear();
        listing.fetched.clear();
        armed.clear();
        listing.versions.clear();
        listing.versions.put("a", "v2");
        listing.bodies.put("a", "Changed");
        listing.versions.put("c", "v1");
        IngestionSource refused = source(null, null);

        IngestionReport report = pipeline().run(KB, oversized(refused), refused, Mode.INGEST, null, IngestionRun.Trigger.SCHEDULED);

        assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        assertEquals(IngestionRun.Status.FAILED, lastRun().status());
        assertTrue(report.message().contains("in-memory vector store cannot hold"), report.message());
        assertNull(report.stopReason());
        assertEquals(1, report.documentsTombstoned());
        assertTrue(embeddingStore.segmentsOf("b").isEmpty(), "gone from the source, gone from retrieval");
        assertEquals(1, embeddingStore.segmentsOf("a").size(), "a changed document keeps what it has");
        assertEquals(2, report.documentsThrottled());
        assertTrue(embedded.isEmpty());
        assertTrue(listing.fetched.isEmpty());
        assertEquals(0, counts().outstanding());
        assertTrue(armed.stream().noneMatch(Objects::nonNull) || armed.getLast() == null, "no continuation");

        // Once it fits, what waited is embedded.
        IngestionReport fits = run(source(null, null));
        assertEquals(2, fits.documentsIngested());
        assertEquals(List.of("a", "c"), embedded);
    }

    @Test
    @DisplayName("a continuation of a source refused for its size applies queued deletions and leaves queued documents")
    void aRefusedContinuationOnlyDeletes() {
        list("a", "b");
        run(source(null, null));
        embedded.clear();
        String run = stateStore.startRun(sourceKey()).orElseThrow();
        stateStore.enqueueWork(sourceKey(), run, new IngestionWorkQueue.WorkRequest("a", IngestionWorkQueue.DELETE_TOKEN,
                WorkPayloads.encode(WorkItem.delete("a", Partition.IMPLICIT))), clock);
        stateStore.enqueueWork(sourceKey(), run, new IngestionWorkQueue.WorkRequest("b", "v2",
                WorkPayloads.encode(WorkItem.upsert("b", "v2", Partition.IMPLICIT, Map.of(), null))), clock);
        stateStore.finishRun(new IngestionRun(run, sourceKey(), IngestionRun.Status.COMPLETED, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));
        IngestionSource refused = source(null, null);

        IngestionReport report = pipeline().run(KB, oversized(refused), refused, Mode.INGEST, null, IngestionRun.Trigger.CONTINUATION);

        assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        assertTrue(embeddingStore.segmentsOf("a").isEmpty());
        assertTrue(embedded.isEmpty());
        assertEquals(1, counts().outstanding());
        assertNull(armed.getLast(), "no continuation");
    }

    @Test
    @DisplayName("a source refused for its size still wakes for a deletion the vector store failed to make")
    void aRefusedRunKeepsTheRetryOfAFailedDeletion() {
        list("a", "b");
        run(source(null, null));
        embedded.clear();
        armed.clear();
        list("a");
        embeddingStore.withFailingRemoval();
        IngestionSource refused = source(null, null);

        pipeline().run(KB, oversized(refused), refused, Mode.INGEST, null, IngestionRun.Trigger.SCHEDULED);

        assertEquals(1, counts().waiting(), "the deletion waits for its retry");
        assertEquals(clock.plus(IngestionPipeline.WORK_RETRY_BACKOFF), armed.getLast(), "and the source is woken for it");
        assertTrue(embedded.isEmpty());
    }

    @Test
    @DisplayName("a source refused for its size wakes for deletions its run had no time for")
    void aRefusedRunOutOfTimeWakesForTheDeletionsLeft() {
        list("a", "b", "c");
        run(source(null, null));
        String run = stateStore.startRun(sourceKey()).orElseThrow();
        for (String id : List.of("a", "b")) {
            stateStore.enqueueWork(sourceKey(), run, new IngestionWorkQueue.WorkRequest(id, IngestionWorkQueue.DELETE_TOKEN,
                    WorkPayloads.encode(WorkItem.delete(id, Partition.IMPLICIT))), clock);
        }
        stateStore.finishRun(new IngestionRun(run, sourceKey(), IngestionRun.Status.COMPLETED, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));
        armed.clear();
        IngestionSource refused = source(null, null);
        refused.settings().setTimeBudgetMinutes(10);
        embeddingStore.beforeNextRemoval(() -> clock = clock.plus(Duration.ofMinutes(30)));

        pipeline().run(KB, oversized(refused), refused, Mode.INGEST, null, IngestionRun.Trigger.CONTINUATION);

        assertEquals(1, counts().queued(), "one deletion was not reached");
        assertEquals(clock.plus(IngestionPipeline.CONTINUATION_DELAY), armed.getLast());
    }

    @Test
    @DisplayName("a source refused for its size wakes for a removal it still owes, though documents wait")
    void aRefusedRunWakesForAnOwedRemoval() {
        list("a", "b");
        run(source(null, null));
        String run = stateStore.startRun(sourceKey()).orElseThrow();
        stateStore.enqueueWork(sourceKey(), run, new IngestionWorkQueue.WorkRequest("b", "v2",
                WorkPayloads.encode(WorkItem.upsert("b", "v2", Partition.IMPLICIT, Map.of(), null))), clock);
        stateStore.finishRun(new IngestionRun(run, sourceKey(), IngestionRun.Status.COMPLETED, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));
        stateStore.oweRemovals(sourceKey(), null, List.of(IIngestionStateStore.OwedRemoval.run(run)));
        armed.clear();
        embeddingStore.withFailingRemoval();
        IngestionSource refused = source(null, null);

        pipeline().run(KB, oversized(refused), refused, Mode.INGEST, null, IngestionRun.Trigger.CONTINUATION);

        assertEquals(1, stateStore.owedRemovals(sourceKey()).size());
        assertEquals(clock.plus(IngestionPipeline.MAX_WORK_RETRY_BACKOFF), armed.getLast());
    }

    @Test
    @DisplayName("a run ceiling does not take the wake-up of a removal still owed, and the woken run embeds nothing")
    void aRunCeilingStopStillWakesForAnOwedRemoval() {
        assertAnOwedRemovalWakesTheSource(source(0.0025, null));
    }

    @Test
    @DisplayName("a removal still owed does not wait for the month a monthly ceiling waits for")
    void aMonthlyCeilingStopStillWakesForAnOwedRemoval() {
        IngestionSource source = source(null, null);
        source.settings().setMaxCostPerMonthUsd(0.0025);
        assertAnOwedRemovalWakesTheSource(source);
    }

    private void assertAnOwedRemovalWakesTheSource(IngestionSource source) {
        list("a", "b", "c", "d");
        run(source);
        assertEquals(List.of("a", "b"), embedded);
        assertEquals(2, counts().outstanding(), "what did not fit waits");
        stateStore.oweRemovals(sourceKey(), null,
                List.of(IIngestionStateStore.OwedRemoval.run(lastRun().runId())));
        embeddingStore.withFailingRemoval();
        embedded.clear();
        armed.clear();

        pipeline().run(KB, knowledgeBase(), source, Mode.INGEST, null, IngestionRun.Trigger.CONTINUATION);

        assertEquals(1, stateStore.owedRemovals(sourceKey()).size(), "the store still refuses");
        assertTrue(embedded.isEmpty(), "the ceiling still holds");
        assertEquals(clock.plus(IngestionPipeline.MAX_WORK_RETRY_BACKOFF), armed.getLast());
    }

    @Test
    @DisplayName("a deletion an older node gave up on is taken up again by the source's next run")
    void aDeletionGivenUpByAnOlderNodeIsTakenUpAgain() {
        list("a", "b");
        run(source(null, null));
        String run = stateStore.startRun(sourceKey()).orElseThrow();
        stateStore.enqueueWork(sourceKey(), run, new IngestionWorkQueue.WorkRequest("a", IngestionWorkQueue.DELETE_TOKEN,
                WorkPayloads.encode(WorkItem.delete("a", Partition.IMPLICIT))), clock);
        var claim = stateStore.claimWork(sourceKey(), run, 1, clock, clock.plus(Duration.ofMinutes(30))).getFirst();
        // As a node from before deletions were retried for ever leaves it.
        stateStore.failWork(sourceKey(), "a", run, claim.workVersion(), "vector store down", clock, 1);
        stateStore.finishRun(new IngestionRun(run, sourceKey(), IngestionRun.Status.COMPLETED, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));
        assertEquals(1, counts().failed());

        pipeline().run(KB, knowledgeBase(), source(null, null), Mode.INGEST, null, IngestionRun.Trigger.CONTINUATION);

        assertTrue(embeddingStore.segmentsOf("a").isEmpty());
        assertEquals(0, counts().failed());
    }

    // === the tenant's spend event, and the turn of the day ===

    @Test
    @DisplayName("a size hint that is not a number counts as none")
    void aMalformedSizeHintCountsAsNone() {
        assertEquals(OptionalLong.of(12), IngestionPipeline.mediaBytesHint(sized("12")));
        assertEquals(OptionalLong.empty(), IngestionPipeline.mediaBytesHint(sized("12 kB")));
    }

    private static WorkItem sized(String bytes) {
        return new WorkItem("a", "v1", WorkItem.Action.UPSERT, Partition.IMPLICIT.id(),
                Map.of(WorkItem.HINT_MEDIA_BYTES, bytes), null);
    }

    private TenantQuotaService quotaAnswering(QuotaCheckResult first, QuotaCheckResult... then) {
        var quota = mock(TenantQuotaService.class);
        when(quota.getDefaultTenantId()).thenReturn("default");
        when(quota.checkCostBudget(anyString(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        when(quota.recordCost(anyString(), anyDouble())).thenReturn(first, then);
        return quota;
    }

    @Test
    @DisplayName("a charge the tenant counter could not take reaches the spend sinks once, with the write that took it")
    void aCarriedTenantChargeIsReportedOnce() {
        list("a", "b");
        budgets.spendSinks = mock(SpendSinks.class);
        reportedTokensPerCall = 7;
        var pipeline = pipeline();
        var quota = quotaAnswering(QuotaCheckResult.unavailable("down"), QuotaCheckResult.OK);
        pipeline.setTenantQuotaService(quota);

        pipeline.run(KB, knowledgeBase(), source(1.0, null), Mode.INGEST, null, IngestionRun.Trigger.MANUAL);

        var charged = ArgumentCaptor.forClass(Double.class);
        verify(quota, times(2)).recordCost(anyString(), charged.capture());
        var event = ArgumentCaptor.forClass(SpendEvent.class);
        verify(budgets.spendSinks).fire(event.capture());
        assertEquals(charged.getAllValues().get(1), event.getValue().usd(), 1e-12);
        assertEquals(2 * charged.getAllValues().get(0), event.getValue().usd(), 1e-12);
        assertEquals(14, event.getValue().inputTokens());
    }

    @Test
    @DisplayName("a charge the tenant counter never took reaches no spend sink")
    void anUnrecordedTenantChargeIsNotReported() {
        list("a", "b");
        budgets.spendSinks = mock(SpendSinks.class);
        var pipeline = pipeline();
        pipeline.setTenantQuotaService(quotaAnswering(QuotaCheckResult.unavailable("down"),
                QuotaCheckResult.unavailable("down")));

        pipeline.run(KB, knowledgeBase(), source(1.0, null), Mode.INGEST, null, IngestionRun.Trigger.MANUAL);

        verify(budgets.spendSinks, never()).fire(any());
    }

    @Test
    @DisplayName("a day ceiling that refuses just before midnight resumes at that midnight, not the one after")
    void aRefusalBeforeMidnightResumesAtThatMidnight() {
        list("a", "b", "c");
        clock = Instant.parse("2026-11-23T23:59:59Z");
        budgets = IngestionBudgets.local(new InMemoryIngestionBudgetStore() {
            @Override
            public boolean reserve(String budgetKey, long amount, long limit, Instant expiresAt) {
                boolean granted = super.reserve(budgetKey, amount, limit, expiresAt);
                if (!granted) {
                    clock = Instant.parse("2026-11-24T00:00:01Z");
                }
                return granted;
            }
        });

        IngestionReport report = run(source(null, 0.0025));

        assertEquals(Instant.parse("2026-11-24T00:00:00Z"), report.resumeAfter());
    }
}
