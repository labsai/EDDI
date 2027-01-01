/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DocumentSplitConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.engine.documents.DocumentBounds;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DocumentSplitConfigValidator — the documentSplit block at save time")
class DocumentSplitConfigValidatorTest {

    private static final ObjectMapper STRICT = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);

    private static AgentGroupConfiguration group(String documentSplitJson) throws Exception {
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(new GroupMember("a", "A", 1, "analyst"), new GroupMember("b", "B", 2, null)));
        config.setDocumentSplit(documentSplitJson == null ? null : STRICT.readValue(documentSplitJson, DocumentSplitConfig.class));
        return config;
    }

    private static List<String> problems(String json) throws Exception {
        return DocumentSplitConfigValidator.problems(group(json), DocumentSplitConfigValidator.LIVE_KEYS, DocumentBounds.none());
    }

    @Test
    @DisplayName("no block, and an empty block, are valid")
    void absentAndEmpty_areValid() throws Exception {
        assertTrue(problems(null).isEmpty());
        assertTrue(problems("{}").isEmpty());
    }

    @Test
    @DisplayName("every live key of the D§14 group JSON is accepted")
    void everyLiveKey_isAccepted() throws Exception {
        String json = """
                {"enabled": true, "split": {"strategy": "AUTO", "pagesPerUnit": 10, "maxUnitTokens": 12000, "minUnitTokens": 500, "maxUnits": 40},
                 "perUnitInstruction": "Summarize '{unit.title}' (pages {unit.pages}) of {document.name} in at most 200 words.",
                 "assign": "ROUND_ROBIN", "maxUnitsPerMember": 6, "maxParallelUnits": 4, "waitForStructure": true}""";
        List<String> problems = problems(json);
        assertTrue(problems.isEmpty(), problems.toString());
        assertTrue(problems("{\"enabled\": true, \"assign\": \"ROLE:analyst\"}").isEmpty());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"{\"assign\": \"BID\"}", "{\"merge\": {\"strategy\": \"HIERARCHICAL\"}}",
            "{\"merge\": {\"maxInputTokens\": 60000}}"})
    @DisplayName("a key that is not available yet is refused, even at its default value")
    void notLiveKeys_areRefused(String json) throws Exception {
        List<String> problems = problems(json);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.getFirst().endsWith("is not available in this version"), problems.toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"{\"merge\": {\"strategy\": \"MODERATOR_SYNTHESIS\"}}", "{\"merge\": {\"strategy\": \"CONCATENATE\"}}",
            "{\"maxCostPerUnit\": 0.40}", "{\"onUnitFailure\": \"NOTE_GAP\"}", "{\"onUnitFailure\": \"FAIL\"}",
            "{\"retryOnOtherMember\": false}"})
    @DisplayName("WP 3.3's keys are available")
    void wp33Keys_areAccepted(String json) throws Exception {
        List<String> problems = problems(json);
        assertTrue(problems.isEmpty(), problems.toString());
    }

    @Test
    @DisplayName("maxCostPerUnit must be above zero, and onUnitFailure a known name")
    void wp33Values() throws Exception {
        assertTrue(String.join(";", problems("{\"maxCostPerUnit\": 0}")).contains("documentSplit.maxCostPerUnit must be above 0"));
        assertTrue(String.join(";", problems("{\"maxCostPerUnit\": -0.5}")).contains("documentSplit.maxCostPerUnit must not be negative"));
        assertTrue(String.join(";", problems("{\"onUnitFailure\": \"SKIP\"}")).contains("unknown value 'SKIP'"));
    }

    @Test
    @DisplayName("the full D§14 shape deserializes: an unknown key would fail at the strict boundary, a known one at the live check")
    void fullShape_deserializes() throws Exception {
        String json = """
                {"enabled": true, "split": {"strategy": "AUTO", "maxUnitTokens": 12000, "maxUnits": 40},
                 "perUnitInstruction": "x", "assign": "ROUND_ROBIN", "maxUnitsPerMember": 6, "maxParallelUnits": 4, "waitForStructure": true,
                 "merge": {"strategy": "MODERATOR_SYNTHESIS", "maxInputTokens": 60000},
                 "maxCostPerUnit": 0.40, "onUnitFailure": "NOTE_GAP", "retryOnOtherMember": true}""";
        // Only merge.maxInputTokens (HIERARCHICAL's) is still unavailable.
        assertEquals(1, problems(json).size(), problems(json).toString());
    }

    @Test
    @DisplayName("unknown enum names are refused")
    void unknownEnums_areRefused() throws Exception {
        assertTrue(String.join(";", problems("{\"split\": {\"strategy\": \"CHAPTERS\"}}")).contains("unknown value 'CHAPTERS'"));
        assertTrue(String.join(";", problems("{\"assign\": \"RANDOM\"}")).contains("is not available"));
        assertTrue(String.join(";", problems("{\"assign\": \"ROLE: \"}")).contains("must name a role"));
    }

    @Test
    @DisplayName("negative, zero and over-ceiling numbers are refused, naming the field")
    void numbers() throws Exception {
        assertTrue(String.join(";", problems("{\"maxUnitsPerMember\": -1}")).contains("documentSplit.maxUnitsPerMember must not be negative"));
        assertTrue(String.join(";", problems("{\"maxUnitsPerMember\": 0}")).contains("documentSplit.maxUnitsPerMember must be at least 1"));
        assertTrue(String.join(";", problems("{\"maxParallelUnits\": 0}")).contains("must be at least 1"));
        assertTrue(String.join(";", problems("{\"split\": {\"maxUnits\": 0}}")).contains("documentSplit.split.maxUnits must be at least 1"));
        assertTrue(String.join(";", problems("{\"maxUnitsPerMember\": 51}")).contains("above the most allowed (50)"));
        assertTrue(String.join(";", problems("{\"maxParallelUnits\": 101}")).contains("above the most allowed (100)"));
        assertTrue(problems("{\"split\": {\"minUnitTokens\": 0}}").isEmpty(), "minUnitTokens may be 0");
    }

    @Test
    @DisplayName("split.* is bounded by the operator bounds an agent's split is")
    void splitKeys_areBounded() throws Exception {
        var bounds = DocumentBounds.of(Map.of("split.maxUnitTokens", 8_000));
        List<String> problems = DocumentSplitConfigValidator.problems(group("{\"split\": {\"maxUnitTokens\": 9000}}"),
                DocumentSplitConfigValidator.LIVE_KEYS, bounds);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.getFirst().contains("above the operator bound of 8000"), problems.toString());
    }

    @Test
    @DisplayName("perUnitInstruction may use only its three placeholders")
    void instruction_placeholdersOnly() throws Exception {
        assertTrue(problems("{\"perUnitInstruction\": \"Read { unit.pages } of {document.name}: {unit.title}\"}").isEmpty());
        for (String bad : List.of("{#eval x}", "{inject:foo}", "{properties.x}", "{#if unit.title}x{/if}", "{config:a}")) {
            List<String> problems = problems("{\"perUnitInstruction\": \"Summarize " + bad + "\"}");
            assertEquals(1, problems.size(), bad + " → " + problems);
            assertTrue(problems.getFirst().contains("may use only {unit.title}, {unit.pages} and {document.name}"), problems.toString());
        }
        assertTrue(String.join(";", problems("{\"perUnitInstruction\": \"  \"}")).contains("must not be blank"));
        assertTrue(String.join(";", problems("{\"perUnitInstruction\": \"" + "x".repeat(4_001) + "\"}")).contains("characters long"));
    }

    @Test
    @DisplayName("an enabled split needs a member other than a HUMAN one, of the role when ROLE:<name>")
    void enabled_needsATaker() throws Exception {
        var humansOnly = group("{\"enabled\": true}");
        humansOnly.setMembers(List.of(new GroupMember("u1", "Ann", 1, null, MemberType.HUMAN)));
        assertTrue(String.join(";", DocumentSplitConfigValidator.problems(humansOnly, DocumentSplitConfigValidator.LIVE_KEYS, DocumentBounds.none()))
                .contains("no member other than HUMAN ones"));

        assertTrue(String.join(";", problems("{\"enabled\": true, \"assign\": \"ROLE:writer\"}")).contains("has the role 'writer'"));
        assertTrue(problems("{\"enabled\": false, \"assign\": \"ROLE:writer\"}").isEmpty(), "a disabled split is not checked for takers");
    }

    @Test
    @DisplayName("validate throws with every problem; no block never reads the bounds")
    void validate_throws() throws Exception {
        var e = assertThrows(IllegalArgumentException.class, () -> DocumentSplitConfigValidator.validate(group("{\"assign\": \"BID\"}")));
        assertTrue(e.getMessage().contains("documentSplit.assign is not available in this version"), e.getMessage());
        DocumentSplitConfigValidator.validate(group(null));
    }

    @Test
    @DisplayName("a group without the block serializes without it")
    void absentBlock_isNotSerialized() throws Exception {
        String json = new ObjectMapper().writeValueAsString(group(null));
        assertTrue(!json.contains("documentSplit"), json);
        String withEmpty = new ObjectMapper().writeValueAsString(group("{\"enabled\": true}"));
        assertTrue(withEmpty.contains("\"documentSplit\":{\"enabled\":true}"), withEmpty);
    }
}
