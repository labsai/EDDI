/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.lifecycle.model;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import ai.labs.eddi.engine.hitl.audit.HitlChannel;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.model.Context;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Human decision on a paused conversation or group discussion.
 * Jackson-deserialized from the REST request body.
 */
public class HitlDecision {

    /**
     * Upper bound for the free-text reviewer note — the single source of truth for
     * every surface that accepts a decision body (regular resume, group approve,
     * channel integrations).
     */
    public static final int MAX_NOTE_LENGTH = 4096;

    /**
     * The pause id an owner check records when the conversation was not awaiting a
     * decision at the time: never a real pause id (those are epoch milliseconds),
     * so a resume that then commits a pause refuses the decision.
     */
    public static final String NO_PAUSE_CHECKED = "none";

    public enum HitlVerdict {
        APPROVED, REJECTED;

        /**
         * Case-insensitive parsing on every surface — "approved" and "APPROVED" are the
         * same human intent; rejecting on casing is needless 400 noise. An unrecognized
         * value yields {@code null} (not a raw Jackson enum error), which every resume
         * surface reports as the friendly "must include a 'verdict'" 400 — so no
         * request-local deserializer is needed to soften the error.
         */
        @JsonCreator
        public static HitlVerdict fromString(String value) {
            if (value == null) {
                return null;
            }
            try {
                return HitlVerdict.valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException unrecognized) {
                return null;
            }
        }
    }

    private HitlVerdict verdict;
    private String note;
    /** userId — set server-side from SecurityIdentity (not trusted from body). */
    private String decidedBy;
    /**
     * Per-tool-call verdicts, keyed by {@code callId} — TOOL_CALL pauses only.
     * Calls not listed here inherit the top-level {@link #verdict}.
     */
    private Map<String, ToolCallDecision> toolDecisions;
    /**
     * Optional: the id of the pause this decision was made for, as reported by
     * {@code approval-status} ({@code pauseId}). When set, the decision applies
     * only while the conversation is still in THAT pause; if it has since been
     * resumed and paused again — a different request — the decision is refused with
     * a conflict instead of approving something the reviewer never saw. Omitted,
     * the decision applies to whatever pause is current (the pre-existing
     * behaviour).
     */
    private String pauseId;
    /**
     * Optional: the {@code planHash} of the pause this decision was made for, as
     * reported by {@code approval-status}. It binds the decision to the exact plan
     * the reviewer saw — for a tool pause the tool names and canonicalized
     * arguments of every pending call, for a rule pause the pending actions — and a
     * decision whose hash differs from the pause's is refused with a conflict
     * before anything runs. Omitted, the decision is accepted as before unless
     * strict plan binding is on (agent {@code hitlConfig.requirePlanHash}, group
     * {@code hitlConfig.requirePlanHash}, or {@code eddi.hitl.plan-hash.strict}),
     * in which case it is refused with a 400.
     *
     * @since 6.8.0
     */
    private String planHash;
    /**
     * Optional secret context for the resumed turn only — the same shape as a say
     * request's {@code context}. A client whose paused turn carried a credential as
     * a {@code "secret": true} context entry (replaced by a placeholder when the
     * turn paused) sends it again here so tasks that run after the pause can use
     * it.
     * <p>
     * Only entries that are themselves {@code secret: true} AND were secret in the
     * paused turn are accepted (anything else is a 400 before the resume consumes
     * the pause): an approval must not inject new data into the turn it approves.
     * The values live for this resume only and are scrubbed exactly like a say
     * turn's. Write-only: never serialized, so it cannot leak through an event, a
     * log of the decision or a response. Timeout, Slack, MCP and group resumes
     * leave it {@code null}.
     */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private Map<String, Context> context;
    /**
     * Optional, APPROVED only: the final answer the approver wrote in place of the
     * model's draft. Regular conversations: RULE pauses of an agent with
     * {@code hitlConfig.review.allowAnswerEdits}. Groups: a PHASE pause of a
     * SYNTHESIS phase with {@code review.allowResultEdits}. Data, never template
     * source. Validated before the pause is consumed.
     *
     * @since 6.7.0
     */
    private String editedAnswer;
    /**
     * Optional reason code explaining a rejection or an edit (see
     * {@code review.reasonCodes}). Refused on a plain approval.
     *
     * @since 6.7.0
     */
    private String reasonCode;
    /**
     * Where the decision was made, as the REST layer declared it (the
     * {@code X-EDDI-Client} header). Server-side only, never read from a body; a
     * {@code decidedBy} prefix ({@code slack:}, {@code mcp:}, {@code system:*})
     * wins over it in the audit.
     *
     * @since 6.7.0
     */
    @JsonIgnore
    private HitlChannel channel;
    /**
     * Id of the {@code hitl.approval} audit entry of this decision, assigned
     * server-side before the resume runs, so an edit the engine refuses can be
     * recorded against it ({@code hitl.edit.refused}). Never read from a body.
     *
     * @since 6.7.0
     */
    @JsonIgnore
    private String decisionId;
    /**
     * The plan hash the pause was committed with, as the resume admitted it —
     * recorded in the decision's audit entry whether or not the decision carried
     * it. Server-side only, never read from a body.
     *
     * @since 6.8.0
     */
    @JsonIgnore
    private String committedPlanHash;
    /**
     * How the decision related to the pause's plan ({@code HitlPlanBinding.Outcome}
     * name), for the audit entry. Server-side only.
     *
     * @since 6.8.0
     */
    @JsonIgnore
    private String planBinding;
    /**
     * How a mandatory approval this decision gives was accepted
     * ({@code MandatoryApproverCheck}): who approved and, for an administrator, on
     * whose behalf. Set by the resume path after the approver was checked, read by
     * the resumed tool loop — which executes a mandatory call only when it is set —
     * and by the decision's audit entry. Server-side only, never read from a body.
     */
    @JsonIgnore
    private MandatoryApprovalAttribution mandatoryApproval;
    /**
     * The same, per approved mandatory call (call id to attribution): a batch may
     * hold calls with different approver rules, and each call is executed and
     * recorded with its own. {@link #getMandatoryApproval()} is the strictest of
     * them, for the decision's audit entry. Server-side only.
     */
    @JsonIgnore
    private Map<String, MandatoryApprovalAttribution> mandatoryApprovalsByCallId;
    /**
     * Whether the decider was admitted as the conversation's owner (neither admin
     * nor approver) by {@code HitlAccessGuard}, which then checked
     * {@link #ownerCheckedPauseId}. Server-side only, never read from a body:
     * admins, approvers, timeouts and the channel integrations leave it unset.
     */
    @JsonIgnore
    private boolean ownerBound;
    /**
     * The id of the pause the owner check inspected ({@link #pauseIdOf}), or
     * {@link #NO_PAUSE_CHECKED}. The resume refuses an owner-bound decision whose
     * committed pause is another one, so a decision without a {@link #pauseId}
     * cannot be admitted against one pause and settle a newer one the owner may not
     * decide. Server-side only.
     */
    @JsonIgnore
    private String ownerCheckedPauseId;

    /**
     * The id of a pause that started at {@code pausedAt}: its epoch milliseconds.
     * <p>
     * Milliseconds because that is what survives a round trip through every store —
     * Mongo keeps a date to the millisecond — so an id computed from a freshly
     * paused in-memory bookmark and one computed from the stored document agree.
     * Every pause stamps a new {@code pausedAt}, so a resume followed by a re-pause
     * always yields a different id.
     *
     * @return the pause id, or {@code null} when there is no pause
     */
    public static String pauseIdOf(Instant pausedAt) {
        return pausedAt == null ? null : Long.toString(pausedAt.toEpochMilli());
    }

    /**
     * Whether this decision may apply to the pause that started at
     * {@code currentPausedAt}: always, when the decision names no pause; otherwise
     * only when the ids are equal.
     */
    public boolean appliesToPause(Instant currentPausedAt) {
        if (pauseId == null || pauseId.isBlank()) {
            return true;
        }
        return pauseId.trim().equals(pauseIdOf(currentPausedAt));
    }

    public HitlVerdict getVerdict() {
        return verdict;
    }

    public void setVerdict(HitlVerdict verdict) {
        this.verdict = verdict;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public String getDecidedBy() {
        return decidedBy;
    }

    public void setDecidedBy(String decidedBy) {
        this.decidedBy = decidedBy;
    }

    public Map<String, ToolCallDecision> getToolDecisions() {
        return toolDecisions;
    }

    public void setToolDecisions(Map<String, ToolCallDecision> toolDecisions) {
        this.toolDecisions = toolDecisions;
    }

    public String getPauseId() {
        return pauseId;
    }

    public void setPauseId(String pauseId) {
        this.pauseId = pauseId;
    }

    public String getPlanHash() {
        return planHash;
    }

    public void setPlanHash(String planHash) {
        this.planHash = planHash;
    }

    /** Whether this decision names a plan hash. */
    @JsonIgnore
    public boolean namesPlan() {
        return planHash != null && !planHash.isBlank();
    }

    public Map<String, Context> getContext() {
        return context;
    }

    public void setContext(Map<String, Context> context) {
        this.context = context;
    }

    public String getEditedAnswer() {
        return editedAnswer;
    }

    public void setEditedAnswer(String editedAnswer) {
        this.editedAnswer = editedAnswer;
    }

    public String getReasonCode() {
        return reasonCode;
    }

    public void setReasonCode(String reasonCode) {
        this.reasonCode = reasonCode;
    }

    @JsonIgnore
    public HitlChannel getChannel() {
        return channel;
    }

    @JsonIgnore
    public void setChannel(HitlChannel channel) {
        this.channel = channel;
    }

    @JsonIgnore
    public MandatoryApprovalAttribution getMandatoryApproval() {
        return mandatoryApproval;
    }

    @JsonIgnore
    public void setMandatoryApproval(MandatoryApprovalAttribution mandatoryApproval) {
        this.mandatoryApproval = mandatoryApproval;
    }

    @JsonIgnore
    public Map<String, MandatoryApprovalAttribution> getMandatoryApprovalsByCallId() {
        return mandatoryApprovalsByCallId;
    }

    @JsonIgnore
    public void setMandatoryApprovalsByCallId(Map<String, MandatoryApprovalAttribution> mandatoryApprovalsByCallId) {
        this.mandatoryApprovalsByCallId = mandatoryApprovalsByCallId;
    }

    /**
     * How the approval of mandatory call {@code callId} was accepted, or null. Per
     * call when the resume path recorded it per call; otherwise the decision-wide
     * attribution.
     */
    @JsonIgnore
    public MandatoryApprovalAttribution getMandatoryApprovalOf(String callId) {
        if (mandatoryApprovalsByCallId != null) {
            return callId == null ? null : mandatoryApprovalsByCallId.get(callId);
        }
        return mandatoryApproval;
    }

    @JsonIgnore
    public String getDecisionId() {
        return decisionId;
    }

    @JsonIgnore
    public void setDecisionId(String decisionId) {
        this.decisionId = decisionId;
    }

    @JsonIgnore
    public String getCommittedPlanHash() {
        return committedPlanHash;
    }

    @JsonIgnore
    public String getPlanBinding() {
        return planBinding;
    }

    /**
     * Records that the decider was admitted as the owner after checking the pause
     * {@code checkedPauseId} (server-side, by {@code HitlAccessGuard}).
     */
    @JsonIgnore
    public void bindOwnerCheck(String checkedPauseId) {
        this.ownerBound = true;
        this.ownerCheckedPauseId = checkedPauseId;
    }

    @JsonIgnore
    public boolean isOwnerBound() {
        return ownerBound;
    }

    @JsonIgnore
    public String getOwnerCheckedPauseId() {
        return ownerCheckedPauseId;
    }

    /**
     * Whether the owner check this decision passed covers the pause that started at
     * {@code committedPausedAt}: always for a decision that is not owner-bound;
     * otherwise only when it is the pause the check inspected.
     */
    @JsonIgnore
    public boolean ownerCheckAppliesTo(Instant committedPausedAt) {
        return !ownerBound || Objects.equals(ownerCheckedPauseId, pauseIdOf(committedPausedAt));
    }

    /** Records how this decision was bound to its pause's plan (server-side). */
    @JsonIgnore
    public void bindPlan(String committedPlanHash, String planBinding) {
        this.committedPlanHash = committedPlanHash;
        this.planBinding = planBinding;
    }
}
