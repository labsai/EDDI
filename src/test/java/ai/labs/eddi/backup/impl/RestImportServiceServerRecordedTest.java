/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelKeyProof;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertNull;

class RestImportServiceServerRecordedTest {

    @Test
    @DisplayName("an archive cannot carry an application proof: an imported channel integration arrives without one")
    void importedKeyProofIsDropped() {
        var config = new ChannelIntegrationConfiguration();
        config.setKeyProof(new ChannelKeyProof("forged", Instant.EPOCH));

        RestImportService.dropServerRecordedFields(config);

        assertNull(config.getKeyProof());
    }
}
