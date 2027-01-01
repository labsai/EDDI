/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LargeUploadSettings} — the switch for large uploads and its startup
 * guard (WP-4.5 step 6).
 */
class LargeUploadSettingsTest {

    private static final long MB = 1024L * 1024;

    private static LargeUploadSettings settings(long largeMax, long attachmentMax) {
        return new LargeUploadSettings(largeMax, List.of("application/pdf"), 1, 150, attachmentMax);
    }

    @Test
    void offByDefaultAndValid() {
        LargeUploadSettings off = LargeUploadSettings.off();
        assertFalse(off.enabled());
        assertDoesNotThrow(off::validate);
    }

    @Test
    void aLargeLimitAboveTheOrdinaryOneIsOn() {
        LargeUploadSettings on = settings(512 * MB, 20 * MB);
        assertTrue(on.enabled());
        assertDoesNotThrow(on::validate);
        assertEquals(Duration.ofSeconds(150), on.urlFetchTimeout());
    }

    @Test
    void startupFailsWhenTheLargeLimitIsNotAboveTheOrdinaryOne() {
        IllegalStateException equal = assertThrows(IllegalStateException.class, () -> settings(20 * MB, 20 * MB).validate());
        assertTrue(equal.getMessage().contains("eddi.attachments.large.max-size-bytes"), equal.getMessage());
        assertTrue(equal.getMessage().contains("eddi.attachments.max-size-bytes"), equal.getMessage());
        assertThrows(IllegalStateException.class, () -> settings(10 * MB, 20 * MB).validate());
    }

    @Test
    void startupFailsOnANegativeLimitOrAnUnusableSetting() {
        assertThrows(IllegalStateException.class, () -> settings(-1, 20 * MB).validate());
        assertThrows(IllegalStateException.class,
                () -> new LargeUploadSettings(512 * MB, List.of(" "), 1, 150, 20 * MB).validate());
        assertThrows(IllegalStateException.class,
                () -> new LargeUploadSettings(512 * MB, List.of("application/pdf"), 0, 150, 20 * MB).validate());
        assertThrows(IllegalStateException.class,
                () -> new LargeUploadSettings(512 * MB, List.of("application/pdf"), 1, 0, 20 * MB).validate());
    }

    @Test
    void theStartupObserverFailsOnABadConfiguration() {
        assertThrows(IllegalStateException.class, () -> settings(20 * MB, 20 * MB).onStart(null));
        assertDoesNotThrow(() -> settings(512 * MB, 20 * MB).onStart(null));
    }

    @Test
    void aLargeLimitAboveTheWorkDirectoryBudgetIsReported() {
        String conflict = settings(512 * MB, 20 * MB).workDirConflict(256 * MB);
        assertTrue(conflict != null && conflict.contains("eddi.attachments.large.work-dir-max-bytes"), conflict);
        assertEquals(null, settings(512 * MB, 20 * MB).workDirConflict(4096 * MB));

        // Reading reserves 64 MiB besides the copy.
        String noScratch = settings(512 * MB, 20 * MB).workDirConflict(575 * MB);
        assertTrue(noScratch != null && noScratch.contains("its reading fails"), noScratch);
        assertEquals(null, settings(512 * MB, 20 * MB).workDirConflict(576 * MB));
        assertEquals(null, LargeUploadSettings.off().workDirConflict(1));
    }

    @Test
    void offIgnoresTheOtherSettings() {
        assertDoesNotThrow(() -> new LargeUploadSettings(0, List.of(), 0, 0, 20 * MB).validate());
    }

    @Test
    void typesAreNormalizedWhateverTheDefaultLocale() {
        Locale before = Locale.getDefault();
        try {
            // In Turkish the lower case of I is a dotless i.
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            LargeUploadSettings settings = new LargeUploadSettings(512 * MB, List.of("APPLICATION/PDF"), 1, 150, 20 * MB);
            assertEquals(List.of("application/pdf"), settings.mimeTypes());
            assertTrue(settings.allowsMime("APPLICATION/PDF"));
        } finally {
            Locale.setDefault(before);
        }
    }

    @Test
    void typesAreNormalized() {
        LargeUploadSettings settings = new LargeUploadSettings(512 * MB, Arrays.asList(" Application/PDF ", null, "application/pdf"), 1,
                150, 20 * MB);
        assertEquals(List.of("application/pdf"), settings.mimeTypes());
        assertTrue(settings.allowsMime("application/pdf; charset=binary"));
        assertFalse(settings.allowsMime("image/png"));
        assertFalse(settings.allowsMime(null));
    }
}
