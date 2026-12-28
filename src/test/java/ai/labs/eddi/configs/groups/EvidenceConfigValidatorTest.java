/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.EvidenceConfig;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EvidenceConfigValidatorTest {

    private static AgentGroupConfiguration with(List<String> sharedWith, List<String> readFrom) {
        var config = new AgentGroupConfiguration();
        config.setEvidenceConfig(new EvidenceConfig(true, sharedWith, readFrom));
        return config;
    }

    @Test
    void absentAndExactIdsAreValid() {
        assertDoesNotThrow(() -> EvidenceConfigValidator.validate(new AgentGroupConfiguration()));
        assertDoesNotThrow(() -> EvidenceConfigValidator.validate(with(List.of("abc123", "a-b"), List.of("c"))));
        assertFalse(new EvidenceConfig().allowEvidenceTools());
    }

    @Test
    void wildcardsBlanksNullsDuplicatesAndTooManyAreRefused() {
        var tooMany = new ArrayList<String>();
        for (int i = 0; i <= EvidenceConfig.MAX_GROUPS; i++) {
            tooMany.add("g" + i);
        }
        for (List<String> bad : List.of(List.of("*"), List.of("team-*"), List.of(" "), Arrays.asList("a", null), List.of("a", "a"),
                List.of("group:abc"), tooMany)) {
            assertThrows(IllegalArgumentException.class, () -> EvidenceConfigValidator.validate(with(bad, List.of())), bad.toString());
            assertThrows(IllegalArgumentException.class, () -> EvidenceConfigValidator.validate(with(List.of(), bad)), bad.toString());
        }
    }
}
