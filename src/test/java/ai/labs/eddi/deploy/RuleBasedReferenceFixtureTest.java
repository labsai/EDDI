/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.deploy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuleBasedReferenceFixtureTest {

    private static final Path VERSION = Path.of("docs", "agent-configs", "rule-based-reference", "aaa000000000000000000001", "1");

    /**
     * The sample keeps the typed key as a conversation property, so that it also
     * works without a vault. What it tells the user has to match that.
     */
    @Test
    @DisplayName("the sample wizard says where the typed API key is kept")
    void keyStepDescribesWhereTheKeyIsKept() throws IOException {
        String properties = Files.readString(VERSION.resolve("aaa000000000000000000003.property.json"), StandardCharsets.UTF_8);
        String key = properties.substring(properties.indexOf("\"name\" : \"apiKey\""));
        assertTrue(key.substring(0, key.indexOf("} ]")).contains("\"scope\" : \"conversation\""),
                "the scope changed: update the text of the key step with it");
        String output = Files.readString(VERSION.resolve("aaa000000000000000000005.output.json"), StandardCharsets.UTF_8);
        assertFalse(output.contains("auto-encrypted"));
        assertTrue(output.contains("stays in this conversation") && output.contains("delete this conversation"));
    }
}
