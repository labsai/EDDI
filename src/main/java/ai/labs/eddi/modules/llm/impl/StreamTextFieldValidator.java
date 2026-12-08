/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.llm.model.LlmConfiguration.Task;
import ai.labs.eddi.modules.llm.tools.AnswerToolConfigValidator;

/**
 * Save-time validation of a task's {@code streamTextField}: a violation is an
 * {@link IllegalArgumentException}, which the store layer answers with a 400.
 */
public final class StreamTextFieldValidator {

    private StreamTextFieldValidator() {
    }

    /**
     * @param fieldPath
     *            where the task sits, for example {@code langchain.task[0]}
     * @param convertsToObject
     *            whether the task parses its reply as JSON
     *            ({@code convertToObject})
     */
    public static void validate(Task task, String fieldPath, boolean convertsToObject) {
        if (task == null || task.getStreamTextField() == null) {
            return;
        }
        String field = task.getStreamTextField();
        String where = fieldPath + ".streamTextField";
        if (!RescueOptions.isPlainName(field)) {
            throw new IllegalArgumentException(where + " \"" + field
                    + "\" must be a plain top-level property name (letters, digits, '_', '-', '$'; no dots or spaces)");
        }
        if (!convertsToObject) {
            throw new IllegalArgumentException(where + " needs the task parameter convertToObject: \"true\": it names a field of the JSON reply");
        }
        if (AnswerToolConfigValidator.isToolMode(task)) {
            throw new IllegalArgumentException(where + " cannot be combined with answerMode \"tool\": the answer arrives as the reply tool's "
                    + "arguments, not as streamed text");
        }
    }
}
