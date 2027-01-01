/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.attachments.DerivedCaps;
import ai.labs.eddi.engine.attachments.LibraryStoreSupport;
import ai.labs.eddi.engine.documents.job.DocumentJobLimits;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.LibraryRetention;
import ai.labs.eddi.engine.documents.spend.DocumentSpendLimits;
import ai.labs.eddi.modules.ingestion.extract.ImageLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
import ai.labs.eddi.utils.LogCaptureSupport;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The operator-property holder. Every package that adds a documents property
 * appends one block here asserting its default equals the design's table (§14).
 */
@DisplayName("DocumentSettings — operator defaults")
class DocumentSettingsDefaultsTest {

    @Test
    @DisplayName("no operator setting: no default, no bound")
    void none() {
        var settings = DocumentSettings.none();
        assertEquals(Optional.empty(), settings.defaultFor("split.maxUnitTokens"));
        assertTrue(settings.bounds().boundFor("split.maxUnitTokens").isEmpty());
    }

    @Test
    @DisplayName("defaults are keyed by designer path; blank values count as unset")
    void lookup() {
        var settings = DocumentSettings.of(Map.of("split.maxUnitTokens", " 8000 ", "large.onReady", "  "), DocumentBounds.none());
        assertEquals(Optional.of("8000"), settings.defaultFor("split.maxUnitTokens"));
        assertEquals(Optional.empty(), settings.defaultFor("large.onReady"));
        assertEquals("eddi.documents.defaults.", DocumentSettings.DEFAULTS_PREFIX);
    }

    // --- WP-0.1: later packages append one block per property below ---

    // --- WP-1.2 ---

    @Test
    @DisplayName("WP-1.2: the sharing counts are bounded by default, without any operator property")
    void sharingBoundsHaveBuiltInDefaults() {
        // Entries, not equality: BOUND_PROPERTIES is append-only, and later packages
        // add to it.
        assertTrue(DocumentBounds.BOUND_PROPERTIES.entrySet()
                .containsAll(Map.of("sharing.maxFilesPerShare", "eddi.documents.sharing.max-files-per-share", "sharing.maxSharesPerTurn",
                        "eddi.documents.sharing.max-shares-per-turn", "sharing.maxDepth", "eddi.documents.sharing.max-depth").entrySet()),
                DocumentBounds.BOUND_PROPERTIES.toString());
        var bounds = DocumentBounds.current();
        assertEquals(0, new BigDecimal("5").compareTo(bounds.boundFor("sharing.maxFilesPerShare").orElseThrow()));
        assertEquals(0, new BigDecimal("10").compareTo(bounds.boundFor("sharing.maxSharesPerTurn").orElseThrow()));
        assertEquals(0, new BigDecimal("3").compareTo(bounds.boundFor("sharing.maxDepth").orElseThrow()));
        assertTrue(bounds.boundFor("split.maxUnitTokens").isEmpty());
    }

    // --- WP-5a.3 ---

    @Test
    @DisplayName("WP-5a.3: library.maxCardsRecalled is bounded by eddi.documents.library.max-cards-recalled, built-in 5")
    void maxCardsRecalledBound() {
        assertEquals("eddi.documents.library.max-cards-recalled", DocumentBounds.BOUND_PROPERTIES.get("library.maxCardsRecalled"));
        assertEquals("5", DocumentBounds.BOUND_DEFAULTS.get("library.maxCardsRecalled"));
        assertEquals(0, new BigDecimal("5").compareTo(DocumentBounds.current().boundFor("library.maxCardsRecalled").orElseThrow()));
    }

    @Test
    @DisplayName("bridge.audio.default-model-name: a ${vars:…} reference is kept, another expression is expanded, whisper-1 without a value")
    void bridgeAudioDefaultModel() {
        assertEquals("whisper-1", new DocumentSettings().bridgeAudioDefaultModel());
        try {
            System.setProperty(DocumentSettings.BRIDGE_AUDIO_DEFAULT_MODEL, "${vars:transcription-model}");
            assertEquals("${vars:transcription-model}", new DocumentSettings().bridgeAudioDefaultModel());

            System.setProperty("test.transcription.model", "gpt-4o-transcribe");
            System.setProperty(DocumentSettings.BRIDGE_AUDIO_DEFAULT_MODEL, "${test.transcription.model}");
            assertEquals("gpt-4o-transcribe", new DocumentSettings().bridgeAudioDefaultModel());

            System.setProperty(DocumentSettings.BRIDGE_AUDIO_DEFAULT_MODEL, "${test.unset.model:whisper-2}");
            assertEquals("whisper-2", new DocumentSettings().bridgeAudioDefaultModel());
        } finally {
            System.clearProperty(DocumentSettings.BRIDGE_AUDIO_DEFAULT_MODEL);
            System.clearProperty("test.transcription.model");
        }
    }

    // --- WP-5a.4 ---

    @Test
    @DisplayName("WP-5a.4: library.retentionDays is bounded by eddi.documents.library.retention-days.max (730); unlimited off; grace 30")
    void libraryRetentionDefaults() {
        assertEquals("eddi.documents.library.retention-days.max", DocumentBounds.BOUND_PROPERTIES.get("library.retentionDays"));
        assertEquals("730", DocumentBounds.BOUND_DEFAULTS.get("library.retentionDays"));
        assertEquals(0, new BigDecimal("730").compareTo(DocumentBounds.current().boundFor("library.retentionDays").orElseThrow()));
        assertEquals("eddi.documents.library.retention.allow-unlimited", LibraryRetention.ALLOW_UNLIMITED_PROPERTY);
        assertFalse(new DocumentSettings().libraryUnlimitedRetentionAllowed());
        assertEquals("eddi.documents.library.removal-grace-days", LibraryRetention.REMOVAL_GRACE_DAYS_PROPERTY);
        assertEquals(30, new DocumentSettings().libraryRemovalGraceDays());
        assertEquals(LibraryRetention.RETENTION_DAYS_PROPERTY, "eddi.documents.library.retention-days");
    }

    // --- WP-2a.2 ---

    @Test
    @DisplayName("derived-blob caps: the design's defaults, from the deployment's configuration")
    void derivedCaps() {
        var expected = new DerivedCaps.Limits(200, 52_428_800L, 20, 52_428_800L, 209_715_200L);
        assertEquals(expected, DocumentSettings.none().derivedCaps());
        assertEquals(expected, new DocumentSettings().derivedCaps(), "no property set in the test configuration");
    }

    @Test
    @DisplayName("derived-blob caps: explicit settings keep the built-in caps, even with null bounds and an operator cap set")
    void derivedCaps_explicitSettingsIgnoreTheDeploymentsCaps() {
        System.setProperty("eddi.attachments.derived.max-per-source", "1");
        try {
            assertEquals(1, new DocumentSettings().derivedCaps().maxPerSource(), "the deployment's cap is read");
            assertEquals(DerivedCaps.Limits.defaults(), DocumentSettings.of(Map.of(), null).derivedCaps());
        } finally {
            System.clearProperty("eddi.attachments.derived.max-per-source");
        }
    }

    @Test
    @DisplayName("max-job-minutes: a value too large for a Duration reads as the ceiling, not an exception")
    void jobMinutesCeiling() {
        System.setProperty("eddi.documents.processing.max-job-minutes", String.valueOf(Long.MAX_VALUE));
        try {
            assertEquals(Duration.ofDays(365), DocumentSettings.of(Map.of(), null).jobRunLimits().maxJobDuration());
        } finally {
            System.clearProperty("eddi.documents.processing.max-job-minutes");
        }
    }
    @Test
    @DisplayName("WP-1.2: every built-in bound belongs to a bounded path")
    void everyBuiltInBoundHasAProperty() {
        assertTrue(DocumentBounds.BOUND_PROPERTIES.keySet().containsAll(DocumentBounds.BOUND_DEFAULTS.keySet()),
                DocumentBounds.BOUND_DEFAULTS.toString());
    }

    @Test
    @DisplayName("WP-1.2: every bound property is actually read")
    void everyBoundPropertyIsRead() {
        // zero is a valid bound, except for the render DPI, where it means the default
        // (200)
        // and so would not show that the property is read: it is set to 7 instead
        DocumentBounds.BOUND_PROPERTIES.values()
                .forEach(property -> System.setProperty(property, DocumentBounds.MAX_RENDER_DPI_PROPERTY.equals(property) ? "7" : "0"));
        try {
            var bounds = DocumentBounds.current();
            DocumentBounds.BOUND_PROPERTIES.forEach((path, property) -> assertEquals(0,
                    new BigDecimal(DocumentBounds.MAX_RENDER_DPI_PROPERTY.equals(property) ? "7" : "0")
                            .compareTo(bounds.boundFor(path).orElseThrow()),
                    path + " ignores its operator property"));
        } finally {
            DocumentBounds.BOUND_PROPERTIES.values().forEach(System::clearProperty);
        }
    }

    @Test
    @DisplayName("WP-1.2: an operator property replaces the built-in bound; a bad one falls back to it")
    void operatorPropertyReplacesTheBuiltInBound() {
        System.setProperty("eddi.documents.sharing.max-depth", "1");
        System.setProperty("eddi.documents.sharing.max-files-per-share", "lots");
        try {
            var bounds = DocumentBounds.current();
            assertEquals(0, BigDecimal.ONE.compareTo(bounds.boundFor("sharing.maxDepth").orElseThrow()));
            assertEquals(0, new BigDecimal("5").compareTo(bounds.boundFor("sharing.maxFilesPerShare").orElseThrow()));
        } finally {
            System.clearProperty("eddi.documents.sharing.max-depth");
            System.clearProperty("eddi.documents.sharing.max-files-per-share");
        }
    }

    @Test
    @DisplayName("a mistyped bound is reported once, not on every read; a new mistake is reported again")
    void aBadBoundWarnsOnce() {
        String property = "eddi.documents.sharing.max-shares-per-turn";
        System.setProperty(property, "a-few");
        try {
            var first = LogCaptureSupport.captureRecordsOf(DocumentBounds.class, () -> {
                DocumentBounds.current();
                DocumentBounds.current();
                DocumentBounds.current();
            });
            assertEquals(1, first.stream().filter(record -> record.message().contains(property)).count(), first.toString());

            System.setProperty(property, "several");
            var changed = LogCaptureSupport.captureRecordsOf(DocumentBounds.class, DocumentBounds::current);
            assertEquals(1, changed.stream().filter(record -> record.message().contains(property)).count(), changed.toString());
        } finally {
            System.clearProperty(property);
        }
    }

    // --- WP-4b.1 ---

    @Test
    @DisplayName("daily document spend: no ceiling by default, buckets kept 35 days")
    void spendLimits() {
        var expected = new DocumentSpendLimits(OptionalDouble.empty(), OptionalDouble.empty(), 35);
        assertEquals(expected, DocumentSettings.none().spendLimits());
        assertEquals(expected, new DocumentSettings().spendLimits(), "no ceiling set in the test configuration");
        assertEquals("eddi.documents.spend.max-per-user-per-day-usd", DocumentSpendLimits.MAX_PER_USER_PER_DAY);
        assertEquals("eddi.documents.spend.max-per-team-per-day-usd", DocumentSpendLimits.MAX_PER_TEAM_PER_DAY);
        assertEquals("eddi.documents.spend.retention-days", DocumentSpendLimits.RETENTION_DAYS);
    }

    @Test
    @DisplayName("daily document spend: explicit settings with null bounds ignore the deployment's properties")
    void explicitSettingsWithNullBoundsReturnBuiltInSpendLimits() {
        String property = DocumentSpendLimits.RETENTION_DAYS;
        String before = System.getProperty(property);
        System.setProperty(property, "7");
        try {
            var expected = new DocumentSpendLimits(OptionalDouble.empty(), OptionalDouble.empty(), 35);
            assertEquals(expected, DocumentSettings.of(Map.of(), null).spendLimits());
            assertEquals(7, new DocumentSettings().spendLimits().retentionDays(), "the CDI instance reads the deployment");
        } finally {
            if (before == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, before);
            }
        }
    }

    @Test
    @DisplayName("daily document spend: a malformed retention falls back to 35 days and leaves the ceilings alone; a malformed ceiling still throws")
    void aMalformedRetentionDoesNotTouchTheCeilings() {
        var config = new SmallRyeConfigBuilder().withDefaultValue(DocumentSpendLimits.RETENTION_DAYS, "35d")
                .withDefaultValue(DocumentSpendLimits.MAX_PER_USER_PER_DAY, "2.5").build();
        var limits = DocumentSettings.spendLimits(config);
        assertEquals(OptionalDouble.of(2.5), limits.maxPerUserPerDayUsd());
        assertEquals(35, limits.retentionDays());
        assertEquals(10, DocumentSettings.spendLimits(
                new SmallRyeConfigBuilder().withDefaultValue(DocumentSpendLimits.RETENTION_DAYS, "10").build()).retentionDays());

        var badCeiling = new SmallRyeConfigBuilder().withDefaultValue(DocumentSpendLimits.MAX_PER_USER_PER_DAY, "two dollars").build();
        assertThrows(RuntimeException.class, () -> DocumentSettings.spendLimits(badCeiling));
    }

    @Test
    @DisplayName("daily document spend: a negative ceiling means none, 0 is a ceiling, retention is at least one day")
    void spendLimitsNormalised() {
        var limits = new DocumentSpendLimits(OptionalDouble.of(-1.0), OptionalDouble.of(0.0), 0);
        assertTrue(limits.maxPerUserPerDayUsd().isEmpty());
        assertEquals(OptionalDouble.of(0.0), limits.maxPerTeamPerDayUsd());
        assertEquals(1, limits.retentionDays());
        assertTrue(new DocumentSpendLimits(OptionalDouble.of(Double.NaN), null, 35).maxPerUserPerDayUsd().isEmpty());
    }

    // --- WP-4.2 ---

    @Test
    @DisplayName("windowed reading: 50 pages per window, 90 seconds each, from the deployment's configuration")
    void windows() {
        assertEquals(50, DocumentSettings.none().windowPages());
        assertEquals(Duration.ofSeconds(90), DocumentSettings.none().windowDeadline());
        assertEquals(50, new DocumentSettings().windowPages(), "application.properties sets the default");
        assertEquals(Duration.ofSeconds(90), new DocumentSettings().windowDeadline());
    }

    @Test
    @DisplayName("windowed reading: a whole read may take 600 seconds, from the deployment's configuration")
    void readDeadline() {
        assertEquals(Duration.ofSeconds(600), DocumentSettings.none().readDeadline());
        assertEquals(PdfWindowReader.DEFAULT_READ_DEADLINE, DocumentSettings.none().readDeadline());
        var cdi = new DocumentSettings();
        assertEquals(Duration.ofSeconds(600), cdi.readDeadline(), "application.properties sets the default");
        try {
            System.setProperty("eddi.documents.structure.read-deadline-seconds", "7200");
            assertEquals(Duration.ofHours(2), cdi.readDeadline());
            System.setProperty("eddi.documents.structure.read-deadline-seconds", "0");
            assertEquals(PdfWindowReader.DEFAULT_READ_DEADLINE, cdi.readDeadline(), "below 1: the default");
        } finally {
            System.clearProperty("eddi.documents.structure.read-deadline-seconds");
        }
    }

    // --- WP-2b.2a ---

    @Test
    @DisplayName("WP-2b.2a: images.max-pixels is 40 MP unless the operator sets a positive number")
    void imagesMaxPixels() {
        assertEquals(40_000_000L, DocumentSettings.none().imagesMaxPixels());
        assertEquals(ImageLimits.DEFAULT_MAX_PIXELS, DocumentSettings.DEFAULT_IMAGES_MAX_PIXELS);
        var cdi = new DocumentSettings();
        assertEquals(40_000_000L, cdi.imagesMaxPixels());
        try {
            System.setProperty(DocumentSettings.IMAGES_MAX_PIXELS, "1000000");
            assertEquals(1_000_000L, cdi.imagesMaxPixels());
            // explicit settings never read the deployment, even with null bounds
            assertEquals(40_000_000L, DocumentSettings.of(Map.of(), null).imagesMaxPixels());
            assertEquals(40_000_000L, DocumentSettings.none().imagesMaxPixels());
            System.setProperty(DocumentSettings.IMAGES_MAX_PIXELS, "0");
            assertEquals(40_000_000L, cdi.imagesMaxPixels());
            System.setProperty(DocumentSettings.IMAGES_MAX_PIXELS, "lots");
            assertEquals(40_000_000L, cdi.imagesMaxPixels());
        } finally {
            System.clearProperty(DocumentSettings.IMAGES_MAX_PIXELS);
        }
    }

    // --- WP-5a.1 ---

    @Test
    @DisplayName("library store limits: the design's defaults, from the deployment's configuration")
    void libraryLimits() {
        var expected = new LibraryStoreSupport.Limits(50, 2_147_483_648L, 365, 1000);
        assertEquals(expected, DocumentSettings.none().libraryLimits());
        assertEquals(expected, new DocumentSettings().libraryLimits(), "no property set in the test configuration");
    }

    // --- WP-5a.2 ---

    @Test
    @DisplayName("library tools: self-asserted ids refused, all scopes offered, 3 changes and 5 opens per turn")
    void libraryTools() {
        for (DocumentSettings settings : List.of(DocumentSettings.none(), new DocumentSettings())) {
            assertFalse(settings.libraryAllowSelfAsserted());
            assertEquals(List.of("self", "global", "team"), settings.libraryAllowedScopes());
            assertEquals(3, settings.libraryMaxChangesPerTurn());
            assertEquals(5, settings.libraryMaxOpensPerTurn());
        }
    }

    @Test
    @DisplayName("library tools: the properties are read; a bad cap falls back to its default")
    void libraryToolsProperties() {
        System.setProperty(LibraryIdentity.ALLOW_SELF_ASSERTED, "TRUE");
        System.setProperty(DocumentSettings.LIBRARY_ALLOWED_SCOPES, " Self ,  ");
        System.setProperty(DocumentSettings.LIBRARY_MAX_CHANGES_PER_TURN, "1");
        System.setProperty(DocumentSettings.LIBRARY_MAX_OPENS_PER_TURN, "lots");
        try {
            var settings = new DocumentSettings();
            assertTrue(settings.libraryAllowSelfAsserted());
            assertEquals(List.of("self"), settings.libraryAllowedScopes());
            assertEquals(1, settings.libraryMaxChangesPerTurn());
            assertEquals(5, settings.libraryMaxOpensPerTurn());
            assertFalse(DocumentSettings.none().libraryAllowSelfAsserted(), "explicit settings keep the defaults");
        } finally {
            System.clearProperty(LibraryIdentity.ALLOW_SELF_ASSERTED);
            System.clearProperty(DocumentSettings.LIBRARY_ALLOWED_SCOPES);
            System.clearProperty(DocumentSettings.LIBRARY_MAX_CHANGES_PER_TURN);
            System.clearProperty(DocumentSettings.LIBRARY_MAX_OPENS_PER_TURN);
        }
    }

    // --- WP-4.4b ---

    @Test
    @DisplayName("searchDocument: 5 searches per turn and 64 MiB scanned per search unless the operator sets positive numbers")
    void search() {
        assertEquals("eddi.documents.tools.max-searches-per-turn", DocumentSettings.TOOLS_MAX_SEARCHES_PER_TURN);
        assertEquals("eddi.documents.search.max-scan-bytes", DocumentSettings.SEARCH_MAX_SCAN_BYTES);
        var cdi = new DocumentSettings();
        for (DocumentSettings settings : List.of(DocumentSettings.none(), cdi)) {
            assertEquals(5, settings.toolsMaxSearchesPerTurn());
            assertEquals(64L * 1024 * 1024, settings.searchMaxScanBytes());
        }
        try {
            System.setProperty(DocumentSettings.TOOLS_MAX_SEARCHES_PER_TURN, "2");
            System.setProperty(DocumentSettings.SEARCH_MAX_SCAN_BYTES, "1048576");
            assertEquals(2, cdi.toolsMaxSearchesPerTurn());
            assertEquals(1_048_576L, cdi.searchMaxScanBytes());
            assertEquals(5, DocumentSettings.none().toolsMaxSearchesPerTurn(), "explicit settings keep the defaults");
            System.setProperty(DocumentSettings.TOOLS_MAX_SEARCHES_PER_TURN, "0");
            System.setProperty(DocumentSettings.SEARCH_MAX_SCAN_BYTES, "lots");
            assertEquals(5, cdi.toolsMaxSearchesPerTurn());
            assertEquals(64L * 1024 * 1024, cdi.searchMaxScanBytes());
        } finally {
            System.clearProperty(DocumentSettings.TOOLS_MAX_SEARCHES_PER_TURN);
            System.clearProperty(DocumentSettings.SEARCH_MAX_SCAN_BYTES);
        }
    }

    // --- WP-4.3a ---

    @Test
    @DisplayName("document jobs: 2 / 1 / 2 running, 3 / 50 queued, 3 attempts, stale after 300 s")
    void jobLimits() {
        var expected = new DocumentJobLimits(2, 1, 2, 3, 50, 3, Duration.ofSeconds(300));
        assertEquals(expected, DocumentJobLimits.defaults());
        assertEquals(expected, DocumentSettings.none().jobLimits());
        assertEquals(expected, new DocumentSettings().jobLimits(), "no property set in the test configuration");
        assertEquals("eddi.documents.processing.max-concurrent", DocumentJobLimits.MAX_CONCURRENT);
        assertEquals("eddi.documents.processing.heartbeat-stale-seconds", DocumentJobLimits.HEARTBEAT_STALE_SECONDS);
    }

    @Test
    @DisplayName("document jobs: a limit below its minimum reads as the minimum; staleness is at least 30 s")
    void jobLimitsNormalised() {
        var limits = new DocumentJobLimits(0, -1, 0, 0, 0, 0, Duration.ofSeconds(1));
        assertEquals(new DocumentJobLimits(1, 1, 1, 1, 1, 1, Duration.ofSeconds(30)), limits);
        assertEquals(Duration.ofSeconds(300), new DocumentJobLimits(1, 1, 1, 1, 1, 1, null).heartbeatStale());
        // the sweeper scans only QUEUE_SCAN queued jobs, so the queue is capped there
        assertEquals(IDocumentJobStore.QUEUE_SCAN, new DocumentJobLimits(1, 1, 1, 1, 5_000_000, 1, null).maxQueued());
        System.setProperty(DocumentJobLimits.MAX_CONCURRENT, "4");
        try {
            assertEquals(4, new DocumentSettings().jobLimits().maxConcurrent());
        } finally {
            System.clearProperty(DocumentJobLimits.MAX_CONCURRENT);
        }
    }

    @Test
    void searchLimitsOfExplicitSettingsAreTheBuiltInDefaultsEvenWithoutBounds() {
        var explicit = DocumentSettings.of(Map.of(), null);

        assertEquals(DocumentSettings.DEFAULT_TOOLS_MAX_SEARCHES_PER_TURN, explicit.toolsMaxSearchesPerTurn());
        assertEquals(DocumentSettings.DEFAULT_SEARCH_MAX_SCAN_BYTES, explicit.searchMaxScanBytes());
    }

    @Test
    void summaryLimitsOfExplicitSettingsAreTheBuiltInDefaultsEvenWithoutBounds() {
        System.setProperty(DocumentSettings.SUMMARY_MAX_CALLS_PER_TURN, "10");
        System.setProperty(DocumentSettings.SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY, "11");
        System.setProperty(DocumentSettings.ESTIMATE_TOKENS_PER_PAGE, "12");
        try {
            var explicit = DocumentSettings.of(Map.of(), null);

            assertEquals(DocumentSettings.DEFAULT_SUMMARY_MAX_CALLS_PER_TURN, explicit.summaryMaxCallsPerTurn());
            assertEquals(DocumentSettings.DEFAULT_SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY, explicit.summaryMaxCallsPerDocumentPerDay());
            assertEquals(DocumentSettings.DEFAULT_ESTIMATE_TOKENS_PER_PAGE, explicit.estimateTokensPerPage());
        } finally {
            System.clearProperty(DocumentSettings.SUMMARY_MAX_CALLS_PER_TURN);
            System.clearProperty(DocumentSettings.SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY);
            System.clearProperty(DocumentSettings.ESTIMATE_TOKENS_PER_PAGE);
        }
    }
}
