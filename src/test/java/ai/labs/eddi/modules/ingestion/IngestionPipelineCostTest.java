/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.connector.Coverage;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryResult;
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
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.store.embedding.EmbeddingStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Embedding cost in {@link IngestionPipeline}: priced from tokens, counted per
 * source and month, and stopped at the source's and the tenant's monthly
 * ceilings before the provider is paid.
 */
class IngestionPipelineCostTest {

    private static final String KB = "5a8b1c2d3e4f5a6b7c8d9e0f";
    /**
     * USD per million tokens: the highest price a source may set by default, a
     * tenth of a cent per token.
     */
    private static final double PRICE = 1_000.0;
    private static final String BODY = "abcd".repeat(25);

    private InMemoryIngestionStateStore stateStore;
    private RecordingEmbeddingStore embeddingStore;
    private EmbeddingStoreFactory storeFactory;
    private EmbeddingModelFactory modelFactory;
    private EmbeddingModel model;
    private SimpleMeterRegistry meters;
    private Integer reportedTokens;

    @BeforeEach
    void setUp() {
        stateStore = new InMemoryIngestionStateStore();
        embeddingStore = new RecordingEmbeddingStore();
        storeFactory = mock(EmbeddingStoreFactory.class);
        modelFactory = mock(EmbeddingModelFactory.class);
        model = mock(EmbeddingModel.class);
        meters = new SimpleMeterRegistry();
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);
        when(model.embedAll(any())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            var embeddings = segments.stream().map(segment -> Embedding.from(new float[]{0.1f})).toList();
            return reportedTokens == null ? Response.from(embeddings) : Response.from(embeddings, new TokenUsage(reportedTokens));
        });
    }

    /** Hands over its documents as prefetched text, listing in full. */
    private static class Texts implements SourceConnector {
        List<String> ids = List.of("a", "b");

        @Override
        public String type() {
            return IngestionSource.TYPE_WEB;
        }

        @Override
        public DiscoveryResult discover(DiscoveryContext context) {
            for (String id : ids) {
                if (context.isCancelled()) {
                    return DiscoveryResult.of(StopReason.CANCELLED, Coverage.PARTIAL);
                }
                context.accept(WorkItem.prefetched(new SourceDocument(id, new Content.Text(BODY + " " + id), null, null, false,
                        Map.of(SourceMetadataKeys.TITLE, id, SourceMetadataKeys.CITATION_URL, "doc:" + id)), context.partition()));
            }
            return DiscoveryResult.of(StopReason.COMPLETED, Coverage.FULL_LISTING);
        }

        @Override
        public SourceDocument fetch(WorkItem item, SourceContext context) {
            throw new UnsupportedOperationException();
        }
    }

    /**
     * Lists its documents without content, so they are queued and the drain
     * fetches, embeds and charges them — the path Drive and SharePoint take.
     */
    private static class Listed implements SourceConnector {
        List<String> ids = List.of("a", "b");

        @Override
        public String type() {
            return IngestionSource.TYPE_WEB;
        }

        @Override
        public DiscoveryResult discover(DiscoveryContext context) {
            for (String id : ids) {
                context.accept(WorkItem.upsert(id, "v1", context.partition(), null));
            }
            return DiscoveryResult.of(StopReason.COMPLETED, Coverage.FULL_LISTING);
        }

        @Override
        public SourceDocument fetch(WorkItem item, SourceContext context) {
            String id = item.documentId();
            return new SourceDocument(id, new Content.Text(BODY + " " + id), null, null, false,
                    Map.of(SourceMetadataKeys.TITLE, id, SourceMetadataKeys.CITATION_URL, "doc:" + id));
        }
    }

    private IngestionPipeline pipeline(SourceConnector connector) {
        return new IngestionPipeline(SourceConnectors.of(connector), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), modelFactory, storeFactory, meters);
    }

    private static RagConfiguration knowledgeBase() {
        var config = new RagConfiguration();
        config.setName("kb");
        config.setChunkSize(400);
        config.setChunkOverlap(0);
        return config;
    }

    private static IngestionSource source(Double pricePerMillion, Double monthlyCap) {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        var source = new IngestionSource();
        source.setId("src-1");
        source.setName("costed");
        source.setWeb(web);
        var settings = new IngestionSource.IngestionSettings();
        settings.setTombstoneAfterMissedRuns(1);
        settings.setCostPerMillionTokens(pricePerMillion);
        settings.setMaxCostPerMonthUsd(monthlyCap);
        source.setSettings(settings);
        return source;
    }

    private static String key() {
        return IngestionPipeline.stateKey(KB, source(null, null));
    }

    private static YearMonth thisMonth() {
        return YearMonth.now(ZoneOffset.UTC);
    }

    /**
     * What one document costs at {@link #PRICE}, measured by a preview of it alone.
     */
    private double costOfOneDocument() {
        var one = new Texts();
        one.ids = List.of("a");
        return pipeline(one).run(KB, knowledgeBase(), source(PRICE, null), Mode.PREVIEW).costUsd();
    }

    @Test
    @DisplayName("a priced run reports what it spent, and records it against the source's month")
    void spendIsRecordedPerMonth() {
        double perDocument = costOfOneDocument();
        assertTrue(perDocument > 0, "the preview projects a cost");

        IngestionReport report = pipeline(new Texts()).run(KB, knowledgeBase(), source(PRICE, null), Mode.INGEST);

        assertEquals(2 * perDocument, report.costUsd(), 1e-6, "the run cost what the preview projected");
        assertEquals(report.costUsd(), stateStore.monthlySpend(key(), thisMonth()), 1e-6);
    }

    @Test
    @DisplayName("a preview projects the cost without recording any spend")
    void previewRecordsNoSpend() {
        IngestionReport preview = pipeline(new Texts()).run(KB, knowledgeBase(), source(PRICE, null), Mode.PREVIEW);

        assertTrue(preview.costUsd() > 0);
        assertEquals(0.0, stateStore.monthlySpend(key(), thisMonth()));
    }

    @Test
    @DisplayName("the monthly ceiling stops the run before the embedding that would cross it")
    void monthlyCeilingStopsBeforePaying() {
        double perDocument = costOfOneDocument();

        IngestionReport report = pipeline(new Texts()).run(KB, knowledgeBase(), source(PRICE, perDocument * 1.5), Mode.INGEST);

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), "a budget stop is not a failure");
        assertEquals(1, report.documentsIngested());
        assertTrue(embeddingStore.segmentsOf("b").isEmpty(), "b was not embedded, so not paid for");
        assertEquals(perDocument, stateStore.monthlySpend(key(), thisMonth()), 1e-6);
        assertFalse(report.tombstoningSkipped(), "a listing that carries its documents goes on past the ceiling");
        assertEquals(1.0, meters.find("eddi.ingestion.budget.exhausted").tag("scope", "sourceMonthly").counter().count());
    }

    @Test
    @DisplayName("a ceiling met in the drain, where queued documents are charged, is reported as BUDGET_EXHAUSTED")
    void ceilingMetInTheDrainIsReported() {
        double perDocument = costOfOneDocument();

        IngestionReport report = pipeline(new Listed()).run(KB, knowledgeBase(), source(PRICE, perDocument * 1.5),
                Mode.INGEST);

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), "a budget stop is not a failure");
        assertEquals(1, report.documentsIngested());
        assertTrue(embeddingStore.segmentsOf("b").isEmpty(), "b was not embedded, so not paid for");
        assertEquals(1, stateStore.workCounts(key(), Instant.now()).outstanding(), "b waits in the work table");
    }

    @Test
    @DisplayName("a budget stop followed by a throttled listing page reports the budget in both its outcome and its stop reason")
    void budgetStopWinsOverALaterListingThrottle() {
        double perDocument = costOfOneDocument();
        // Hands its documents over where it found them and keeps paging after the
        // stop, until the next page is throttled.
        var connector = new SourceConnector() {
            @Override
            public String type() {
                return IngestionSource.TYPE_WEB;
            }

            @Override
            public SourceDocument fetch(WorkItem item, SourceContext context) {
                throw new UnsupportedOperationException();
            }

            @Override
            public DiscoveryResult discover(DiscoveryContext context) throws SourceException {
                for (String id : List.of("a", "b")) {
                    context.accept(WorkItem.prefetched(new SourceDocument(id, new Content.Text(BODY + " " + id), null, null,
                            false, Map.of(SourceMetadataKeys.TITLE, id, SourceMetadataKeys.CITATION_URL, "doc:" + id)),
                            context.partition()));
                }
                throw new SourceException(new SourceError.Throttled("429 on the next page", Duration.ofSeconds(60)));
            }
        };

        IngestionReport report = pipeline(connector).run(KB, knowledgeBase(), source(PRICE, perDocument * 1.5), Mode.INGEST);

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), "the outcome follows the stop reason");
    }

    @Test
    @DisplayName("what earlier runs spent this month counts against the ceiling")
    void earlierSpendCounts() {
        double perDocument = costOfOneDocument();
        stateStore.addSpend(key(), thisMonth(), perDocument * 2);

        IngestionReport report = pipeline(new Texts()).run(KB, knowledgeBase(), source(PRICE, perDocument * 2.5), Mode.INGEST);

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(0, report.documentsIngested());
    }

    @Test
    @DisplayName("the tenant's budget is checked before each embedding and charged after it")
    void tenantBudget() {
        double perDocument = costOfOneDocument();
        var tenant = mock(TenantQuotaService.class);
        when(tenant.getDefaultTenantId()).thenReturn("t1");
        when(tenant.checkCostBudget(eq("t1"), anyDouble()))
                .thenReturn(QuotaCheckResult.OK)
                .thenReturn(QuotaCheckResult.denied("monthly budget reached"));
        var pipeline = pipeline(new Texts());
        pipeline.setTenantQuotaService(tenant);

        IngestionReport report = pipeline.run(KB, knowledgeBase(), source(PRICE, null), Mode.INGEST);

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(1, report.documentsIngested());
        verify(tenant).recordCost(eq("t1"), eq(perDocument));
        assertEquals(1.0, meters.find("eddi.ingestion.budget.exhausted").tag("scope", "tenantMonthly").counter().count());
    }

    @Test
    @DisplayName("an unpriced model is held to no source ceiling, still asks the tenant gate, and reports the per-segment rate")
    void unpricedModelUsesTheSegmentRate() {
        var tenant = mock(TenantQuotaService.class);
        when(tenant.getDefaultTenantId()).thenReturn("t1");
        when(tenant.checkCostBudget(eq("t1"), anyDouble())).thenReturn(QuotaCheckResult.OK);
        var source = source(null, 0.0);
        source.settings().setCostPerThousandSegments(1000.0);
        var pipeline = pipeline(new Texts());
        pipeline.setTenantQuotaService(tenant);

        IngestionReport report = pipeline.run(KB, knowledgeBase(), source, Mode.INGEST);

        assertEquals(2, report.documentsIngested(), "a zero ceiling does not stop a run that costs nothing it can price");
        assertEquals(report.segmentsStored(), report.costUsd(), 1e-6, "one dollar per segment");
        verify(tenant, times(2)).checkCostBudget("t1", 0.0);
        verify(tenant, never()).recordCost(anyString(), anyDouble());
    }

    @Test
    @DisplayName("a tenant past its budget ingests nothing more, even with an embedding model that has no price")
    void unpricedModelStopsAtAnExhaustedTenantBudget() {
        var tenant = mock(TenantQuotaService.class);
        when(tenant.getDefaultTenantId()).thenReturn("t1");
        when(tenant.checkCostBudget(eq("t1"), anyDouble())).thenReturn(QuotaCheckResult.denied("monthly budget reached"));
        var pipeline = pipeline(new Texts());
        pipeline.setTenantQuotaService(tenant);

        IngestionReport report = pipeline.run(KB, knowledgeBase(), source(null, null), Mode.INGEST);

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(0, report.documentsIngested());
    }

    @Test
    @DisplayName("the spend is recorded even when the ceiling read and the tenant ledger fail after the provider was paid")
    void spendSurvivesLedgerFailures() {
        double perDocument = costOfOneDocument();
        var tenant = mock(TenantQuotaService.class);
        when(tenant.getDefaultTenantId()).thenReturn("t1");
        when(tenant.checkCostBudget(eq("t1"), anyDouble())).thenReturn(QuotaCheckResult.OK);
        doThrow(new IllegalStateException("quota store down")).when(tenant).recordCost(anyString(), anyDouble());
        boolean[] spendReadable = {false};
        stateStore = new InMemoryIngestionStateStore() {
            @Override
            public synchronized double monthlySpend(String sourceId, YearMonth month) {
                if (!spendReadable[0]) {
                    throw new IllegalStateException("spend unreadable");
                }
                return super.monthlySpend(sourceId, month);
            }
        };
        var pipeline = pipeline(new Texts());
        pipeline.setTenantQuotaService(tenant);

        IngestionReport report = pipeline.run(KB, knowledgeBase(), source(PRICE, null), Mode.INGEST);
        spendReadable[0] = true;

        assertEquals(2, report.documentsIngested(), "a ledger that cannot be written does not fail paid work");
        assertEquals(2 * perDocument, stateStore.monthlySpend(key(), thisMonth()), 1e-6);
    }

    @Test
    @DisplayName("a spend read that fails is read again by the next document, not taken as nothing spent")
    void failedSpendReadIsNotCached() {
        double perDocument = costOfOneDocument();
        double cap = 10 * perDocument;
        boolean[] failNextRead = {true};
        int[] reads = {0};
        stateStore = new InMemoryIngestionStateStore() {
            @Override
            public synchronized double monthlySpend(String sourceId, YearMonth month) {
                reads[0]++;
                if (failNextRead[0]) {
                    failNextRead[0] = false;
                    throw new IllegalStateException("spend unreadable");
                }
                return super.monthlySpend(sourceId, month);
            }
        };
        // Half a document short of the cap: the next document would cross it.
        stateStore.addSpend(key(), thisMonth(), cap - perDocument / 2);

        IngestionReport report = pipeline(new Texts()).run(KB, knowledgeBase(), source(PRICE, cap), Mode.INGEST);

        assertEquals(2, reads[0], "the run went on to b and read the spend again");
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason(), "b was refused by the ceiling");
        assertEquals(0, report.documentsIngested(), "b was checked against the stored spend, not against zero");
        assertEquals(cap - perDocument / 2, stateStore.monthlySpend(key(), thisMonth()), 1e-9, "nothing more was paid");
    }

    @Test
    @DisplayName("a spend write that fails on the run's last charge is written when the run ends")
    void spendUnwrittenAtTheEndIsWrittenThen() {
        double perDocument = costOfOneDocument();
        int[] writes = {0};
        stateStore = new InMemoryIngestionStateStore() {
            @Override
            public synchronized void addSpend(String sourceId, YearMonth month, double usd) {
                if (writes[0]++ == 1) {
                    throw new IllegalStateException("ledger down");
                }
                super.addSpend(sourceId, month, usd);
            }
        };

        IngestionReport report = pipeline(new Texts()).run(KB, knowledgeBase(), source(PRICE, null), Mode.INGEST);

        assertEquals(2, report.documentsIngested());
        assertEquals(3, writes[0], "one write per charge, and one more at the end");
        assertEquals(2 * perDocument, stateStore.monthlySpend(key(), thisMonth()), 1e-6,
                "no later charge followed the failed one, so the end of the run wrote it");
    }

    @Test
    @DisplayName("a tenant charge answered 'accounting unavailable' is carried and written with the next one")
    void unavailableTenantAccountingIsCarried() {
        double perDocument = costOfOneDocument();
        var tenant = mock(TenantQuotaService.class);
        when(tenant.getDefaultTenantId()).thenReturn("t1");
        when(tenant.checkCostBudget(eq("t1"), anyDouble())).thenReturn(QuotaCheckResult.OK);
        when(tenant.recordCost(eq("t1"), anyDouble()))
                .thenReturn(QuotaCheckResult.unavailable("quota store unreadable"))
                .thenReturn(QuotaCheckResult.OK);
        var pipeline = pipeline(new Texts());
        pipeline.setTenantQuotaService(tenant);

        pipeline.run(KB, knowledgeBase(), source(PRICE, null), Mode.INGEST);

        var charged = ArgumentCaptor.forClass(Double.class);
        verify(tenant, times(2)).recordCost(eq("t1"), charged.capture());
        assertEquals(perDocument, charged.getAllValues().get(0), 1e-6);
        assertEquals(2 * perDocument, charged.getAllValues().get(1), 1e-6, "the unrecorded first charge rides along");
    }

    @Test
    @DisplayName("spend carried across the turn of the month is charged to the month it was spent in")
    void carriedSpendKeepsItsMonth() {
        double perDocument = costOfOneDocument();
        Instant[] now = {Instant.parse("2026-11-30T23:59:00Z")};
        int[] writes = {0};
        stateStore = new InMemoryIngestionStateStore() {
            @Override
            public synchronized void addSpend(String sourceId, YearMonth month, double usd) {
                if (writes[0]++ == 0) {
                    // The first charge fails just before midnight; the next comes in December.
                    now[0] = Instant.parse("2026-12-01T00:01:00Z");
                    throw new IllegalStateException("ledger down");
                }
                super.addSpend(sourceId, month, usd);
            }
        };
        var tenant = mock(TenantQuotaService.class);
        when(tenant.getDefaultTenantId()).thenReturn("t1");
        when(tenant.checkCostBudget(eq("t1"), anyDouble())).thenReturn(QuotaCheckResult.OK);
        when(tenant.recordCost(eq("t1"), anyDouble()))
                .thenReturn(QuotaCheckResult.unavailable("quota store unreadable"))
                .thenReturn(QuotaCheckResult.OK);
        var pipeline = pipeline(new Texts());
        pipeline.clock = () -> now[0];
        pipeline.setTenantQuotaService(tenant);

        pipeline.run(KB, knowledgeBase(), source(PRICE, null), Mode.INGEST);

        assertEquals(perDocument, stateStore.monthlySpend(key(), YearMonth.of(2026, 11)), 1e-6,
                "the carried charge went to November");
        assertEquals(perDocument, stateStore.monthlySpend(key(), YearMonth.of(2026, 12)), 1e-6,
                "December carries only its own charge");
        var charged = ArgumentCaptor.forClass(Double.class);
        verify(tenant, times(2)).recordCost(eq("t1"), charged.capture());
        assertEquals(perDocument, charged.getAllValues().get(1), 1e-6,
                "the tenant ledger charges only its current window, so November's carry is not charged to December");
    }

    @Test
    @DisplayName("a monthly cost ceiling arms the continuation for the start of next month (UTC)")
    void costCeilingArmsTheContinuationForNextMonth() {
        double perDocument = costOfOneDocument();
        List<Instant> armed = new ArrayList<>();
        var pipeline = pipeline(new Listed());
        pipeline.clock = () -> Instant.parse("2026-12-21T10:00:00Z");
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

        IngestionReport report = pipeline.run(KB, knowledgeBase(), source(PRICE, perDocument * 1.5), Mode.INGEST);

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(Instant.parse("2027-01-01T00:00:00Z").plus(IngestionPipeline.CONTINUATION_DELAY),
                armed.get(armed.size() - 1), "a source with no cron would otherwise never take b");
    }

    @Test
    @DisplayName("a ceiling stop on the last day of a month arms the continuation for the next month even when the run ends after midnight")
    void costCeilingStopBeforeMidnightWakesAtTheNextMonth() {
        double perDocument = costOfOneDocument();
        List<Instant> armed = new ArrayList<>();
        var pipeline = pipeline(new Listed());
        // December 31 until the ceiling stops the run, January 1 for the closing work.
        pipeline.clock = () -> meters.find("eddi.ingestion.budget.exhausted").counter() == null
                ? Instant.parse("2026-12-31T23:59:59Z")
                : Instant.parse("2027-01-01T00:00:00Z");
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

        IngestionReport report = pipeline.run(KB, knowledgeBase(), source(PRICE, perDocument * 1.5), Mode.INGEST);

        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(Instant.parse("2027-01-01T00:00:00Z").plus(IngestionPipeline.CONTINUATION_DELAY), armed.get(armed.size() - 1),
                "not the start of February: the reset month is the one after the stop month");
    }

    @Test
    @DisplayName("a spend write that failed is written with the next charge, so a short ledger outage loses nothing")
    void failedSpendWriteIsCarriedToTheNextCharge() {
        double perDocument = costOfOneDocument();
        int[] writes = {0};
        stateStore = new InMemoryIngestionStateStore() {
            @Override
            public synchronized void addSpend(String sourceId, YearMonth month, double usd) {
                if (writes[0]++ == 0) {
                    throw new IllegalStateException("ledger down");
                }
                super.addSpend(sourceId, month, usd);
            }
        };

        IngestionReport report = pipeline(new Texts()).run(KB, knowledgeBase(), source(PRICE, null), Mode.INGEST);

        assertEquals(2, report.documentsIngested());
        assertEquals(2 * perDocument, stateStore.monthlySpend(key(), thisMonth()), 1e-6,
                "the first, unwritten charge is added to the second");
    }

    @Test
    @DisplayName("an embedding the provider was paid for is charged even when storing its vectors fails")
    @SuppressWarnings("unchecked")
    void paidEmbeddingIsChargedWhenTheStoreFails() {
        double perDocument = costOfOneDocument();
        EmbeddingStore<TextSegment> failing = mock(EmbeddingStore.class);
        when(failing.addAll(any(), any())).thenThrow(new IllegalStateException("store unavailable"));
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(failing);

        IngestionReport report = pipeline(new Texts()).run(KB, knowledgeBase(), source(PRICE, null), Mode.INGEST);

        assertEquals(2, report.documentsFailed());
        assertEquals(2 * perDocument, stateStore.monthlySpend(key(), thisMonth()), 1e-6, "both embeddings were paid for");
    }

    @Test
    @DisplayName("the provider's token count is charged when it reports one")
    void reportedTokensArePriced() {
        reportedTokens = 7;
        var one = new Texts();
        one.ids = List.of("a");

        IngestionReport report = pipeline(one).run(KB, knowledgeBase(), source(PRICE, null), Mode.INGEST);

        assertEquals(7 * PRICE / 1_000_000, report.costUsd(), 1e-9);
    }

    @Test
    @DisplayName("a token count no text of this size can have is charged at its cap")
    void implausibleReportedTokensAreCapped() {
        reportedTokens = 2_000_000_000;
        var one = new Texts();
        one.ids = List.of("a");

        IngestionReport report = pipeline(one).run(KB, knowledgeBase(), source(PRICE, null), Mode.INGEST);

        assertTrue(report.costUsd() >= 10_000 * PRICE / 1_000_000 && report.costUsd() < 11_000 * PRICE / 1_000_000,
                String.valueOf(report.costUsd()));
    }

    @Test
    @DisplayName("a dollar budget whose stored price is above the maximum stops the run, and the run names that price")
    void storedPriceAboveTheMaximumIsNamed() {
        var source = source(20_000.0, null);
        source.getSettings().setMaxCostPerRunUsd(5.0);

        IngestionReport report = pipeline(new Texts()).run(KB, knowledgeBase(), source, Mode.INGEST);

        assertEquals(0, report.documentsIngested());
        assertTrue(report.toString().contains("settings.costPerMillionTokens must be a number between 0 and 1000"), report.toString());
    }
}
