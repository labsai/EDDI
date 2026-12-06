/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.llm.mongo;

import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.ToolContextConfig;
import ai.labs.eddi.modules.llm.model.ToolContextConfigValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code toolContext}: an old configuration without it loads unchanged; the
 * documented shape loads whole; nonsense is refused at save time with its field
 * path, extremes are clamped at run time.
 */
@DisplayName("LlmStore — toolContext configuration")
class LlmStoreToolContextValidationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String DOCUMENTED = """
            {"tasks":[{"id":"t1","type":"openai","actions":["a"],"toolContext":{
              "enabled": true, "maxTurns": 6, "maxTokens": 1500,
              "exclude": ["discover_tools"], "argumentsOnly": [],
              "pin": ["http.post:*", "http.put:*", "http.patch:*", "http.delete:*"], "maxPinned": 20,
              "includeFailed": true,
              "result": {"maxChars": 600, "maxArrayItems": 20, "maxStringChars": 80, "maxDepth": 4,
                         "itemFields": ["id", "_id", "*Id", "name", "title", "*Count", "total*"],
                         "dropFields": ["*Url*", "image*", "description"]}}}]}
            """;

    private LlmStore store;
    private IResourceStorage<LlmConfiguration> storage;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        storage = mock(IResourceStorage.class);
        IResourceStorageFactory factory = mock(IResourceStorageFactory.class);
        when(factory.<LlmConfiguration>create(anyString(), any(), any(Class.class))).thenReturn(storage);
        store = new LlmStore(factory, mock(IDocumentBuilder.class));
    }

    private static LlmConfiguration with(ToolContextConfig config) {
        var task = new LlmConfiguration.Task();
        task.setId("t1");
        // A provider type, so only the toolContext check can refuse
        // (LlmConfigSaveValidator).
        task.setType("openai");
        task.setToolContext(config);
        return new LlmConfiguration(List.of(task));
    }

    @Test
    @DisplayName("an old configuration without toolContext loads unchanged, and a round trip keeps the feature off")
    void oldConfigUnchanged() throws Exception {
        var config = MAPPER.readValue("{\"tasks\":[{\"id\":\"t1\",\"type\":\"openai\",\"actions\":[\"a\"]}]}", LlmConfiguration.class);
        assertNull(config.tasks().getFirst().getToolContext());
        assertFalse(ToolContextConfig.isOn(config.tasks().getFirst().getToolContext()));
        var again = MAPPER.readValue(MAPPER.writeValueAsString(config), LlmConfiguration.class);
        assertNull(again.tasks().getFirst().getToolContext(), "a round trip does not switch it on");
        assertDoesNotThrow(() -> store.create(config));
    }

    @Test
    @DisplayName("the documented shape loads whole and validates")
    void documentedShape() throws Exception {
        var config = MAPPER.readValue(DOCUMENTED, LlmConfiguration.class);
        var tc = config.tasks().getFirst().getToolContext();
        assertTrue(ToolContextConfig.isOn(tc));
        assertEquals(6, tc.resolvedMaxTurns());
        assertEquals(List.of("discover_tools"), tc.resolvedExclude());
        assertEquals(4, tc.resolvedPin().size());
        assertEquals(List.of("*Url*", "image*", "description"), tc.resolvedResult().resolvedDropFields());
        assertDoesNotThrow(() -> ToolContextConfigValidator.validate(tc, "langchain.task[0].toolContext"));
    }

    @Test
    @DisplayName("an empty object is on, with every default")
    void emptyObjectDefaults() {
        var tc = new ToolContextConfig();
        assertTrue(ToolContextConfig.isOn(tc));
        assertEquals(ToolContextConfig.DEFAULT_MAX_TURNS, tc.resolvedMaxTurns());
        assertEquals(ToolContextConfig.DEFAULT_MAX_TOKENS, tc.resolvedMaxTokens());
        assertEquals(ToolContextConfig.DEFAULT_PIN, tc.resolvedPin());
        assertTrue(tc.resolvedIncludeFailed());
        assertEquals(600, tc.resolvedResult().resolvedMaxChars());
    }

    @Test
    @DisplayName("values above a maximum save and are clamped at run time")
    void extremesAreClamped() {
        var tc = new ToolContextConfig();
        tc.setMaxTurns(10_000);
        tc.setMaxTokens(10_000_000);
        tc.setMaxPinned(10_000);
        var result = new ToolContextConfig.ResultDigest();
        result.setMaxChars(1_000_000);
        result.setMaxDepth(500);
        tc.setResult(result);
        assertDoesNotThrow(() -> store.create(with(tc)));
        assertEquals(ToolContextConfig.MAX_MAX_TURNS, tc.resolvedMaxTurns());
        assertEquals(ToolContextConfig.MAX_MAX_TOKENS, tc.resolvedMaxTokens());
        assertEquals(ToolContextConfig.MAX_MAX_PINNED, tc.resolvedMaxPinned());
        assertEquals(ToolContextConfig.ResultDigest.MAX_MAX_CHARS, tc.resolvedResult().resolvedMaxChars());
        assertEquals(ToolContextConfig.ResultDigest.MAX_MAX_DEPTH, tc.resolvedResult().resolvedMaxDepth());
    }

    @Test
    @DisplayName("nonsense is refused at save time, with its field path, and never stored")
    void nonsenseRefused() {
        var tc = new ToolContextConfig();
        tc.setMaxTurns(0);
        var e = assertThrows(IllegalArgumentException.class, () -> store.create(with(tc)));
        assertTrue(e.getMessage().startsWith("langchain.task[0].toolContext.maxTurns is 0"), e.getMessage());

        var badPin = new ToolContextConfig();
        badPin.setPin(List.of("htp.post:*"));
        e = assertThrows(IllegalArgumentException.class, () -> store.update("5f1c0f3a9d8e4b2a7c6d1e0f", 1, with(badPin)));
        assertTrue(e.getMessage().startsWith("langchain.task[0].toolContext.pin: unknown tool source prefix"), e.getMessage());

        var badField = new ToolContextConfig();
        var result = new ToolContextConfig.ResultDigest();
        result.setItemFields(List.of("id", "bad field"));
        badField.setResult(result);
        e = assertThrows(IllegalArgumentException.class, () -> store.create(with(badField)));
        assertTrue(e.getMessage().startsWith("langchain.task[0].toolContext.result.itemFields has an invalid field pattern 'bad field'"),
                e.getMessage());

        var smallTokens = new ToolContextConfig();
        smallTokens.setMaxTokens(10);
        assertThrows(IllegalArgumentException.class, () -> store.create(with(smallTokens)));
        verifyNoInteractions(storage);
    }
}
