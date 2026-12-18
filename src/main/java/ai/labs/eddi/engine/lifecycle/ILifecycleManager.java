/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.lifecycle;

import ai.labs.eddi.engine.lifecycle.exceptions.ConversationPauseException;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationStopException;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionRequest;
import ai.labs.eddi.engine.lifecycle.model.ReviewerEditRequest;
import ai.labs.eddi.engine.memory.IConversationMemory;

import java.util.List;

/**
 * @author ginccc
 */
public interface ILifecycleManager {
    /**
     * The key of a {@code taskErrors} entry naming the workflow of the failed task.
     */
    String KEY_FAILED_WORKFLOW_ID = "workflowId";
    /**
     * The key of a {@code taskErrors} entry giving the failed task's absolute
     * index.
     */
    String KEY_FAILED_TASK_INDEX = "taskIndex";

    void executeLifecycle(final IConversationMemory conversationMemory, List<String> lifecycleTaskTypes)
            throws LifecycleException, ConversationStopException, ConversationPauseException;

    /**
     * Execute the lifecycle workflow with an optional event sink for SSE streaming.
     * The sink receives task_start/task_complete events for each lifecycle task.
     */
    default void executeLifecycle(final IConversationMemory conversationMemory, List<String> lifecycleTaskTypes, ConversationEventSink eventSink)
            throws LifecycleException, ConversationStopException, ConversationPauseException {
        // Default: set sink on memory and delegate to standard method
        if (eventSink != null) {
            conversationMemory.setEventSink(eventSink);
        }
        executeLifecycle(conversationMemory, lifecycleTaskTypes);
    }

    void executeLifecycleFromIndex(IConversationMemory conversationMemory, int startFromAbsoluteIndex)
            throws LifecycleException, ConversationStopException, ConversationPauseException;

    /**
     * Reruns a failed turn: from the task at {@code failedTaskIndex} (an absolute
     * index, as the step's {@code taskErrors} record it) if it is still of
     * {@code failedTaskType}; the tasks before it do not run again. If the task
     * there is of another type, the first task matching {@code lifecycleTaskTypes}
     * is the start, as for any rerun.
     */
    void rerunFromFailedTask(IConversationMemory conversationMemory, int failedTaskIndex, String failedTaskType,
                             List<String> lifecycleTaskTypes)
            throws LifecycleException, ConversationStopException, ConversationPauseException;

    void addLifecycleTask(ILifecycleTask lifecycleTask);

    /**
     * Has the task at {@code absoluteIndex} revise its earlier answer after a human
     * rejected it with a note ({@code hitlConfig.onRejection: REVISE}).
     *
     * @return whether a revision was stored; the default (a manager that cannot
     *         revise) is {@code false}, which the caller treats as "apply the
     *         rejection as before"
     * @since 6.6.0
     */
    default boolean reviseAnswerAt(IConversationMemory conversationMemory, int absoluteIndex, HitlRevisionRequest request)
            throws LifecycleException, ConversationPauseException {
        return false;
    }

    /**
     * Has the task at {@code absoluteIndex} replace the answer it gave before a
     * RULE pause with an approver's edit ({@code hitlConfig.review
     * .allowAnswerEdits}). Only that task's answer slot changes; nothing runs
     * again.
     *
     * @return what happened; the default (a manager that cannot edit) refuses with
     *         {@code CONFIG_DRIFT}
     * @since 6.7.0
     */
    default ReviewerEditRequest.Outcome replaceAnswerAt(IConversationMemory conversationMemory, int absoluteIndex, ReviewerEditRequest request)
            throws LifecycleException {
        return ReviewerEditRequest.Outcome.refused("CONFIG_DRIFT", null);
    }
}
