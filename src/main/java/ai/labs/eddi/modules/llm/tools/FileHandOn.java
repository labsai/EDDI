/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.Data;

import java.util.function.BooleanSupplier;

/**
 * Whether an LLM task can hand a file to another agent this turn: whether its
 * tools include {@code converseWithAgent} with the {@code attachments}
 * argument. The dynamic-agent tools {@link #mark} it on the current step when
 * they are assembled; the tools that tell the model what it can do with a file
 * ({@code listAttachments}, {@code readDocumentUnit} on a figure) read it when
 * they are called, so they offer handing on only when it can be done. Assembled
 * in one order and called after, so the order of the tool providers does not
 * matter. Absent means no.
 */
public final class FileHandOn {

    /** Step-data key prefix; the task id follows ({@code default} without one). */
    public static final String KEY_PREFIX = "tools:filesHandOn:";

    private FileHandOn() {
    }

    private static String key(String taskId) {
        return KEY_PREFIX + (taskId != null ? taskId : "default");
    }

    /**
     * Records on the current step whether task {@code taskId} can hand files on.
     */
    public static void mark(IConversationMemory memory, String taskId, boolean available) {
        IWritableConversationStep step = memory != null ? memory.getCurrentStep() : null;
        if (step != null) {
            step.storeData(new Data<>(key(taskId), available));
        }
    }

    /** Reads, at each call, whether task {@code taskId} can hand files on. */
    public static BooleanSupplier of(IConversationMemory memory, String taskId) {
        return () -> {
            IWritableConversationStep step = memory != null ? memory.getCurrentStep() : null;
            if (step == null) {
                return false;
            }
            IData<Object> data = step.getData(key(taskId));
            return data != null && Boolean.TRUE.equals(data.getResult());
        };
    }
}
