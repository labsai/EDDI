/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.llm.mongo;

import ai.labs.eddi.configs.LenientConfigWrite;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A {@code streamTextField} the task cannot use is refused on an interactive
 * save, but does not stop an import, sync, upgrade or copy of an existing
 * config.
 */
@DisplayName("LlmStore — streamTextField validation")
class LlmStoreStreamTextFieldValidationTest {

    private LlmStore store;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() throws Exception {
        IResourceStorage<LlmConfiguration> storage = mock(IResourceStorage.class);
        IResourceStorageFactory factory = mock(IResourceStorageFactory.class);
        when(factory.<LlmConfiguration>create(anyString(), any(), any(Class.class))).thenReturn(storage);
        store = new LlmStore(factory, mock(IDocumentBuilder.class));
    }

    /** A {@code streamTextField} on a task that does not parse its reply. */
    private static LlmConfiguration inert() {
        var task = new LlmConfiguration.Task();
        task.setId("t1");
        task.setParameters(Map.of("convertToObject", "false"));
        task.setStreamTextField("answer");
        return new LlmConfiguration(List.of(task));
    }

    @Test
    @DisplayName("an interactive save refuses it and names the field")
    void interactiveSaveRefuses() {
        var error = assertThrows(IllegalArgumentException.class, () -> store.create(inert()));
        assertTrue(error.getMessage().contains("langchain.task[0].streamTextField"), error.getMessage());
        assertThrows(IllegalArgumentException.class, () -> store.update("aaaaaaaaaaaaaaaaaaaaaaaa", 1, inert()));
    }

    @Test
    @DisplayName("an import, sync, upgrade or copy (LenientConfigWrite) accepts it with a warning")
    void lenientWriteAccepts() {
        assertDoesNotThrow(() -> LenientConfigWrite.call(() -> store.create(inert())));
        // an update gets past the validation too: the mock storage then has nothing to
        // update
        assertThrows(IResourceStore.ResourceNotFoundException.class,
                () -> LenientConfigWrite.call(() -> store.update("aaaaaaaaaaaaaaaaaaaaaaaa", 1, inert())));
    }
}
