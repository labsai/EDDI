/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.memory.model.Attachment;

import java.util.List;
import java.util.concurrent.Callable;

/**
 * How {@link DelegateToGroupTool} starts a group discussion: the narrow slice
 * of {@code GroupConversationService} the tool needs, so the tool holds no
 * service and tests need none.
 *
 * @since 6.7.0
 */
public interface GroupDiscussionLauncher {

    /**
     * Prepares one synchronous discussion run, to be called on a worker thread.
     * Called on the tool's own thread, so an implementation captures there whatever
     * the run must carry (the caller's identity, the turn's origin taint) and binds
     * it inside the returned work.
     *
     * @param sourceConversationId
     *            the conversation the {@code storageRef}s of {@code attachments}
     *            were taken from by server code — always the tool's bound
     *            conversation, never a model-supplied value
     */
    Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                        GroupDiscussionEventListener listener, List<Attachment> attachments, String sourceConversationId);

    /**
     * As
     * {@link #prepare(String, String, String, int, GroupDiscussionEventListener, List, String)},
     * with the file-share hop state the discussion's members inherit: how many hops
     * the files have travelled by arriving, and the ceiling they arrived with
     * ({@code -1} for both: no files handed on). Without it a receiving member
     * would start at hop 0 under its own limit.
     */
    default Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                String sourceConversationId, int shareDepth, int shareDepthMax) {
        return prepare(groupId, question, userId, depth, listener, attachments, sourceConversationId);
    }

    /** {@code eddi.groups.max-depth}: the deepest discussion that may run. */
    int maxDepth();
}
