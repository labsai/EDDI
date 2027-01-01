/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WatchSettingsTest {

    private static WatchSettings.Source source(String id, String url) {
        return new WatchSettings.Source(id, null, url, null, null);
    }

    private static List<String> errorsFor(String url) {
        return new WatchSettings(null, List.of(source("a", url)), null, null, null, null, null, null).validate();
    }

    @Test
    void defaultsApply() throws Exception {
        var settings = new ObjectMapper().readValue("""
                {"sources":[{"id":"a","url":"https://example.org/rss"}]}
                """, WatchSettings.class);

        assertTrue(settings.validate().isEmpty());
        assertEquals(900, settings.effectivePollSeconds());
        assertEquals(20, settings.maxItems());
        assertEquals(50, settings.maxItemsPerPoll());
        assertEquals(100, settings.maxDeliveriesPerDay());
        assertNull(settings.dailyCostBudgetUsd());
        assertFalse(settings.deliversChanges());
        assertFalse(settings.latestOnFirstRun());
        assertFalse(settings.perItem());
        assertEquals("a", settings.sources().get(0).effectiveLabel());
    }

    @Test
    void attemptAndWaitingLimitsHaveDefaultsAndBounds() {
        var source = List.of(source("a", "https://example.org/rss"));
        var defaults = new WatchSettings(null, source, null, null, null, null, new WatchSettings.Limits(1, 1, null), null);
        assertEquals(5, defaults.maxAttempts());
        assertEquals(1000, defaults.maxWaitingItems());

        for (var allowed : List.of(new WatchSettings.Limits(null, null, null, 1, 50),
                new WatchSettings.Limits(null, null, null, 20, 5000))) {
            var settings = new WatchSettings(null, source, null, null, null, null, allowed, null);
            assertTrue(settings.validate().isEmpty(), () -> String.join(" ", settings.validate()));
        }
        for (var refused : List.of(new WatchSettings.Limits(null, null, null, 0, 49),
                new WatchSettings.Limits(null, null, null, 21, 5001))) {
            String errors = String.join(" ", new WatchSettings(null, source, null, null, null, null, refused, null).validate());
            assertTrue(errors.contains("maxAttempts") && errors.contains("maxWaitingItems"), errors);
        }
    }

    @Test
    void acceptsFixedTimesAndRefusesUnusableOnes() {
        var source = List.of(source("a", "https://example.org/rss"));
        var daily = new WatchSettings(null, source, null, null, null, null, null, null, "0 7 * * *", "Europe/Vienna");
        assertTrue(daily.validate().isEmpty(), () -> String.join(" ", daily.validate()));
        assertTrue(new WatchSettings(null, source, null, null, null, null, null, null, "*/5 * * * *", null).validate().isEmpty());

        record Case(Integer pollSeconds, String cron, String timeZone, String expected) {
        }
        for (var c : List.of(new Case(600, "0 7 * * *", null, "not both"), new Case(null, null, "UTC", "only together with watch.cron"),
                new Case(null, "0 7 * * *", "Mars/Base", "IANA"), new Case(null, "*/4 * * * *", null, "at least 300 s apart"),
                new Case(null, "0 0 30 2 *", null, "watch.cron"), new Case(null, "0 7 * *", null, "watch.cron"),
                new Case(null, " ", null, "watch.cron"))) {
            String errors = String.join(" ",
                    new WatchSettings(c.pollSeconds(), source, null, null, null, null, null, null, c.cron(), c.timeZone()).validate());
            assertTrue(errors.contains(c.expected()), c + " -> " + errors);
        }
    }

    @Test
    void theBackOffOfACronGrowsFromAtMostAQuarterHour() {
        var source = List.of(source("a", "https://example.org/rss"));
        assertEquals(900, new WatchSettings(null, source, null, null, null, null, null, null, "0 7 * * *", null).backoffBaseSeconds());
        assertEquals(300, new WatchSettings(null, source, null, null, null, null, null, null, "*/5 * * * *", null).backoffBaseSeconds());
        assertEquals(3600, new WatchSettings(3600, source, null, null, null, null, null, null).backoffBaseSeconds());
    }

    @Test
    void roundTripsThroughJsonWithoutDerivedProperties() throws Exception {
        var mapper = new ObjectMapper();
        var settings = new WatchSettings(600, List.of(source("a", "https://example.org/rss")), null, List.of("NEW"), "LATEST",
                new WatchSettings.DeliveryOptions("PER_ITEM", 5), new WatchSettings.Limits(10, 20, 1.5), "{event.id}");

        String json = mapper.writeValueAsString(settings);

        assertEquals(settings, mapper.readValue(json, WatchSettings.class));
        assertFalse(json.contains("effective"), json);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://example.org/rss", "not a url", "https://user:pw@example.org/rss",
            "https://example.org/rss?token=abc", "https://example.org/rss?x=1&API_KEY=abc", "http://localhost/rss",
            "http://127.0.0.1/rss", "http://10.0.0.5/rss", "http://192.168.1.1/rss", "http://169.254.169.254/latest", "http://[::1]/rss",
            "http://[fd00::1]/rss", "https://host.internal/rss", "https://${vault:x}@example.org/"})
    void refusesAddresses(String url) {
        assertFalse(errorsFor(url).isEmpty(), url);
    }

    @Test
    void acceptsAPublicAddressWithOrdinaryParameters() {
        assertTrue(errorsFor("https://example.org/rss?section=politics").isEmpty());
    }

    @Test
    void refusesOutOfBounds() {
        var tooMany = IntStream.range(0, 51).mapToObj(i -> source("s" + i, "https://example.org/" + i)).toList();
        assertFalse(new WatchSettings(null, tooMany, null, null, null, null, null, null).validate().isEmpty());
        assertFalse(new WatchSettings(null, List.of(), null, null, null, null, null, null).validate().isEmpty());

        var bad = new WatchSettings(299,
                List.of(source("A_b", "https://example.org/x"), source("a", "https://example.org/a"), source("a", "https://example.org/b")),
                new WatchSettings.Filter(List.of(" "), null, 0), List.of("CHANGED"), "ALL",
                new WatchSettings.DeliveryOptions("BATCH", 51), new WatchSettings.Limits(0, 1001, -1.0), "x".repeat(4001));

        String errors = String.join("\n", bad.validate());

        for (String field : List.of("pollSeconds", "needs an id", "used twice", "includeAny", "maxAgeHours", "watch.events", "firstRun",
                "delivery.mode", "delivery.maxItems", "maxItemsPerPoll", "maxDeliveriesPerDay", "dailyCostBudgetUsd", "inputTemplate")) {
            assertTrue(errors.contains(field), field + " missing in " + errors);
        }
    }

    @Test
    void aPercentEncodedCredentialNameIsRefusedToo() {
        assertFalse(errorsFor("https://example.org/feed?api%5Fkey=secret").isEmpty());
        assertFalse(errorsFor("https://example.org/feed?%74oken=secret").isEmpty());
        // A malformed escape is a validation message, not an exception.
        assertFalse(errorsFor("https://example.org/feed?a%zz=1").isEmpty());
    }
}
