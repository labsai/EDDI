/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.model.SecretReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("ImportVaultReferences")
class ImportVaultReferencesTest {

    private static final String CONFIG = "{\"tasks\":[{\"parameters\":{\"apiKey\":\"${vault:openai-key}\","
            + "\"baseUrl\":\"https://x.example/v1?k=${vault:acme/other}\",\"again\":\"${vault:openai-key}\"}}]}";

    @Test
    @DisplayName("every vault reference this instance lacks is named once, wherever it sits (I2)")
    void namesMissingReferences() {
        List<String> problems = ImportVaultReferences.missing(CONFIG, reference -> false);
        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("${vault:openai-key}"), problems.get(0));
        assertTrue(problems.get(1).contains("${vault:acme/other}"), problems.get(1));
    }

    @Test
    @DisplayName("a reference the instance has is not reported; no reference, no warning")
    void presentIsSilent() {
        assertTrue(ImportVaultReferences.missing(CONFIG, reference -> true).isEmpty());
        assertTrue(ImportVaultReferences.missing("{\"a\":\"plain\"}", reference -> false).isEmpty());
        assertTrue(ImportVaultReferences.missing(null, reference -> false).isEmpty());
    }

    @Test
    @DisplayName("only 'not found' counts as missing: a provider failure never produces a false warning")
    void providerFailureIsNotMissing() throws Exception {
        var provider = mock(ISecretProvider.class);
        when(provider.getMetadata(any())).thenThrow(new ISecretProvider.SecretNotFoundException("no"));
        assertFalse(ImportVaultReferences.existsIn(provider).test(new SecretReference("default", "k")));

        var broken = mock(ISecretProvider.class);
        when(broken.getMetadata(any())).thenThrow(new ISecretProvider.SecretProviderException("db down"));
        assertTrue(ImportVaultReferences.existsIn(broken).test(new SecretReference("default", "k")));
    }

    @Test
    @DisplayName("the export placeholder is left to ImportRedactedPlaceholders, not repeated as a missing secret")
    void placeholderIsNotAMissingSecret() {
        assertTrue(ImportVaultReferences.missing("{\"apiKey\":\"${vault:REDACTED}\"}", reference -> false).isEmpty());
    }

    @Test
    @DisplayName("ImportRedactedPlaceholders names every path carrying the placeholder, bounded, and is silent without one")
    void placeholderFindingNamesPaths() {
        assertTrue(ImportRedactedPlaceholders.find("X", "{\"a\":\"${vault:real}\"}").isEmpty());
        assertTrue(ImportRedactedPlaceholders.find("X", null).isEmpty());

        List<String> one = ImportRedactedPlaceholders.find("RagConfiguration", "{\"q\":{\"valuePath\":\"x.${vault:REDACTED}\"}}");
        assertEquals(1, one.size());
        assertTrue(one.get(0).startsWith("imported RagConfiguration: ${vault:REDACTED} at $.q.valuePath "), one.get(0));

        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i < ImportRedactedPlaceholders.MAX_PATHS + 2; i++) {
            many.append(i == 0 ? "" : ",").append("\"${vault:REDACTED}\"");
        }
        String finding = ImportRedactedPlaceholders.find("X", many.append("]").toString()).get(0);
        assertTrue(finding.contains("$[9] and 2 more"), finding);
        assertFalse(finding.contains("$[10]"), finding);
    }

    @Test
    @DisplayName("a path the import overwrites anyway (a schedule's server-assigned id) is not reported")
    void ignoredPathIsNotReported() throws Exception {
        var schedule = new LinkedHashMap<String, Object>();
        schedule.put("id", "${vault:REDACTED}");
        assertTrue(ImportRedactedPlaceholders.findIn(schedule, Set.of("$.id")).isEmpty());

        schedule.put("message", "${vault:REDACTED}");
        List<String> found = ImportRedactedPlaceholders.findIn(schedule, Set.of("$.id"));
        assertEquals(1, found.size());
        assertTrue(found.get(0).contains(" at $.message is "), found.get(0));
    }

    @Test
    @DisplayName("the same placeholder at the same path in two documents gives two distinct findings")
    void findingsOfTwoDocumentsDiffer() {
        List<String> raw = ImportRedactedPlaceholders.find("ApiCallsConfiguration", "{\"p\":\"${vault:REDACTED}\"}");
        List<String> a = ImportRedactedPlaceholders.labelled(raw, "weather");
        List<String> b = ImportRedactedPlaceholders.labelled(raw, "billing");
        assertEquals(1, a.size());
        assertFalse(a.get(0).equals(b.get(0)), a.get(0));
        assertTrue(a.get(0).endsWith("(weather)"), a.get(0));
        assertEquals(raw, ImportRedactedPlaceholders.labelled(raw, null));
    }
}
