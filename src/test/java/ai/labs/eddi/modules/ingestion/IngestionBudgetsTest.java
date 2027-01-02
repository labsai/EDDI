/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.pricing.ISpendSink;
import ai.labs.eddi.engine.pricing.ModelPriceCatalogs;
import ai.labs.eddi.engine.pricing.PriceCatalogSnapshot;
import ai.labs.eddi.engine.pricing.model.ModelPriceCatalog;
import ai.labs.eddi.engine.pricing.model.ModelPriceEntry;
import ai.labs.eddi.engine.pricing.model.UnpricedPolicy;
import ai.labs.eddi.engine.pricing.SpendEvent;
import ai.labs.eddi.engine.pricing.SpendSinks;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The price rule, the windows and the ledger of {@link IngestionBudgets}. */
class IngestionBudgetsTest {

    private static RagConfiguration knowledgeBase(String provider, String model) {
        RagConfiguration kb = new RagConfiguration();
        kb.setName("kb");
        kb.setEmbeddingProvider(provider);
        kb.setEmbeddingParameters(model == null ? Map.of() : Map.of("model", model));
        return kb;
    }

    private static IngestionSource source(Double perMillionTokens, Double perRun, Double perDay) {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        var source = new IngestionSource();
        source.setName("s");
        source.setWeb(web);
        var settings = new IngestionSource.IngestionSettings();
        settings.setCostPerMillionTokens(perMillionTokens);
        settings.setMaxCostPerRunUsd(perRun);
        settings.setMaxCostPerDayUsd(perDay);
        source.setSettings(settings);
        return source;
    }

    @Test
    @DisplayName("the source's price wins, then the catalog's for the model the factory builds; an unpriced model has none")
    void priceRule() {
        PriceCatalogSnapshot previous = ModelPriceCatalogs.current();
        ModelPriceCatalogs.publish(PriceCatalogSnapshot.of(new ModelPriceCatalog(1, UnpricedPolicy.ALLOW, null, null,
                List.of(ModelPriceEntry.of("gemini", "gemini-embedding-2", 0.2, null))), UnpricedPolicy.ALLOW));
        try {
            assertEquals(7.0, IngestionBudgets.pricePerMillionTokens(knowledgeBase("gemini", null),
                    source(7.0, null, null)));
            assertEquals(0.2, IngestionBudgets.pricePerMillionTokens(knowledgeBase("gemini", null),
                    source(null, null, null)), "the factory's default model, priced by the catalog");
            assertEquals(0.2, IngestionBudgets.pricePerMillionTokens(knowledgeBase("gemini", null),
                    source(1e12, null, null)), "a stored price above the range is not set");
            assertNull(IngestionBudgets.pricePerMillionTokens(knowledgeBase("ollama", "no-such-model"), source(1e12, null, null)));
            assertNull(IngestionBudgets.pricePerMillionTokens(knowledgeBase("ollama", "no-such-model"),
                    source(null, null, null)),
                    "a model the catalog does not price is unpriced, not priced at a neighbour's rate");
            assertEquals(0.0, IngestionBudgets.pricePerMillionTokens(knowledgeBase("ollama", "no-such-model"),
                    source(0.0, null, null)), "zero is a price: a local model");
        } finally {
            ModelPriceCatalogs.publish(previous);
        }
    }

    @Test
    @DisplayName("a reservation is settled at what was spent: the rest goes back, a reported overrun is added")
    void reservationsSettleAtTheActualSpend() {
        InMemoryIngestionBudgetStore ledger = new InMemoryIngestionBudgetStore();
        IngestionBudgets budgets = IngestionBudgets.local(ledger);
        Instant now = Instant.parse("2026-11-23T09:00:00Z");
        var reservation = budgets.reserveDailyUsd("kb:src", 0.010, 1.0, now).orElseThrow();

        budgets.settle(reservation, 4_000);
        assertEquals(0.004, budgets.spentTodayUsd("kb:src", now), 1e-9, "6,000 micro-dollars went back");

        var second = budgets.reserveDailyUsd("kb:src", 0.001, 1.0, now).orElseThrow();
        budgets.settle(second, 3_000);
        assertEquals(0.007, budgets.spentTodayUsd("kb:src", now), 1e-9, "the provider reported more: it was paid");
    }

    @Test
    @DisplayName("a dollar budget nothing prices is reported; an unbudgeted unpriced source is not")
    void unpricedBudgetsAreFound() {
        RagConfiguration kb = knowledgeBase("ollama", "no-such-model");
        kb.setSources(new ArrayList<>(List.of(source(null, null, null))));
        assertNull(IngestionBudgets.findUnpricedBudget(kb));

        kb.setSources(new ArrayList<>(List.of(source(null, null, 5.0))));
        String problem = IngestionBudgets.findUnpricedBudget(kb);
        assertNotNull(problem);
        assertTrue(problem.contains("costPerMillionTokens"), problem);
        assertThrows(IllegalArgumentException.class, () -> IngestionBudgets.requirePricedBudgets(kb));

        kb.setSources(new ArrayList<>(List.of(source(1.0, null, 5.0))));
        assertNull(IngestionBudgets.findUnpricedBudget(kb), "an explicit price prices it");

        kb.setSources(new ArrayList<>(List.of(source(20_000.0, null, 5.0))));
        String tooHigh = IngestionBudgets.findUnpricedBudget(kb);
        assertTrue(tooHigh.contains("its own price is not used")
                && tooHigh.contains("settings.costPerMillionTokens must be a number between 0 and 1000"), tooHigh);
    }

    @Test
    @DisplayName("a day is a UTC day, and a charge is never rounded down to nothing")
    void windowsAndRounding() {
        assertEquals(Instant.parse("2026-11-24T00:00:00Z"), IngestionBudgets.dayEnd(Instant.parse("2026-11-23T23:59:59Z")));
        assertEquals(Instant.parse("2026-11-25T00:00:00Z"), IngestionBudgets.dayEnd(Instant.parse("2026-11-24T00:00:00Z")));
        assertEquals(1L, IngestionBudgets.micros(1e-9));
        assertEquals(0L, IngestionBudgets.micros(0));
        assertEquals(0L, IngestionBudgets.micros(Double.NaN));
        assertEquals(3_000L, IngestionBudgets.limitMicros(0.003));
    }

    @Test
    @DisplayName("two nodes reserving one source's day at once never spend past it")
    void twoNodesNeverOverspend() throws Exception {
        InMemoryIngestionBudgetStore ledger = new InMemoryIngestionBudgetStore();
        IngestionBudgets nodeA = IngestionBudgets.local(ledger);
        IngestionBudgets nodeB = IngestionBudgets.local(ledger);
        Instant now = Instant.parse("2026-11-23T09:00:00Z");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> grants = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                IngestionBudgets node = t % 2 == 0 ? nodeA : nodeB;
                grants.add(pool.submit(() -> {
                    start.await();
                    int granted = 0;
                    for (int i = 0; i < 50; i++) {
                        if (node.reserveDailyUsd("kb:src", 0.01, 1.0, now).isPresent()) {
                            granted++;
                        }
                    }
                    return granted;
                }));
            }
            start.countDown();
            int granted = 0;
            for (Future<Integer> grant : grants) {
                granted += grant.get(30, TimeUnit.SECONDS);
            }
            assertEquals(100, granted, "a dollar a day is a hundred cents, however many nodes ask");
            assertEquals(1.0, nodeA.spentTodayUsd("kb:src", now), 1e-9);
            assertTrue(nodeB.dailyUsdSpent("kb:src", 1.0, now));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("spend is reported to the spend sinks as INGESTION, and only when there was spend")
    void spendIsReportedToTheSinks() {
        TenantQuotaService tenants = mock(TenantQuotaService.class);
        when(tenants.getDefaultTenantId()).thenReturn("default");
        List<SpendEvent> events = new ArrayList<>();
        ISpendSink sink = events::add;
        IngestionBudgets budgets = IngestionBudgets.local(new InMemoryIngestionBudgetStore());
        budgets.tenantQuotaService = tenants;
        budgets.spendSinks = new SpendSinks(List.of(sink));

        budgets.reportSpend("default", "rag:kb-1:src-1", 0.0, 10);
        budgets.reportSpend("default", "rag:kb-1:src-1", 0.25, 1_000);

        assertEquals(1, events.size());
        assertEquals(SpendEvent.Kind.INGESTION, events.get(0).kind());
        assertEquals("rag:kb-1:src-1", events.get(0).detail());
        assertEquals(0.25, events.get(0).usd(), 1e-12);
    }

    @Test
    @DisplayName("a run chain's counter outlives the longest wait for it to resume: a monthly stop's 31 days")
    void aRunChainOutlivesAMonthlyStop() {
        var expiries = new ArrayList<Instant>();
        var budgets = IngestionBudgets.local(new InMemoryIngestionBudgetStore() {
            @Override
            public boolean reserve(String budgetKey, long amount, long limit, Instant expiresAt) {
                expiries.add(expiresAt);
                return super.reserve(budgetKey, amount, limit, expiresAt);
            }
        });
        Instant firstOfMonth = Instant.parse("2026-12-01T00:00:00Z");

        budgets.reserveRunUsd("source", "chain", 0.5, 1.0, firstOfMonth);

        Instant resumes = Instant.parse("2027-01-01T00:00:00Z").plus(Duration.ofDays(7));
        assertTrue(expiries.get(0).isAfter(resumes), String.valueOf(expiries));
    }
}
