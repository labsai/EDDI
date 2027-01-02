/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import ai.labs.eddi.configs.rag.model.IngestionSource.SitemapSource;
import ai.labs.eddi.engine.pricing.ConfiguredPrices;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Save-time validation of a {@code sitemap} source and of the cost settings.
 */
class SitemapSourceAndCostValidationTest {

    private static IngestionSource sitemap(String... urls) {
        var block = new SitemapSource();
        block.setSitemapUrls(List.of(urls));
        var source = new IngestionSource();
        source.setName("docs");
        source.setType(IngestionSource.TYPE_SITEMAP);
        source.setSitemap(block);
        return source;
    }

    private static String refusal(IngestionSource source) {
        return assertThrows(IllegalArgumentException.class, source::validate).getMessage();
    }

    @Test
    void aSitemapSourceNeedsItsBlockAndOneSitemap() {
        assertDoesNotThrow(() -> sitemap("https://docs.example.com/sitemap.xml").validate());
        var noBlock = new IngestionSource();
        noBlock.setName("docs");
        noBlock.setType(IngestionSource.TYPE_SITEMAP);
        assertTrue(refusal(noBlock).contains("'sitemap' block"));
        assertTrue(refusal(sitemap()).contains("at least one sitemap"));
    }

    @Test
    void theSiteIsTheOriginOfTheFirstSitemap() {
        var web = sitemap("https://docs.example.com:8443/en/sitemap.xml?x=1", "https://docs.example.com/other.xml")
                .getSitemap().toWebSource();
        assertEquals("https://docs.example.com:8443/", web.getStartUrl());
        assertEquals(2, web.getSitemapUrls().size());
        assertEquals(2000, web.getMaxPages(), "maxUrls default");
    }

    @Test
    void sitemapsAreHeldToTheWebSourcesRules() {
        assertTrue(refusal(sitemap("ftp://docs.example.com/sitemap.xml")).contains("http"));
        refusal(sitemap("http://127.0.0.1/sitemap.xml"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 5001})
    void maxUrlsIsBounded(int maxUrls) {
        var source = sitemap("https://docs.example.com/sitemap.xml");
        source.getSitemap().setMaxUrls(maxUrls);
        assertTrue(refusal(source).contains("maxUrls"));
    }

    private static IngestionSource withCost(Double perMillion, Double monthly) {
        var source = sitemap("https://docs.example.com/sitemap.xml");
        var settings = new IngestionSource.IngestionSettings();
        settings.setCostPerMillionTokens(perMillion);
        settings.setMaxCostPerMonthUsd(monthly);
        source.setSettings(settings);
        return source;
    }

    @Test
    void aPriceAboveTheRangeIsRefusedAtSaveButAStoredSourceStillRuns() {
        assertDoesNotThrow(() -> withCost(1_000.0, null).validate());
        var tooHigh = withCost(1e12, null);
        assertTrue(refusal(tooHigh).contains("costPerMillionTokens of ingestion source 'docs' must be a number between 0 and 1000 "));
        assertDoesNotThrow(tooHigh::validateStored);

        var media = withCost(null, null);
        media.getSettings().setMediaCostPerItemUsd(1e12);
        assertTrue(refusal(media).contains("mediaCostPerItemUsd"));
        assertDoesNotThrow(media::validateStored);
        assertEquals(10.0, media.settings().mediaCostPerItemUsdOrDefault(), "a stored one is charged at the maximum, not as written");
        try {
            ConfiguredPrices.setMaximums(ConfiguredPrices.DEFAULT_MAX_PER_1M_TOKENS, 0.001);
            assertEquals(0.001, withCost(null, null).settings().mediaCostPerItemUsdOrDefault(), "the default keeps to a lower maximum as well");
        } finally {
            ConfiguredPrices.setMaximums(ConfiguredPrices.DEFAULT_MAX_PER_1M_TOKENS, ConfiguredPrices.DEFAULT_MAX_PER_UNIT);
        }
    }

    @Test
    void costSettingsMustBeFiniteAndNotNegative() {
        assertDoesNotThrow(() -> withCost(0.02, 0.0).validate(), "a zero ceiling is a valid, if strict, choice");
        assertTrue(refusal(withCost(-1.0, null)).contains("costPerMillionTokens"));
        assertTrue(refusal(withCost(Double.NaN, null)).contains("costPerMillionTokens"));
        assertTrue(refusal(withCost(null, -0.01)).contains("maxCostPerMonthUsd"));
        assertTrue(refusal(withCost(null, Double.POSITIVE_INFINITY)).contains("maxCostPerMonthUsd"));
    }
}
