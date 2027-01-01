/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.crawl.FakeSite;
import ai.labs.eddi.modules.ingestion.crawl.PageFetcher.FetchCommand;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.ingestion.files.InMemoryIngestedFileStore;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A web crawl stopped by a dollar ceiling: nothing more is paid for, and the
 * crawl still goes over the site, so pages that are gone do not stay
 * searchable.
 */
class IngestionBudgetCrawlTest {

    private static final String KB = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String SITE = "https://example.com";
    private static final String HUB = SITE + "/";
    private static final String A = SITE + "/a";
    private static final String B = SITE + "/b";
    private static final String GONE = SITE + "/gone";

    /** The dollar ceilings a run can stop at. */
    private enum Ceiling {
        RUN, DAY, MONTH, TENANT
    }

    private InMemoryIngestionStateStore stateStore;
    private RecordingEmbeddingStore embeddingStore;
    private EmbeddingStoreFactory storeFactory;
    private EmbeddingModelFactory modelFactory;
    private IngestionBudgets budgets;
    private TenantQuotaService quota;
    private Instant clock;
    private int calls;
    private final List<Instant> armed = new ArrayList<>();

    @BeforeEach
    void setUp() {
        stateStore = new InMemoryIngestionStateStore();
        budgets = IngestionBudgets.local(new InMemoryIngestionBudgetStore());
        embeddingStore = new RecordingEmbeddingStore();
        storeFactory = mock(EmbeddingStoreFactory.class);
        modelFactory = mock(EmbeddingModelFactory.class);
        quota = null;
        clock = Instant.parse("2026-11-23T09:00:00Z");
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        EmbeddingModel model = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                calls++;
                return Response.from(segments.stream().map(s -> Embedding.from(new float[]{0.1f})).toList());
            }
        };
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);
    }

    private IngestionReport run(FakeSite site, IngestionSource source) {
        var pipeline = new IngestionPipeline(new WebCrawler(site), new HtmlToMarkdownConverter(), stateStore,
                new InMemoryIngestedFileStore(),
                new DocumentExtractors(List.of(new PlainTextExtractor())), modelFactory, storeFactory,
                new SimpleMeterRegistry());
        pipeline.clock = () -> clock;
        pipeline.budgets = budgets;
        if (quota != null) {
            pipeline.setTenantQuotaService(quota);
        }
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
        RagConfiguration knowledgeBase = new RagConfiguration();
        knowledgeBase.setName("kb");
        knowledgeBase.setChunkSize(400);
        knowledgeBase.setChunkOverlap(0);
        return pipeline.run(KB, knowledgeBase, source, Mode.INGEST, null, IngestionRun.Trigger.MANUAL);
    }

    private static IngestionSource source(int missedRuns) {
        var web = new IngestionSource.WebSource();
        web.setStartUrl(HUB);
        web.setRespectRobots(false);
        web.setRequestDelayMs(0);
        var source = new IngestionSource();
        source.setId("src-1");
        source.setName("crawled");
        source.setWeb(web);
        var settings = new IngestionSource.IngestionSettings();
        settings.setTombstoneAfterMissedRuns(missedRuns);
        settings.setCostPerMillionTokens(500.0);
        // High until a test spends it: the day's ledger is only written under a
        // ceiling.
        settings.setMaxCostPerDayUsd(100.0);
        source.setSettings(settings);
        return source;
    }

    private static String page(String text, String... links) {
        var html = new StringBuilder("<html><head><title>T</title></head><body><main><p>")
                .append(text).append(' ').append("The quick brown fox jumps over the lazy dog. ".repeat(6))
                .append("</p>");
        for (String link : links) {
            html.append("<a href=\"").append(link).append("\">x</a> ");
        }
        return html.append("</main></body></html>").toString();
    }

    private static FakeSite firstSite() {
        return new FakeSite()
                .page(HUB, page("hub one", A, B, GONE))
                .page(A, page("a one"))
                .page(B, page("b one"))
                .page(GONE, page("gone one"));
    }

    /** Every surviving page changed, and /gone is no longer there or linked. */
    private static FakeSite secondSite() {
        return new FakeSite()
                .page(HUB, page("hub two", A, B))
                .page(A, page("a two"))
                .page(B, page("b two"));
    }

    /** Spends {@code ceiling} so that the next run stops at it. */
    private void spend(Ceiling ceiling, IngestionSource source, double firstRunCost) {
        double perPage = firstRunCost / 4;
        var settings = source.getSettings();
        switch (ceiling) {
            // One page still fits; the run stops at the second.
            case RUN -> settings.setMaxCostPerRunUsd(perPage * 1.5);
            case DAY -> settings.setMaxCostPerDayUsd(perPage * 1.5);
            case MONTH -> settings.setMaxCostPerMonthUsd(perPage * 1.5);
            case TENANT -> {
                quota = mock(TenantQuotaService.class);
                when(quota.getDefaultTenantId()).thenReturn("default");
                when(quota.checkCostBudget(anyString(), anyDouble())).thenReturn(QuotaCheckResult.denied("spent"));
                when(quota.recordCost(anyString(), anyDouble())).thenReturn(QuotaCheckResult.OK);
            }
        }
    }

    private void fund(IngestionSource source) {
        var settings = source.getSettings();
        settings.setMaxCostPerRunUsd(null);
        settings.setMaxCostPerDayUsd(100.0);
        settings.setMaxCostPerMonthUsd(null);
        quota = null;
    }

    private boolean holds(String documentId, String text) {
        return embeddingStore.textsOf(documentId).stream().anyMatch(stored -> stored.contains(text));
    }

    @ParameterizedTest
    @EnumSource(Ceiling.class)
    @DisplayName("after a dollar stop the crawl goes on: the deleted page is retired, nothing more is paid for")
    void aDeletedPageIsRetiredAfterADollarStop(Ceiling ceiling) {
        var source = source(1);
        double cost = run(firstSite(), source).costUsd();
        assertEquals(4, calls);
        spend(ceiling, source, cost);
        armed.clear();

        IngestionReport report = run(secondSite(), source);

        int paid = ceiling == Ceiling.RUN ? 1 : 0;
        assertEquals(4 + paid, calls, "nothing is sent to the provider after the stop");
        assertEquals(WebCrawler.StopReason.BUDGET_EXHAUSTED, report.stopReason());
        assertEquals(1, report.documentsTombstoned());
        assertTrue(embeddingStore.segmentsOf(GONE).isEmpty(), "a deleted page must not stay searchable");
        assertEquals(3 - paid, report.documentsThrottled(), "the pages that wait");
        assertEquals(0, report.documentsFailed());
        assertTrue(holds(A, "a one"), "a changed page keeps its old vectors until it can be embedded");
        assertTrue(holds(B, "b one"));
        assertEquals(IngestionRun.Status.COMPLETED, stateStore.listRuns(sourceKey(), 1).get(0).status());
        assertTrue(armed.stream().allMatch(at -> at == null), "no continuation: nothing is queued");

        fund(source);
        IngestionReport funded = run(secondSite(), source);

        assertEquals(3 - paid, funded.documentsIngested(), "what waited is embedded");
        assertTrue(holds(A, "a two"));
        assertFalse(holds(A, "a one"));
        assertTrue(holds(B, "b two"));
        // The root page is stored without its trailing slash.
        assertTrue(holds(SITE, "hub two"));
    }

    @Test
    @DisplayName("after the stop not even a page that would still fit is paid for")
    void aCheaperPageIsNotPaidForAfterTheStop() {
        var source = source(1);
        FakeSite before = new FakeSite()
                .page(HUB, page("hub one", A, B))
                .page(A, page("a one"))
                .page(B, shortPage("b one"));
        run(before, source);
        assertEquals(3, calls);
        // 440 characters: the hub fits, /a then does not, and the short /b still would.
        source.getSettings().setMaxCostPerRunUsd(440 / 4 * 500.0 / 1_000_000);
        FakeSite after = new FakeSite()
                .page(HUB, page("hub two", A, B))
                .page(A, page("a two"))
                .page(B, shortPage("b two"));

        IngestionReport report = run(after, source);

        assertEquals(4, calls, "only the hub was sent");
        assertEquals(2, report.documentsThrottled());
        assertTrue(holds(B, "b one"));
    }

    private static String shortPage(String text) {
        return "<html><head><title>T</title></head><body><main><p>" + text + "</p></main></body></html>";
    }

    @Test
    @DisplayName("the configured number of missed runs still has to pass")
    void theGracePeriodStillApplies() {
        var source = source(2);
        double cost = run(firstSite(), source).costUsd();
        spend(Ceiling.MONTH, source, cost);

        assertEquals(0, run(secondSite(), source).documentsTombstoned());
        assertFalse(embeddingStore.segmentsOf(GONE).isEmpty());
        assertEquals(1, run(secondSite(), source).documentsTombstoned());
        assertTrue(embeddingStore.segmentsOf(GONE).isEmpty());
        assertEquals(4, calls);
    }

    @Test
    @DisplayName("a new page met after the stop is not embedded then, and is by the next funded run")
    void aNewPageWaits() {
        var source = source(1);
        double cost = run(firstSite(), source).costUsd();
        spend(Ceiling.MONTH, source, cost);
        String added = SITE + "/new";
        FakeSite site = firstSite().page(HUB, page("hub one", A, B, GONE, added)).page(added, page("new one"));

        IngestionReport report = run(site, source);

        assertEquals(4, calls);
        assertEquals(3, report.documentsUnchanged());
        assertTrue(embeddingStore.segmentsOf(added).isEmpty());
        fund(source);
        run(site, source);
        assertTrue(holds(added, "new one"));
    }

    @Test
    @DisplayName("a changed page deferred at the stop is still asked for with the old validator, and embedded")
    void validatorsAreNotAdvanced() {
        var source = source(1);
        source.getWeb().setMaxDepth(1);
        FakeSite before = new FakeSite()
                .page(HUB, page("hub one", A))
                .pageWithValidators(A, page("a one"), "\"e1\"", null);
        double cost = run(before, source).costUsd();
        spend(Ceiling.MONTH, source, cost * 2);
        FakeSite after = new FakeSite()
                .page(HUB, page("hub one", A))
                .pageWithValidators(A, page("a two"), "\"e2\"", null);
        run(after, source);
        run(after, source);

        fund(source);
        FakeSite funded = new FakeSite()
                .page(HUB, page("hub one", A))
                .pageWithValidators(A, page("a two"), "\"e2\"", null);
        run(funded, source);

        assertEquals("\"e1\"", funded.requests().stream().filter(r -> A.equals(r.url())).map(FetchCommand::ifNoneMatch)
                .findFirst().orElseThrow());
        assertTrue(holds(A, "a two"));
        assertEquals(3, calls);
    }

    @Test
    @DisplayName("a crawl cut by its page cap after the stop retires nothing")
    void aPageCapRetiresNothing() {
        var source = source(1);
        double cost = run(firstSite(), source).costUsd();
        spend(Ceiling.MONTH, source, cost);
        source.getWeb().setMaxPages(2);

        IngestionReport report = run(secondSite(), source);

        assertEquals(0, report.documentsTombstoned());
        assertTrue(report.tombstoningSkipped());
        assertFalse(embeddingStore.segmentsOf(GONE).isEmpty());
        assertEquals(4, calls);
    }

    @Test
    @DisplayName("a crawl that could not read a page's links after the stop retires nothing")
    void aFetchErrorRetiresNothing() {
        var source = source(1);
        double cost = run(firstSite(), source).costUsd();
        spend(Ceiling.MONTH, source, cost);

        IngestionReport report = run(secondSite().failure(A, "connection reset"), source);

        assertEquals(0, report.documentsTombstoned());
        assertTrue(report.tombstoningSkipped());
        assertFalse(embeddingStore.segmentsOf(GONE).isEmpty());
        assertEquals(4, calls);
    }

    @Test
    @DisplayName("a 404 met after the stop is handled as ever, and does not make the run a failed one")
    void aNotFoundPageAfterTheStop() {
        var source = source(1);
        double cost = run(firstSite(), source).costUsd();
        spend(Ceiling.MONTH, source, cost);
        // Still linked, and gone: nothing on the site is unchanged.
        FakeSite site = secondSite().page(HUB, page("hub two", A, B, GONE));

        IngestionReport report = run(site, source);

        assertEquals(1, report.documentsTombstoned());
        assertTrue(embeddingStore.segmentsOf(GONE).isEmpty());
        assertEquals(IngestionRun.Status.COMPLETED, stateStore.listRuns(sourceKey(), 1).get(0).status());
    }

    @Test
    @DisplayName("pages deferred after a purge keep the chunks they had before it")
    void theSweepWaitsForDeferredPages() {
        var source = source(1);
        double cost = run(firstSite(), source).costUsd();
        stateStore.purgeSource(sourceKey());
        spend(Ceiling.TENANT, source, cost);

        run(secondSite(), source);
        run(secondSite(), source);

        assertTrue(holds(A, "a one"), "the only chunks a waiting page has");
        assertTrue(holds(B, "b one"));
        fund(source);
        run(secondSite(), source);
        run(secondSite(), source);
        assertTrue(holds(A, "a two"));
        assertTrue(embeddingStore.segmentsOf(GONE).isEmpty(), "swept once everything has been embedded again");
    }

    @Test
    @DisplayName("a retired page that returns after the stop stays retired until it is embedded")
    void aReturningPageKeepsItsTombstoneUntilEmbedded() {
        var source = source(1);
        FakeSite with = new FakeSite()
                .page(HUB, page("hub one", GONE))
                .pageWithValidators(GONE, page("gone one"), "\"g1\"", null);
        double cost = run(with, source).costUsd();
        run(new FakeSite().page(HUB, page("hub two")), source);
        assertTrue(embeddingStore.segmentsOf(GONE).isEmpty());
        spend(Ceiling.MONTH, source, cost);
        FakeSite back = new FakeSite()
                .page(HUB, page("hub one", GONE))
                .conditional(GONE, page("gone one"), "\"g1\"");

        run(back, source);

        assertTrue(tombstoned(GONE), "nothing was embedded, so the row is still a retired one");
        fund(source);
        run(back, source);
        assertTrue(holds(GONE, "gone one"));
    }

    private boolean tombstoned(String documentId) {
        return stateStore.lookup(sourceKey(), documentId).orElseThrow().tombstoned();
    }

    private static String sourceKey() {
        return IngestionPipeline.stateKeyForSourceId(KB, "src-1");
    }
}
