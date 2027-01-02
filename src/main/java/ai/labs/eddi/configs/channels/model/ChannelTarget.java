/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A single addressable target within a channel integration. Maps trigger
 * keywords to an agent or group.
 * <p>
 * Users address a target by typing {@code triggerKeyword: message} in the
 * channel. If no trigger matches, the channel's default target handles the
 * message.
 *
 * @since 6.1.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ChannelTarget {

    /**
     * Target type — a single agent, a multi-agent group discussion, or (watch
     * integrations only) a standing team's backlog.
     */
    public enum TargetType {
        AGENT, GROUP,
        /**
         * One task per watched item is filed in the backlog (or intake inbox) of the
         * team named by {@code targetId}, a group id. No conversation is started.
         * Allowed for {@code channelType: "watch"} only: saving it on another channel
         * type is refused.
         */
        BACKLOG
    }

    private String name;
    private List<String> triggers;
    private TargetType type;
    private String targetId;
    /**
     * The email approval gate of an email target (email plan v3 §8.1). Ordered by
     * strictness: each value does everything the one before it does.
     */
    public enum ApprovalPolicy {
        /** Only the agent's own {@code toolApprovals} (the default). */
        NONE("none"),
        /** Every tool call not in {@code readOnlyTools} waits for approval. */
        ACTIONS("actions"),
        /** As ACTIONS, and a sender's first mail to the target waits before it runs. */
        FIRST_CONTACT("firstContact"),
        /** As ACTIONS, and every mail waits before the agent runs. */
        EVERY_TURN("everyTurn");

        private final String json;

        ApprovalPolicy(String json) {
            this.json = json;
        }

        @JsonValue
        public String json() {
            return json;
        }

        /**
         * Lenient read: the JSON name or the constant name, case-insensitive; null for
         * null. Anything else is refused, so a typo cannot silently mean "none".
         */
        @JsonCreator
        public static ApprovalPolicy parse(String value) {
            if (value == null) {
                return null;
            }
            String trimmed = value.trim();
            for (ApprovalPolicy policy : values()) {
                if (policy.json.equalsIgnoreCase(trimmed) || policy.name().equalsIgnoreCase(trimmed)) {
                    return policy;
                }
            }
            throw new IllegalArgumentException("Unknown approvalPolicy '" + value + "'; use none, actions, firstContact or everyTurn");
        }

        /** Whether tool calls of a mail turn go through the email gate. */
        public boolean gatesTools() {
            return this != NONE;
        }

        /** Whether this policy may pause a mail before the agent runs. */
        public boolean pausesBeforeRun() {
            return this == FIRST_CONTACT || this == EVERY_TURN;
        }
    }

    private boolean observeMode;
    private ObserveConfig observeConfig;
    private String kind;
    private List<String> agentIds;
    private List<String> mentions;
    private List<String> addresses;
    private List<String> allowedSenders;
    private List<String> consultable;

    /** Most names one target's {@code consultable} may hold. */
    public static final int MAX_CONSULTABLE = 10;
    private ApprovalPolicy approvalPolicy;
    private List<String> readOnlyTools;
    private String rejectedReply;
    private Boolean sendOutTarget;

    /**
     * {@link #getKind()} of a webhook target whose events are Agent Health business
     * events, not conversation input ({@code docs/agent-health.md}).
     */
    public static final String KIND_HEALTH_OUTCOMES = "health-outcomes";

    public ChannelTarget() {
        this.triggers = new ArrayList<>();
        this.type = TargetType.AGENT;
    }

    /**
     * Display name shown in help messages (e.g., "Architect", "Review Panel").
     */
    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    /**
     * Exact trigger keywords (case-insensitive). The user types one of these
     * followed by a colon to address this target: {@code architect: question}.
     */
    public List<String> getTriggers() {
        return triggers != null ? new ArrayList<>(triggers) : null;
    }

    public void setTriggers(List<String> triggers) {
        this.triggers = triggers;
    }

    /**
     * Whether this target addresses a single agent, a group discussion or a team's
     * backlog.
     */
    public TargetType getType() {
        return type;
    }

    public void setType(TargetType type) {
        this.type = type;
    }

    /**
     * The agent ID or group ID this target routes to, depending on {@link #type} (a
     * group ID for {@link TargetType#GROUP} and {@link TargetType#BACKLOG}).
     */
    public String getTargetId() {
        return targetId;
    }

    public void setTargetId(String targetId) {
        this.targetId = targetId;
    }

    /**
     * If {@code true}, this target passively observes all channel messages and
     * selectively responds based on {@link #observeConfig} filters. Saving is
     * refused unless the target is of type {@code AGENT} (a group cannot be an
     * observer), is not the integration's default target, and the integration is
     * not an {@code email} or {@code webhook} one; a missing {@code observeConfig}
     * is defaulted.
     * <p>
     * An observer is never addressable: {@code ChannelTargetRouter} excludes it
     * both from trigger matching and from the default target, so the only route to
     * it is the observe path, under the cooldown and daily caps {@code ObserveGate}
     * enforces.
     */
    public boolean isObserveMode() {
        return observeMode;
    }

    public void setObserveMode(boolean observeMode) {
        this.observeMode = observeMode;
    }

    /**
     * Configuration for passive observation — only meaningful when
     * {@link #observeMode} is {@code true}, where a {@code null} value is replaced
     * by the {@link ObserveConfig} defaults on save. Leave {@code null} otherwise.
     */
    public ObserveConfig getObserveConfig() {
        return observeConfig;
    }

    public void setObserveConfig(ObserveConfig observeConfig) {
        this.observeConfig = observeConfig;
    }

    /**
     * What the target does with what it receives: absent (the default) starts or
     * continues a conversation with {@link #getTargetId()};
     * {@value #KIND_HEALTH_OUTCOMES} (webhook integrations only) stores the
     * request's events as Agent Health business events of the agents in
     * {@link #getAgentIds()} — no conversation, no {@code targetId}.
     */
    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    /** Whether this is a {@value #KIND_HEALTH_OUTCOMES} target. */
    public boolean healthOutcomes() {
        return KIND_HEALTH_OUTCOMES.equals(kind);
    }

    /**
     * The agents a {@value #KIND_HEALTH_OUTCOMES} target may report events for — an
     * event naming any other agent is refused, so a leaked signing secret can only
     * feed the agents it was set up for. The author needs {@code EDIT} on each.
     */
    public List<String> getAgentIds() {
        return agentIds != null ? new ArrayList<>(agentIds) : null;
    }

    public void setAgentIds(List<String> agentIds) {
        this.agentIds = agentIds;
    }

    /**
     * Email only: handles that address this target in the sender's own text, as
     * {@code @handle} ({@code [a-z0-9][a-z0-9_-]{0,39}}, case-insensitive, unique
     * across the integration's targets, at most 10). Unlike {@link #getTriggers()}
     * they never match a subject word. Null (absent) for every other channel type.
     *
     * @since 6.8.0
     */
    public List<String> getMentions() {
        return mentions != null ? new ArrayList<>(mentions) : null;
    }

    public void setMentions(List<String> mentions) {
        this.mentions = mentions;
    }

    /**
     * Email only: full addresses (an alias or distribution list delivering to the
     * mailbox) whose presence in {@code To} or {@code Cc} addresses this target.
     * Each must be one of the integration's {@code aliases} or a plus-address of
     * its {@code address}, so the mailbox actually receives it.
     *
     * @since 6.8.0
     */
    public List<String> getAddresses() {
        return addresses != null ? new ArrayList<>(addresses) : null;
    }

    public void setAddresses(List<String> addresses) {
        this.addresses = addresses;
    }

    /**
     * Email only: sender patterns ({@code user@domain}, {@code *@domain},
     * {@code *@*.domain}). When not empty, only an authenticated sender matching
     * one may reach this target, by any routing path, the default included — and a
     * mail that may not is refused, never rerouted.
     *
     * @since 6.8.0
     */
    public List<String> getAllowedSenders() {
        return allowedSenders != null ? new ArrayList<>(allowedSenders) : null;
    }

    public void setAllowedSenders(List<String> allowedSenders) {
        this.allowedSenders = allowedSenders;
    }

    /**
     * Email only: names of other targets of the same integration whose agent this
     * target's agent may consult when a mail it runs with names one of them by
     * address, plus-tag or mention (email v2 plan §10). The consulted agent answers
     * {@code converseWithAgent} as tool output; this target's agent stays the only
     * voice in the thread. Each name must be another {@code AGENT} target of the
     * integration with a different agent; at most {@value #MAX_CONSULTABLE}.
     *
     * @since 6.8.0
     */
    public List<String> getConsultable() {
        return consultable != null ? new ArrayList<>(consultable) : null;
    }

    public void setConsultable(List<String> consultable) {
        this.consultable = consultable;
    }

    /**
     * Email integrations only: the email approval gate of this target (email plan
     * v3 §8.1). {@code null} means {@link ApprovalPolicy#NONE} — a configuration
     * stored before the field existed behaves as it did. Refused on other channel
     * types and on GROUP targets (a group turn auto-rejects tool approvals).
     */
    public ApprovalPolicy getApprovalPolicy() {
        return approvalPolicy;
    }

    public void setApprovalPolicy(ApprovalPolicy approvalPolicy) {
        this.approvalPolicy = approvalPolicy;
    }

    /** {@link #getApprovalPolicy()}, with {@code null} read as NONE. */
    @JsonIgnore
    public ApprovalPolicy effectiveApprovalPolicy() {
        return approvalPolicy == null ? ApprovalPolicy.NONE : approvalPolicy;
    }

    /**
     * Email integrations only: tool-approval patterns (the {@code toolApprovals}
     * pattern language) for the calls a mail turn of this target may make without
     * the email gate pausing it. Read-only means nothing changes when it runs; EDDI
     * cannot tell, so the admin says so. Never un-gates a call the agent's own
     * {@code toolApprovals} gate.
     */
    public List<String> getReadOnlyTools() {
        return readOnlyTools != null ? new ArrayList<>(readOnlyTools) : null;
    }

    public void setReadOnlyTools(List<String> readOnlyTools) {
        this.readOnlyTools = readOnlyTools;
    }

    /**
     * Email integrations only: what the sender is told when an approver rejects a
     * mail that waited before the agent ran. {@code null}: "Your request was not
     * approved." in conversation mode, nothing in trigger mode (which never
     * replies).
     */
    public String getRejectedReply() {
        return rejectedReply;
    }

    public void setRejectedReply(String rejectedReply) {
        this.rejectedReply = rejectedReply;
    }

    /**
     * Email integrations only: this AGENT target is a send-out target (email plan
     * v3 §10): its agent gets the {@code sendMail} tool for a mail whose sender's
     * role allows send-out, when {@code emailControl.sendOut} is enabled.
     * {@code null} or {@code false}: an ordinary target.
     */
    public Boolean getSendOutTarget() {
        return sendOutTarget;
    }

    public void setSendOutTarget(Boolean sendOutTarget) {
        this.sendOutTarget = sendOutTarget;
    }

    /** Whether {@link #getSendOutTarget()} is {@code true}. */
    public boolean sendsOut() {
        return Boolean.TRUE.equals(sendOutTarget);
    }

    /**
     * A target is what a thread is locked to: two targets are the same when they
     * route to the same agent or group, whatever they are named or triggered by. A
     * shared cache hands out copies, so its compare-and-set needs this.
     */
    @Override
    public boolean equals(Object o) {
        return o instanceof ChannelTarget other && type == other.type && Objects.equals(targetId, other.targetId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(type, targetId);
    }
}
