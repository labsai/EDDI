/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.llm.mongo;

import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code onInvalidJson: "wrap"} without a usable {@code wrapField}, and bad
 * {@code fieldAliases}, are rejected when the LLM configuration is saved
 * (create and update) and never reach the storage.
 */
@DisplayName("LlmStore — wrap / fieldAliases validation")
class LlmStoreRescueValidationTest {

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

    private static LlmConfiguration config(String onInvalidJson, String wrapField, Map<String, String> aliases) {
        var task = new LlmConfiguration.Task();
        task.setId("t1");
        var v = new LlmConfiguration.ResponseValidation();
        v.setEnabled(true);
        v.setOnInvalidJson(onInvalidJson);
        v.setWrapField(wrapField);
        task.setResponseValidation(v);
        task.setFieldAliases(aliases);
        return new LlmConfiguration(List.of(task));
    }

    @Test
    @DisplayName("create rejects wrap without wrapField with a message that says what to set")
    void createRejectsWrapWithoutField() {
        var error = assertThrows(IllegalArgumentException.class, () -> store.create(config("wrap", null, null)));

        assertTrue(error.getMessage().startsWith("langchain.task[0].responseValidation.onInvalidJson is \"wrap\" but wrapField is not set"),
                error.getMessage());
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("update rejects a wrapField that is not a plain top-level name")
    void updateRejectsDottedWrapField() {
        var error = assertThrows(IllegalArgumentException.class, () -> store.update("id", 1, config("wrap", "answer.text", null)));

        assertTrue(error.getMessage().contains("wrapField \"answer.text\""), error.getMessage());
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("create rejects an alias that maps to a dotted name")
    void createRejectsBadAlias() {
        var error = assertThrows(IllegalArgumentException.class, () -> store.create(config("ignore", null, Map.of("a", "b.c"))));

        assertTrue(error.getMessage().startsWith("langchain.task[0].fieldAliases"), error.getMessage());
        verifyNoInteractions(storage);
    }

    private static LlmConfiguration recoveryConfig(String convertToObject, List<String> recoverFields, String onUnwrappable, String onInvalidJson) {
        var task = new LlmConfiguration.Task();
        task.setId("t1");
        // A provider, so the save-time LLM checks accept the task and only the rescue
        // options are under test.
        task.setType("openai");
        if (convertToObject != null) {
            task.setParameters(new HashMap<>(Map.of("convertToObject", convertToObject)));
        }
        var v = new LlmConfiguration.ResponseValidation();
        v.setEnabled(true);
        v.setOnInvalidJson(onInvalidJson);
        v.setWrapField("htmlResponseText");
        v.setRecoverFields(recoverFields);
        v.setOnUnwrappable(onUnwrappable);
        task.setResponseValidation(v);
        return new LlmConfiguration(List.of(task));
    }

    @Test
    @DisplayName("create rejects recoverFields on a task that does not convert to an object")
    void createRejectsRecoverFieldsWithoutConvertToObject() {
        var error = assertThrows(IllegalArgumentException.class,
                () -> store.create(recoveryConfig(null, List.of("htmlResponseText"), null, "ignore")));

        assertTrue(error.getMessage().startsWith("langchain.task[0].responseValidation.recoverFields needs the task parameter convertToObject"),
                error.getMessage());
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("update rejects onUnwrappable retry with convertToObject false, and with a policy other than wrap")
    void updateRejectsUnwrappableRetryWithoutWrap() {
        assertThrows(IllegalArgumentException.class, () -> store.update("id", 1, recoveryConfig("false", null, "retry", "wrap")));
        var error = assertThrows(IllegalArgumentException.class, () -> store.update("id", 1, recoveryConfig("true", null, "retry", "retry")));

        assertTrue(error.getMessage().contains("only applies with onInvalidJson \"wrap\""), error.getMessage());
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("a literal convertToObject that the runtime reads as false (\"yes\", empty, padded) is rejected, like \"false\"")
    void createRejectsConvertToObjectTheRuntimeReadsAsFalse() {
        for (String literal : List.of("yes", "", "  ", "1", "false", " true ")) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> store.create(recoveryConfig(literal, List.of("htmlResponseText"), null, "ignore")), "'" + literal + "'");
            assertTrue(error.getMessage().contains("convertToObject"), error.getMessage());
        }
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("convertToObject \"TRUE\" and a templated value are accepted at save time")
    void createAcceptsTrueAndTemplatedConvertToObject() throws Exception {
        for (String accepted : List.of("TRUE", "{context.json}", "{#if context.json}true{#else}false{/if}")) {
            try {
                store.create(recoveryConfig(accepted, List.of("htmlResponseText"), null, "ignore"));
            } catch (IllegalArgumentException e) {
                throw new AssertionError("'" + accepted + "' must pass the rescue validation: " + e.getMessage(), e);
            } catch (Exception other) {
                // the storage mock is not set up to finish the create; validation passed
            }
        }
    }
}
