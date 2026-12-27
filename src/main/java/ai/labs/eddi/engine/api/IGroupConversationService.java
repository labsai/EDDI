/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.api;

import ai.labs.eddi.engine.security.GroupHumanMembers;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.internal.GroupApprovalRequest;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.model.PendingApprovalSummary;

import java.util.List;

/**
 * Service interface for multi-agent group conversations. No JAX-RS
 * dependencies.
 *
 * @author ginccc
 */
public interface IGroupConversationService {

    /**
     * Start a group discussion with the given question (synchronous).
     *
     * @param groupId
     *            the group configuration ID
     * @param question
     *            the question to discuss
     * @param userId
     *            the user who initiated the discussion
     * @param depth
     *            recursion depth (0 = top-level)
     * @return the completed group conversation with transcript
     */
    GroupConversation discuss(String groupId, String question, String userId, int depth)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    /**
     * Start a group discussion with event listener callbacks (synchronous).
     */
    GroupConversation discuss(String groupId, String question, String userId, int depth, GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    /**
     * Start a group discussion with event callbacks, sharing {@code attachments}
     * with every member agent (stored bound to the group conversation, members
     * granted access). {@code attachments} may be null/empty.
     */
    default GroupConversation discuss(String groupId, String question, String userId, int depth,
                                      GroupDiscussionEventListener listener, List<Attachment> attachments)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return discuss(groupId, question, userId, depth, listener);
    }

    /**
     * Start a group discussion asynchronously. Creates the GroupConversation record
     * synchronously (so the caller gets the ID), then runs phases in a background
     * virtual thread. Progress is emitted via the listener.
     *
     * @return the newly created (IN_PROGRESS) GroupConversation
     */
    GroupConversation startAndDiscussAsync(String groupId, String question, String userId, GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    /**
     * Async variant sharing {@code attachments} with every member agent.
     * {@code attachments} may be null/empty.
     */
    default GroupConversation startAndDiscussAsync(String groupId, String question, String userId,
                                                   GroupDiscussionEventListener listener, List<Attachment> attachments)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return startAndDiscussAsync(groupId, question, userId, listener);
    }

    /**
     * Read a group conversation transcript.
     */
    GroupConversation readGroupConversation(String groupConversationId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    /**
     * {@link #readGroupConversation} from the authoritative copy, for a decision
     * that must not act on a stale replica read. Defaults to the plain read.
     */
    default GroupConversation readGroupConversationFromPrimary(String groupConversationId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        return readGroupConversation(groupConversationId);
    }

    /**
     * Delete a group conversation and cascade-delete member conversations.
     *
     * @throws GroupDiscussionException
     *             if another operation (follow-up / continue / close) is currently
     *             in progress for this conversation — a retryable conflict (REST:
     *             409), not a store failure.
     */
    void deleteGroupConversation(String groupConversationId)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException;

    /**
     * List group conversations for a given group config.
     */
    List<GroupConversation> listGroupConversations(String groupId, int index, int limit) throws IResourceStore.ResourceStoreException;

    /**
     * List the group conversations of one owner ({@code null} = every owner), with
     * the owner restriction applied in the query so paging covers only that owner's
     * conversations.
     */
    List<GroupConversation> listGroupConversations(String groupId, String ownerUserId, int index, int limit)
            throws IResourceStore.ResourceStoreException;

    /**
     * Send a follow-up question to a specific member agent within a completed group
     * conversation. The exchange (user question + agent response) is appended to
     * the group transcript. The agent retains full context from its participation
     * in prior rounds via its reused private conversation.
     *
     * <p>
     * The {@code targetAgentId} can be either an agent ID or a display name.
     * Display names are resolved against
     * {@link GroupConversation#getMemberDisplayNames()}.
     *
     * @return the updated group conversation with the follow-up appended to the
     *         transcript
     */
    GroupConversation followUpWithMember(String groupConversationId, String targetAgentId,
                                         String question)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    /**
     * Continue a completed group conversation with a new question. All phases
     * re-execute with the new question; agents retain conversation memory from
     * prior rounds via their reused private conversations. The round counter
     * increments.
     */
    GroupConversation continueDiscussion(String groupConversationId, String question,
                                         GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    /**
     * Explicitly close a group conversation. Ends all member conversations,
     * triggers ephemeral agent cleanup, and sets state to CLOSED. Irreversible.
     *
     * @return the closed group conversation
     */
    GroupConversation closeGroupConversation(String groupConversationId)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    /**
     * Cancel a running or paused group discussion.
     *
     * @param conversationId
     *            the group conversation to cancel
     * @param mode
     *            CANCEL_GRACEFUL (stop at next boundary) or CANCEL_IMMEDIATE
     *            (interrupt the blocking wave)
     * @return true if the discussion was cancelled or an in-flight leg was
     *         signalled to stop; false if it was already in a terminal state or a
     *         concurrent state change won the race — maps to HTTP 409
     * @throws IResourceStore.ResourceNotFoundException
     *             if no group conversation with that id exists
     * @throws IResourceStore.ResourceStoreException
     *             on persistence failures
     */
    boolean cancelDiscussion(String conversationId, ControlSignal mode)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    /**
     * Cancel a group discussion only while it is paused (awaiting an approval or a
     * HUMAN member's turn) — never a running one. The entitlement check and the
     * cancel are one compare-and-set on the paused state. This is the cancel an
     * approver who is neither the owner nor an admin may make.
     *
     * @return true if the paused discussion was cancelled; false if it was not
     *         paused (running, terminal, or a concurrent state change won)
     * @throws IResourceStore.ResourceNotFoundException
     *             if no group conversation with that id exists
     * @throws IResourceStore.ResourceStoreException
     *             on persistence failures
     */
    boolean cancelPausedDiscussion(String conversationId, ControlSignal mode)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    /**
     * {@link #cancelPausedDiscussion(String, ControlSignal)} bound to one pause:
     * nothing is cancelled unless the stored pause's id equals
     * {@code expectedPauseId} (when non-null). Used by HITL timeouts, which must
     * only ever end the pause they were armed for.
     */
    boolean cancelPausedDiscussion(String conversationId, ControlSignal mode, String expectedPauseId)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    GroupConversation resumeDiscussion(String groupConversationId,
                                       GroupApprovalRequest request,
                                       GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException,
            IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException;

    /**
     * Submits a HUMAN group member's response for the turn an
     * {@code AWAITING_HUMAN_INPUT} discussion is waiting on (I6), records it as the
     * phase's natural transcript entry, and resumes the discussion from the next
     * speaker.
     *
     * @param groupConversationId
     *            the paused discussion
     * @param memberId
     *            the human member the submission is for — must match the pending
     *            turn's member (authorization is the caller's concern; the service
     *            verifies the MATCH, the REST/MCP guard verifies the caller may act
     *            as this member)
     * @param content
     *            the member's response — becomes the transcript entry's content
     * @param submittedBy
     *            attribution for the audit trail (server-derived, never
     *            caller-supplied)
     * @return the conversation, resumed (IN_PROGRESS) — the discussion continues on
     *         a background thread, exactly like an approval resume
     * @throws IllegalArgumentException
     *             blank content, unknown member, or a memberId that does not match
     *             the pending turn — maps to HTTP 400
     * @throws GroupDiscussionException
     *             if the conversation is not awaiting human input — maps to a
     *             conflict, not a validation error
     */
    GroupConversation submitHumanInput(String groupConversationId, String memberId, String content, String submittedBy)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException,
            IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException;

    /**
     * Whether the member turn {@code gc} waits on belongs to somebody who has been
     * taken out of the group since ({@code GroupHumanMembers}): that person may no
     * longer read the prompt or answer. Never true for a tie-break or a
     * facilitator's escalation, whose addressee need not be a member.
     */
    default boolean isPendingMemberRemoved(GroupConversation gc) {
        return pendingMember(gc) == GroupHumanMembers.PendingMember.REMOVED;
    }

    /**
     * Whether the member turn {@code gc} waits on still belongs to the person it
     * waits on, from <b>one</b> read of the group: a member, taken out of the group
     * since, or unknown because the configuration could not be read. An access
     * decision asks this once and admits the person only on
     * {@link GroupHumanMembers.PendingMember#MEMBER}; asking twice could read two
     * different answers and match neither refusal.
     */
    default GroupHumanMembers.PendingMember pendingMember(GroupConversation gc) {
        return GroupHumanMembers.PendingMember.MEMBER;
    }

    /**
     * As {@link #submitHumanInput(String, String, String, String)}, with the
     * {@code choice} a tie-break answer carries ({@code tiePolicy: HUMAN_DECIDES}).
     * A tie-break needs {@code choice} — exactly one of the tied options — and
     * takes {@code content} as an optional rationale; every other pending kind
     * needs {@code content} and ignores {@code choice}.
     *
     * @throws IllegalArgumentException
     *             as the four-argument form, or a {@code choice} that names no
     *             single option — maps to HTTP 400
     */
    default GroupConversation submitHumanInput(String groupConversationId, String memberId, String content, String choice,
                                               String submittedBy)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException,
            IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {
        return submitHumanInput(groupConversationId, memberId, content, submittedBy);
    }

    /**
     * SKIP_TURN resolution of an expired human turn (I6): records a SKIPPED entry
     * for the pending member and resumes the discussion. Called by the HITL timeout
     * scheduler. An already-resolved turn — or, with a non-null
     * {@code expectedPauseId}, a later pause than the one the timeout was armed for
     * — is a no-op.
     *
     * @throws IllegalStateException
     *             if the skip could not be applied (the scheduler then decides
     *             whether to re-arm the timeout)
     */
    void skipHumanTurnOnTimeout(String groupConversationId, String expectedPauseId);

    /**
     * List group conversations currently awaiting human approval, as bounded
     * summaries (no transcripts). Used by dashboards and admin UIs.
     *
     * @param groupId
     *            restrict to this group configuration ID; {@code null} for all
     *            groups
     * @param limit
     *            maximum number of summaries to return (clamped to [1, 1000])
     */
    List<PendingApprovalSummary> listGroupPendingApprovals(String groupId, int limit)
            throws IResourceStore.ResourceStoreException;

    // --- Event listener for SSE streaming ---

    interface GroupDiscussionEventListener {
        default void onGroupStart(GroupConversationEventSink.GroupStartEvent event) {
        }
        default void onPhaseStart(GroupConversationEventSink.PhaseStartEvent event) {
        }
        default void onSpeakerStart(GroupConversationEventSink.SpeakerStartEvent event) {
        }
        default void onSpeakerComplete(GroupConversationEventSink.SpeakerCompleteEvent event) {
        }
        default void onPhaseComplete(GroupConversationEventSink.PhaseCompleteEvent event) {
        }
        default void onSynthesisStart(GroupConversationEventSink.SynthesisStartEvent event) {
        }
        default void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
        }
        default void onGroupError(GroupConversationEventSink.GroupErrorEvent event) {
        }
        default void onTaskPlanCreated(GroupConversationEventSink.TaskPlanCreatedEvent event) {
        }
        default void onTaskVerified(GroupConversationEventSink.TaskVerifiedEvent event) {
        }
        default void onRoundStart(GroupConversationEventSink.RoundStartEvent event) {
        }
        default void onHitlPause(GroupConversationEventSink.HitlPauseEvent event) {
        }
        default void onHitlResume(GroupConversationEventSink.HitlResumeEvent event) {
        }
        default void onCancelled(GroupConversationEventSink.CancelledEvent event) {
        }
        default void onMemberPauseSkipped(GroupConversationEventSink.MemberPauseSkippedEvent event) {
        }
        default void onDecisionReached(GroupConversationEventSink.DecisionReachedEvent event) {
        }
        default void onConvergenceChecked(GroupConversationEventSink.ConvergenceCheckedEvent event) {
        }
        default void onConvergenceReached(GroupConversationEventSink.ConvergenceReachedEvent event) {
        }
        default void onHumanInputRequested(GroupConversationEventSink.HumanInputRequestedEvent event) {
        }
        default void onRetroRecorded(GroupConversationEventSink.RetroRecordedEvent event) {
        }
        default void onArtifactUpdated(GroupConversationEventSink.ArtifactUpdatedEvent event) {
        }
        default void onTeamHandoff(GroupConversationEventSink.TeamHandoffEvent event) {
        }
        default void onCostUpdated(GroupConversationEventSink.CostUpdatedEvent event) {
        }
        default void onStanceUpdated(GroupConversationEventSink.StanceUpdatedEvent event) {
        }
        default void onMemberToolCall(GroupConversationEventSink.MemberToolCallEvent event) {
        }
    }

    // --- Exceptions ---

    class GroupDiscussionException extends Exception {
        public GroupDiscussionException(String message) {
            super(message);
        }

        public GroupDiscussionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The stored discussion was started by a team schedule that a mail added or
     * changed, but no longer carries its email approval gate: an EDDI version that
     * does not know the gate saved it without one. It never goes on, whoever asks
     * and however often, because its members' tool calls would run without
     * approval. The message is written for the caller and names no id.
     *
     * @since 6.8.0
     */
    class GroupEmailGateLostException extends GroupDiscussionException {
        public static final String MESSAGE = "This discussion comes from a team schedule that an email added or changed, and it "
                + "has lost its approval gate: an older EDDI version saved it without one. It cannot go on, because its agents' tool calls would run without "
                + "approval. Its transcript is kept. Cancel it if it is still paused, and start a new discussion.";

        public GroupEmailGateLostException() {
            super(MESSAGE);
        }
    }

    /**
     * A group HITL decision named a pause ({@code HitlDecision.pauseId}) that is no
     * longer the discussion's current one: it was resumed and has paused again on
     * something the reviewer never saw. A {@link GroupDiscussionException} so every
     * existing wrong-state handler still treats it as a conflict; surfaces that can
     * tell the reviewer more (MCP's {@code PAUSE_CHANGED}) catch it first.
     */
    class GroupPauseMismatchException extends GroupDiscussionException {
        public GroupPauseMismatchException(String message) {
            super(message);
        }
    }

    /**
     * A group HITL decision named a plan ({@code HitlDecision.planHash}) that is
     * not the current pause's: what is awaiting approval is not what the reviewer
     * saw. A {@link GroupPauseMismatchException}, so it is a conflict everywhere a
     * changed pause is.
     *
     * @since 6.8.0
     */
    class GroupPlanMismatchException extends GroupPauseMismatchException {
        public GroupPlanMismatchException(String message) {
            super(message);
        }
    }

    /**
     * The discussion has already spent its configured
     * {@code protocol.maxCostPerDiscussion} — a further paid member turn (a
     * follow-up) is refused rather than run over budget.
     */
    class GroupCostCeilingExceededException extends GroupDiscussionException {
        public GroupCostCeilingExceededException(String message) {
            super(message);
        }
    }

    class GroupDepthExceededException extends GroupDiscussionException {
        public GroupDepthExceededException(String message) {
            super(message);
        }
    }

    /**
     * An inline attachment of a new discussion would exceed an attachment quota —
     * the discussion's own ({@code eddi.attachments.max-per-conversation},
     * {@code max-total-bytes-per-conversation}) or its user's
     * ({@code max-per-user}, {@code max-total-bytes-per-user}). A client error:
     * REST answers 400, as the 1:1 upload does. The discussion is failed and the
     * blobs the request had stored are removed before this is thrown.
     */
    class GroupAttachmentRejectedException extends GroupDiscussionException {
        private final String scope;

        public GroupAttachmentRejectedException(String scope, String message, Throwable cause) {
            super(message, cause);
            this.scope = scope;
        }

        /** {@code "conversation"} or {@code "user"} — which quota refused it. */
        public String getScope() {
            return scope;
        }
    }

    /**
     * The follow-up target agent is not a member of this group conversation — a
     * client error (typically a typo'd agent id / display name). REST surfaces this
     * as {@code 404}, distinct from the {@code 409} used for state/concurrency
     * conflicts: retrying with the same target will never succeed.
     */
    class GroupMemberNotFoundException extends GroupDiscussionException {
        public GroupMemberNotFoundException(String message) {
            super(message);
        }
    }

    /**
     * A discussion cannot start because its group has no members (live GR4: such a
     * discussion used to run to a hollow {@code COMPLETED}). A client error with a
     * message written for the caller; REST surfaces it as {@code 422}.
     */
    class GroupMembersUnresolvableException extends GroupDiscussionException {
        public GroupMembersUnresolvableException(String message) {
            super(message);
        }
    }

    /**
     * The operation could not be completed because a member agent or model call
     * failed — an upstream-dependency failure, not a client or state error. REST
     * surfaces this as {@code 502}, so clients do not mistake a provider outage for
     * a retryable "conversation is busy" conflict.
     */
    class GroupExecutionException extends GroupDiscussionException {
        public GroupExecutionException(String message) {
            super(message);
        }

        public GroupExecutionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The discussion was refused by a deterministic rule before any member turn —
     * today the document split's pre-flight cost estimate above
     * {@code protocol.maxCostPerDiscussion}. Its message is written for the caller
     * (both amounts, no request text); the discussion ends with that message in an
     * ERROR transcript entry, and {@link #getGroupConversationId()} names it. REST
     * answers {@code 409} and MCP {@code CONFLICT}, with the id, the stream sends
     * the message as its {@code group_error}.
     * <p>
     * A {@link GroupExecutionException} so every caller that does not know this
     * type (a parent group running this one as a member, the follow-up paths) keeps
     * treating it exactly as before.
     */
    class DiscussionRefusedException extends GroupExecutionException {
        private final String groupConversationId;

        public DiscussionRefusedException(String groupConversationId, String message) {
            super(message);
            this.groupConversationId = groupConversationId;
        }

        public String getGroupConversationId() {
            return groupConversationId;
        }

        /** The refusal with the stored discussion's id, as the caller is told it. */
        public String callerMessage() {
            // Names no state: a first leg is stored FAILED, a continuation or HITL resume
            // whose earlier round answered is stored COMPLETED (failConversation).
            return getMessage() + ". See group conversation " + groupConversationId + ".";
        }
    }

    /**
     * A member agent did not respond within the configured timeout. REST surfaces
     * this as {@code 504}.
     */
    class GroupTimeoutException extends GroupExecutionException {
        public GroupTimeoutException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
