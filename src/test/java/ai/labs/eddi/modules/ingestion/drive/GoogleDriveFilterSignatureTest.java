/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import ai.labs.eddi.configs.rag.model.IngestionSource.GoogleDriveSource;
import ai.labs.eddi.configs.rag.model.MediaModality;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class GoogleDriveFilterSignatureTest {

    @Test
    @DisplayName("a change of the media settings changes the filters a cursor was read under, so the source is listed in full")
    void mediaSettingsChangeTheSignature() {
        var drive = new GoogleDriveSource();
        Set<MediaModality> images = Set.of(MediaModality.IMAGE);

        String both = GoogleDriveSourceConnector.filterSignature(drive, images, "both");
        String caption = GoogleDriveSourceConnector.filterSignature(drive, images, "caption");

        assertNotEquals(both, caption);
        assertEquals(both, GoogleDriveSourceConnector.filterSignature(drive, images, "both"));
    }

    @Test
    @DisplayName("raising maxMediaBytes changes it, so an image the old limit skipped is listed again")
    void mediaLimitChangesTheSignature() {
        var drive = new GoogleDriveSource();
        Set<MediaModality> images = Set.of(MediaModality.IMAGE);

        assertNotEquals(GoogleDriveSourceConnector.filterSignature(drive, images, "both", 1_000),
                GoogleDriveSourceConnector.filterSignature(drive, images, "both", 2_000));
        assertEquals(GoogleDriveSourceConnector.filterSignature(drive),
                GoogleDriveSourceConnector.filterSignature(drive, Set.of(), "both", 2_000), "media off: no part of it");
    }

    @Test
    @DisplayName("with media off the signature is what it was before media existed, whatever the settings say")
    void mediaOffIgnoresTheSettings() {
        var drive = new GoogleDriveSource();

        assertEquals(GoogleDriveSourceConnector.filterSignature(drive),
                GoogleDriveSourceConnector.filterSignature(drive, Set.of(), "caption"));
    }
}
