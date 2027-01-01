/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.model;

import ai.labs.eddi.engine.documents.DocumentBounds;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A name no version accepts — a typo — on a key with values available in this
 * version is refused with those values, not with "not available in this
 * version", which would tell the operator to wait for an upgrade. Names the
 * design knows but this version has not shipped keep the "not available"
 * refusal.
 */
@DisplayName("DocumentsConfigValidator — an unknown name on a partly available key")
class DocumentsConfigValidatorUnknownValueTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PATH = "langchain.task[0].documents";

    private static String refusal(String json) throws Exception {
        DocumentsConfig config = MAPPER.readValue(json, DocumentsConfig.class);
        return assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator.validate(config, PATH)).getMessage();
    }

    @Test
    @DisplayName("structure: MAYBE names the values this version accepts")
    void typoNamesTheAcceptedValues() throws Exception {
        assertEquals(PATH + ".structure has unknown value 'MAYBE' (accepted in this version: AUTO_EXPAND, OFF, ON_DEMAND)",
                refusal("{\"structure\":\"MAYBE\"}"));
    }

    // Every library scope has shipped, so no production list key is partly
    // available; the two list cases supply their own live set, with team not yet in
    // it.
    private static String scopesRefusal(String json) throws Exception {
        DocumentsConfig config = MAPPER.readValue(json, DocumentsConfig.class);
        return assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator.validate(config, PATH,
                Set.of("library.scopes=self", "library.scopes=global"), DocumentBounds.none())).getMessage();
    }

    @Test
    @DisplayName("a list: the unknown element is named, and only the values available in this version are offered")
    void listOffersOnlyTheAvailableValues() throws Exception {
        assertEquals(PATH + ".library.scopes has unknown value 'world' (accepted in this version: global, self)",
                scopesRefusal("{\"library\":{\"scopes\":[\"self\",\"world\"]}}"));
    }

    @Test
    @DisplayName("a name the design knows but this version has not shipped is still 'not available'")
    void knownButUnshippedStaysNotAvailable() throws Exception {
        assertEquals(PATH + ".library.scopes is not available in this version",
                scopesRefusal("{\"library\":{\"scopes\":[\"self\",\"team\"]}}"));
        // With only ON_DEMAND live, AUTO_EXPAND is a design name: not available, not
        // unknown.
        DocumentsConfig config = MAPPER.readValue("{\"structure\":\"AUTO_EXPAND\"}", DocumentsConfig.class);
        var e = assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(config, PATH, Set.of("structure=ON_DEMAND"), DocumentBounds.none()));
        assertEquals(PATH + ".structure is not available in this version", e.getMessage());
    }

    @Test
    @DisplayName("a key with no value available in this version stays 'not available', whatever the value")
    void keyWithNoAvailableValueStaysNotAvailable() throws Exception {
        DocumentsConfig config = MAPPER.readValue("{\"structure\":\"MAYBE\"}", DocumentsConfig.class);
        var e = assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(config, PATH, Set.of(), DocumentBounds.none()));
        assertEquals(PATH + ".structure is not available in this version", e.getMessage());
    }

    @Test
    @DisplayName("a value that is not a text is shown as its JSON, not as an empty name")
    void nonTextualValueIsShownAsJson() throws Exception {
        assertEquals("{\"a\":1}", DocumentsConfigValidator.shown(MAPPER.readTree("{\"a\":1}")));
        assertEquals("[1,2]", DocumentsConfigValidator.shown(MAPPER.readTree("[1,2]")));
        assertEquals("ON_DEMAD", DocumentsConfigValidator.shown(MAPPER.readTree("\"ON_DEMAD\"")));
    }
}
