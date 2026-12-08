/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("StreamTextFieldValidator — save-time rules of streamTextField")
class StreamTextFieldValidatorTest {

    private static LlmConfiguration.Task task(String field) {
        var task = new LlmConfiguration.Task();
        task.setStreamTextField(field);
        return task;
    }

    @Test
    @DisplayName("absent is fine anywhere; a plain name with convertToObject is accepted")
    void accepted() {
        assertDoesNotThrow(() -> StreamTextFieldValidator.validate(task(null), "langchain.task[0]", false));
        assertDoesNotThrow(() -> StreamTextFieldValidator.validate(task("htmlResponseText"), "langchain.task[0]", true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "answer.text", "an swer", "items[0]", "1abc"})
    @DisplayName("not a plain top-level name: refused")
    void notPlain(String field) {
        var e = assertThrows(IllegalArgumentException.class, () -> StreamTextFieldValidator.validate(task(field), "langchain.task[0]", true));
        assertTrue(e.getMessage().startsWith("langchain.task[0].streamTextField"));
    }

    @Test
    @DisplayName("without convertToObject: refused")
    void needsJson() {
        var e = assertThrows(IllegalArgumentException.class, () -> StreamTextFieldValidator.validate(task("answer"), "langchain.task[0]", false));
        assertTrue(e.getMessage().contains("convertToObject"));
    }

    @Test
    @DisplayName("with answerMode tool: refused")
    void notWithReplyTool() {
        var task = task("answer");
        task.setAnswerMode("tool");
        var e = assertThrows(IllegalArgumentException.class, () -> StreamTextFieldValidator.validate(task, "langchain.task[0]", true));
        assertTrue(e.getMessage().contains("answerMode"));
    }
}
