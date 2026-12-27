/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import java.time.Instant;
import java.util.List;

/**
 * Summary of a conversation awaiting human approval.
 */
public class PendingApprovalSummary {
    private String conversationId;
    private String agentId;
    /** Set only for group-surface pauses — the group configuration ID. */
    private String groupId;
    /** Owner of the conversation — used for listing visibility filters. */
    private String userId;
    private Instant pausedAt;
    private String pauseReason;
    private String timeoutPolicy;
    /** ISO-8601 duration of the configured approval timeout (may be null). */
    private String approvalTimeout;
    /**
     * null/"RULE" = behavior-rule pause, "TOOL_CALL" = gated tool pause; group
     * pauses carry "PHASE"/"TASK", and "HUMAN_TURN" (I6) marks a pending human
     * member turn — the inbox's kind discriminator, per the plan's "no third inbox"
     * rule.
     */
    private String pauseType;
    /** Names only (no arguments) of the gated tool calls — badges inbox lists. */
    private List<String> toolNames;
    /**
     * The HUMAN member a "HUMAN_TURN" pause is waiting on (I6) — lets that member's
     * own inbox surface the turn even though they do not own the conversation.
     * {@code null} for every other pause kind.
     */
    private String pendingMemberId;
    private Boolean pendingMemberRemoved;
    /**
     * What a "HUMAN_TURN" pause asks for: {@code TURN} (a member speaking or a
     * facilitator escalation), {@code TIE_BREAK} or {@code TASK}. {@code null} for
     * every other pause kind.
     */
    private String pendingKind;

    public PendingApprovalSummary() {
    }

    public String getPendingKind() {
        return pendingKind;
    }

    public void setPendingKind(String pendingKind) {
        this.pendingKind = pendingKind;
    }

    public PendingApprovalSummary(String conversationId, String agentId, String userId, Instant pausedAt,
            String pauseReason, String timeoutPolicy) {
        this.conversationId = conversationId;
        this.agentId = agentId;
        this.userId = userId;
        this.pausedAt = pausedAt;
        this.pauseReason = pauseReason;
        this.timeoutPolicy = timeoutPolicy;
    }

    public String getUserId() {
        return userId;
    }
    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getGroupId() {
        return groupId;
    }
    public void setGroupId(String groupId) {
        this.groupId = groupId;
    }

    public String getConversationId() {
        return conversationId;
    }
    public void setConversationId(String conversationId) {
        this.conversationId = conversationId;
    }
    public String getAgentId() {
        return agentId;
    }
    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }
    public Instant getPausedAt() {
        return pausedAt;
    }
    public void setPausedAt(Instant pausedAt) {
        this.pausedAt = pausedAt;
    }
    public String getPauseReason() {
        return pauseReason;
    }
    public void setPauseReason(String pauseReason) {
        this.pauseReason = pauseReason;
    }
    public String getTimeoutPolicy() {
        return timeoutPolicy;
    }
    public void setTimeoutPolicy(String timeoutPolicy) {
        this.timeoutPolicy = timeoutPolicy;
    }
    /**
     * The approval timeout of a pause whose policy decides it on a timer;
     * {@code null} under {@code WAIT_INDEFINITELY}, so no listing shows a deadline
     * that never fires (see {@link HitlTimeoutPolicy#reportedTimeout}).
     */
    public String getApprovalTimeout() {
        return HitlTimeoutPolicy.reportedTimeout(timeoutPolicy, approvalTimeout);
    }
    public void setApprovalTimeout(String approvalTimeout) {
        this.approvalTimeout = approvalTimeout;
    }
    public String getPauseType() {
        return pauseType;
    }
    public void setPauseType(String pauseType) {
        this.pauseType = pauseType;
    }
    public List<String> getToolNames() {
        return toolNames;
    }
    public void setToolNames(List<String> toolNames) {
        this.toolNames = toolNames;
    }
    public String getPendingMemberId() {
        return pendingMemberId;
    }
    public void setPendingMemberId(String pendingMemberId) {
        this.pendingMemberId = pendingMemberId;
    }

    /**
     * {@code true} when the HUMAN member a pending turn waits on has been taken out
     * of the group since: they can no longer answer, so the owner skips or cancels
     * the turn. {@code null} otherwise.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getPendingMemberRemoved() {
        return pendingMemberRemoved;
    }

    public void setPendingMemberRemoved(Boolean pendingMemberRemoved) {
        this.pendingMemberRemoved = pendingMemberRemoved;
    }
}
