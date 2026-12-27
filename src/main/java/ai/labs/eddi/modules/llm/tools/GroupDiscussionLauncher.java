/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.memory.CheckBackChain;
import ai.labs.eddi.engine.memory.DiscussionAudience;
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

    /**
     * This launcher for a turn whose answer is read by the participants of
     * {@code discussionId} ({@code DiscussionAudience}): every discussion it starts
     * is recorded as started from that one, so its human members count among the
     * new discussion's audience. {@code null} or blank: this launcher.
     */
    default GroupDiscussionLauncher startedFrom(String discussionId) {
        if (discussionId == null || discussionId.isBlank()) {
            return this;
        }
        GroupDiscussionLauncher launcher = this;
        return new GroupDiscussionLauncher() {
            @Override
            public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                       GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                       String sourceConversationId) {
                Callable<GroupConversation> work = launcher.prepare(groupId, question, userId, depth, listener, attachments,
                        sourceConversationId);
                return () -> DiscussionAudience.callStartedFrom(discussionId, work);
            }

            @Override
            public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                       GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                       String sourceConversationId, int shareDepth, int shareDepthMax) {
                Callable<GroupConversation> work = launcher.prepare(groupId, question, userId, depth, listener, attachments,
                        sourceConversationId, shareDepth, shareDepthMax);
                return () -> DiscussionAudience.callStartedFrom(discussionId, work);
            }

            @Override
            public int maxDepth() {
                return launcher.maxDepth();
            }
        };
    }

    /**
     * This launcher for a turn that {@code checkBackDepth} check-backs in a row led
     * to ({@code CheckBackChain}): every discussion it starts inherits the depth,
     * so its members' own bookings count on from it. Below 1: this launcher.
     */
    default GroupDiscussionLauncher inCheckBackChain(int checkBackDepth) {
        if (checkBackDepth < 1) {
            return this;
        }
        GroupDiscussionLauncher launcher = this;
        return new GroupDiscussionLauncher() {
            @Override
            public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                       GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                       String sourceConversationId) {
                Callable<GroupConversation> work = launcher.prepare(groupId, question, userId, depth, listener, attachments,
                        sourceConversationId);
                return () -> CheckBackChain.callStartedAt(checkBackDepth, work);
            }

            @Override
            public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                       GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                       String sourceConversationId, int shareDepth, int shareDepthMax) {
                Callable<GroupConversation> work = launcher.prepare(groupId, question, userId, depth, listener, attachments,
                        sourceConversationId, shareDepth, shareDepthMax);
                return () -> CheckBackChain.callStartedAt(checkBackDepth, work);
            }

            @Override
            public int maxDepth() {
                return launcher.maxDepth();
            }
        };
    }

    /** {@code eddi.groups.max-depth}: the deepest discussion that may run. */
    int maxDepth();
}
