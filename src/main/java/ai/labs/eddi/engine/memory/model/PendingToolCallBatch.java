/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.model;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/**
 * Durable record of an LLM tool-call batch interrupted by a HITL tool pause.
 * <p>
 * Persisted as a first-class typed field on {@link ConversationMemorySnapshot}
 * (planning Invariant 1 — never Object-typed step data). On resume, the
 * serialized transcript is replayed and the gated calls' verdicts are applied;
 * the {@code pauseEpoch} keys the write-ahead execution journal so an approval
 * is executed at most once even across crashes.
 */
public class PendingToolCallBatch {

    // Size caps (bytes unless noted) — single source of truth for every writer.
    public static final int TRANSCRIPT_MAX_BYTES_DEFAULT = 2_000_000;
    public static final int ARGS_RAW_MAX_BYTES = 262_144;
    public static final int ARGS_REDACTED_MAX_BYTES = 32_768;
    public static final int AMENDED_ARGS_MAX_BYTES = 32_768;
    public static final int TRACE_ENTRY_MAX_BYTES = 65_536;
    /**
     * Cap for the request body kept in the approval preview.
     * <p>
     * Display-only, and deliberately smaller than {@link #ARGS_RAW_MAX_BYTES}: an
     * approver cannot meaningfully read more than this, and the pause is persisted
     * as part of the conversation document. Truncation here never affects the
     * fingerprint, which is computed over the full body before any capping.
     */
    public static final int PREVIEW_BODY_MAX_BYTES = 8_192;
    /**
     * Cap for {@link #gatingAssistantMessageJson}. The part the resume needs — the
     * tool calls and the provider's opaque attributes — is a few hundred bytes; the
     * cap bounds what a verbose narration can add to a document that must stay
     * under MongoDB's 16 MB limit. Over it, the message sheds text before
     * attributes (see {@code ChatTranscriptCodec#serializeMessage}).
     */
    public static final int GATING_MESSAGE_MAX_BYTES = 65_536;

    /** A single gated tool call awaiting a human verdict. */
    public static class PendingToolCall {
        private String callId; // provider id, or "gen-" + UUID when absent
        private String toolName;
        private String source; // builtin|http|mcp|a2a|dynamic|memory|recall|unknown
        private String argumentsRaw; // capped; needed for execution + fallback rebuild
        private boolean argsTruncated; // true => call may NOT be executed on resume (auto-error result)
        /**
         * Why {@link #argsTruncated} is true, on an approver's read only: judged from
         * the raw arguments before those are taken off the served copy. Never set on a
         * stored call.
         */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String argsNotShownReason;
        private String argumentsRedacted; // SecretRedactionFilter'd, capped — the ONLY field approver surfaces read
        private String gateReason; // the matched pattern, e.g. "mcp:*"
        private String matchedRule; // toolApprovals.rules[].match that tuned this call, or null

        /**
         * SHA-256 of the HTTP request this call resolved to at gate time, re-derived
         * and compared immediately before execution.
         * <p>
         * Headers participate in their <em>redacted</em> form and the query and body as
         * <em>resolved</em> — see {@code ResolvedRequest} for why the two differ (a
         * caller token legitimately varies between requester and approver; a query
         * value or body does not, and collapsing two credentials to one marker before
         * hashing would let a swapped one pass this check). Never exposed through any
         * client-facing projection: it is a digest, not encryption, and for a
         * predictable body it would support offline guessing.
         * <p>
         * EDDI's own default User-Agent does not participate, because it names the
         * release. Pauses stored by releases that still hashed it are recognised by
         * {@code ResolvedRequest#matchesApproved}.
         * <p>
         * Distinct from the batch-level {@code fingerprint} above, which hashes tool
         * names and arguments to detect a wedged no-progress loop. This one answers a
         * different question — <em>is the request about to run the one that was
         * approved</em> — and is what makes approval bind to a request rather than to a
         * tool name.
         * <p>
         * Null for anything not resolvable ahead of execution: every non-http tool, and
         * an http call whose pre-request property instructions would have to run first
         * (see {@code IApiCallExecutor#resolve}). Null means unenforced, not failed — a
         * call is never rejected on a comparison that was never sound.
         */
        private String requestFingerprint;

        /**
         * The redacted request, for display to the approver — {@code METHOD uri}, query
         * and body, credentials already removed.
         * <p>
         * This is the honest replacement for reconstructing an endpoint client-side
         * from an {@code operationId}, which is a guess from a spec that can drift.
         */
        private ResolvedRequestPreview requestPreview;

        /**
         * Set when a mandatory, argument-aware rule ({@code MandatoryApprovalRule})
         * gated this call: its stable reason code, e.g. {@code file-egress}. Null for a
         * call only the agent's approval patterns gated, and on every batch persisted
         * before the hook existed.
         * <p>
         * The resume enforces {@link #mandatoryApprover} for every call that carries
         * one, and no timeout policy or system decision approves it.
         */
        private String mandatoryReasonCode;
        /**
         * {@code ApproverRule} name of a mandatory call: {@code ANY_PERMITTED_APPROVER}
         * or {@code CONVERSATION_USER}. An unrecognised value is enforced as the
         * strictest, {@code CONVERSATION_USER}.
         */
        private String mandatoryApprover;
        /**
         * The server-built sentence telling the approver why this call is asked — no
         * model text, no storage reference.
         */
        private String mandatorySummary;

        public String getMandatoryReasonCode() {
            return mandatoryReasonCode;
        }

        public void setMandatoryReasonCode(String mandatoryReasonCode) {
            this.mandatoryReasonCode = mandatoryReasonCode;
        }

        public String getMandatoryApprover() {
            return mandatoryApprover;
        }

        public void setMandatoryApprover(String mandatoryApprover) {
            this.mandatoryApprover = mandatoryApprover;
        }

        public String getMandatorySummary() {
            return mandatorySummary;
        }

        public void setMandatorySummary(String mandatorySummary) {
            this.mandatorySummary = mandatorySummary;
        }

        /** Whether a mandatory, argument-aware rule gated this call. */
        @JsonIgnore
        public boolean isMandatory() {
            return mandatoryReasonCode != null && !mandatoryReasonCode.isBlank();
        }

        public String getCallId() {
            return callId;
        }

        public void setCallId(String callId) {
            this.callId = callId;
        }

        public String getToolName() {
            return toolName;
        }

        public void setToolName(String toolName) {
            this.toolName = toolName;
        }

        public String getSource() {
            return source;
        }

        public void setSource(String source) {
            this.source = source;
        }

        public String getArgumentsRaw() {
            return argumentsRaw;
        }

        public void setArgumentsRaw(String argumentsRaw) {
            this.argumentsRaw = argumentsRaw;
        }

        public boolean isArgsTruncated() {
            return argsTruncated;
        }

        public void setArgsTruncated(boolean argsTruncated) {
            this.argsTruncated = argsTruncated;
        }

        public String getArgsNotShownReason() {
            return argsNotShownReason;
        }

        public void setArgsNotShownReason(String argsNotShownReason) {
            this.argsNotShownReason = argsNotShownReason;
        }

        public String getArgumentsRedacted() {
            return argumentsRedacted;
        }

        public void setArgumentsRedacted(String argumentsRedacted) {
            this.argumentsRedacted = argumentsRedacted;
        }

        public String getGateReason() {
            return gateReason;
        }

        public void setGateReason(String gateReason) {
            this.gateReason = gateReason;
        }

        public String getMatchedRule() {
            return matchedRule;
        }

        public void setMatchedRule(String matchedRule) {
            this.matchedRule = matchedRule;
        }

        public String getRequestFingerprint() {
            return requestFingerprint;
        }

        public void setRequestFingerprint(String requestFingerprint) {
            this.requestFingerprint = requestFingerprint;
        }

        public ResolvedRequestPreview getRequestPreview() {
            return requestPreview;
        }

        public void setRequestPreview(ResolvedRequestPreview requestPreview) {
            this.requestPreview = requestPreview;
        }

        /** Whether this call was pinned to a request at gate time. */
        public boolean isRequestPinned() {
            return requestFingerprint != null && !requestFingerprint.isBlank();
        }
    }

    /**
     * The redacted HTTP request a gated call resolved to, as persisted on the pause
     * and shown to the approver.
     * <p>
     * A plain POJO rather than the {@code ResolvedRequest} record it is built from:
     * this is written to the conversation document and read back by Jackson, and
     * the persisted shape must not be coupled to a type in the apicalls module.
     * Credentials are already redacted before anything reaches here — nothing on
     * this object is ever sensitive.
     */
    public static class ResolvedRequestPreview {
        private String method;
        private String uri;
        private Map<String, String> queryParams;
        /**
         * Redacted headers.
         * <p>
         * Shown even though they are mostly uninteresting, because the fingerprint
         * covers them: a header the approver never saw could otherwise be the thing
         * that later fails the pre-execution check, and "approve what you are shown"
         * has to mean the whole of what is checked. The reverse does not hold: EDDI's
         * own default User-Agent is shown but not fingerprinted. It is also read back,
         * to re-check a pause of a release that did fingerprint it.
         */
        private Map<String, String> headers;
        private String body;
        /** True when the body was cut to {@link #PREVIEW_BODY_MAX_BYTES}. */
        private boolean bodyTruncated;

        public String getMethod() {
            return method;
        }

        public void setMethod(String method) {
            this.method = method;
        }

        public String getUri() {
            return uri;
        }

        public void setUri(String uri) {
            this.uri = uri;
        }

        public Map<String, String> getQueryParams() {
            return queryParams;
        }

        public void setQueryParams(Map<String, String> queryParams) {
            this.queryParams = queryParams;
        }

        public Map<String, String> getHeaders() {
            return headers;
        }

        public void setHeaders(Map<String, String> headers) {
            this.headers = headers;
        }

        public String getBody() {
            return body;
        }

        public void setBody(String body) {
            this.body = body;
        }

        public boolean isBodyTruncated() {
            return bodyTruncated;
        }

        public void setBodyTruncated(boolean bodyTruncated) {
            this.bodyTruncated = bodyTruncated;
        }
    }

    private String pauseEpoch; // UUID per pause — journal key component
    private String llmTaskId; // LlmConfiguration.Task.getId() — identity binding
    private int llmTaskIndex; // index within llmConfig.tasks() at pause time
    private String workflowId; // informational
    private String chatTranscriptJson; // ChatTranscriptCodec output; null when omitted
    private boolean transcriptOmitted;
    private List<PendingToolCall> calls;
    private List<String> executedUngatedCallNames; // approver visibility: side effects that already ran
    private int iterationIndex; // loop iteration at pause — budget continuity
    private List<String> activatedToolNames; // LAZY-mode reactivation
    private List<Map<String, Object>> traceSoFar; // per-entry result capped
    private String fingerprint; // sha256(sorted toolName + "|" + arguments)
    private int autoApproveCount; // consecutive system approvals, carried across re-pauses
    private int pauseCountThisTurn; // enforced against maxPausesPerTurn
    /**
     * The EXACT effective tool-approval config that gated this batch — the
     * task-level override when the paused task set one, else the agent-level
     * default. Persisted so the post-pause policy resolvers in
     * {@code ConversationService} (timeout, no-progress, max-auto-approvals) and
     * {@code Conversation.resolvePendingMessage} read the same task-scoped config
     * that produced the pause instead of re-deriving from the agent level only.
     * <p>
     * Nullable for backward compatibility: a legacy persisted batch (pre-fix) or a
     * RULE pause leaves this null, and readers fall back to the agent-level config
     * exactly as before. Deliberately excluded from the fix-#4 names-only
     * projection ({@code ConversationMemoryUtilities.namesOnlyPendingToolCalls}) —
     * it is config, not user data, and the generic read path does not need it.
     */
    private ToolApprovalsConfig effectiveToolApprovals;
    /**
     * The single {@code toolApprovals.rules} entry governing THIS pause — resolved
     * at gate time by {@code ToolApprovalRules}, where the gated calls' names,
     * sources and endpoints are all still in hand.
     * <p>
     * Resolved once and persisted rather than re-derived downstream: after the
     * pause, {@code ConversationService} (timeout policy) and
     * {@code Conversation.resolvePendingMessage} see only this batch, whose
     * {@link PendingToolCall}s carry a name and source but no endpoint — so
     * {@code http.post:/agentstore/agents} could not be re-matched there, and a
     * silently different answer on the two sides of a pause is exactly the class of
     * bug this field removes.
     * <p>
     * Null when the config has no rules or none matched; readers then fall back to
     * the {@link #effectiveToolApprovals} scalars, which is also what every batch
     * persisted before this field existed does.
     */
    private ToolApprovalsConfig.ApprovalRule effectiveRule;
    /**
     * What the model SAID in the assistant message that carried the gated tool
     * calls — its narration of what it is about to do — redacted and capped.
     * <p>
     * A tool pause aborts the turn before the output tasks run, so the only text
     * the paused step used to carry was the pending-approval placeholder; the
     * model's own "the config checks out, I'll now start a test conversation, which
     * needs your approval" was dropped on the floor. On a streamed turn the client
     * had already shown it live; on a RESUMED turn (which is not streamed) it never
     * existed anywhere the user could see — the second approval of a turn arrived
     * with no explanation at all, which is how it was reported.
     * {@code Conversation.pauseConversation} writes this ahead of the placeholder,
     * so both channels — and a reload — show what the approval is about.
     * <p>
     * Redacted with the same filter as the call arguments: it is model output over
     * tool results, so a secret that reached the model can be echoed here. Capped
     * at 2000 chars ({@code ToolApprovalGateSupport.INTERIM_TEXT_MAX_CHARS},
     * ellipsis included) — it is a sentence or two by nature, and the whole batch
     * is persisted with the pause. Null when the assistant message had no text, and
     * on every batch persisted before this field existed — readers treat null as
     * "nothing to show", the old behaviour. Excluded from the names-only projection
     * like {@link #effectiveToolApprovals} — it is already in the step's public
     * output where it belongs.
     */
    private String interimText;
    /**
     * What the model said in the gating message of a task with output guardrails,
     * before they screened it: in memory only, on its way from the tool loop to
     * {@code LlmTask}, which screens it into {@link #interimText}. Never stored or
     * served, so a path that does not screen shows no narration at all.
     */
    @JsonIgnore
    private transient String unscreenedNarration;
    /**
     * The gating assistant message on its own — the single message whose tool calls
     * this pause is about — serialized with the same {@code ChatTranscriptCodec} as
     * {@link #chatTranscriptJson}, capped at {@link #GATING_MESSAGE_MAX_BYTES}.
     * <p>
     * Written <em>only</em> when {@link #transcriptOmitted}: the transcript already
     * carries this message, and the one other reason the transcript can fail to
     * restore — a codec change mid-pause — would break this field identically. When
     * the transcript was over its cap,
     * {@code ToolLoopResumer.fallbackRebuildMessages} rebuilds a degraded history
     * and used to append a bare {@code AiMessage.from(requests)}, losing every
     * provider-opaque field on the turn — on Gemini 3.x the
     * {@code thoughtSignature} the API then demands back, so the resume 400'd on
     * the path that exists to survive a failure. Replaying the real message keeps
     * the fallback degraded only in the way it documents (prior intra-turn
     * iterations are lost).
     * <p>
     * Provider-agnostic: it stores the message, not a named field. Unredacted model
     * output, like the transcript, so it is excluded from the names-only
     * projection. Null when the transcript was kept, on batches persisted before
     * this field existed, and when serialization fails — readers then fall back to
     * the bare reconstruction.
     */
    private String gatingAssistantMessageJson;
    /**
     * The model-cascade step whose tool loop paused, or null when the task ran
     * without a cascade (and on every batch persisted before this field existed).
     * The resume rebuilds THAT step's model: an escalated step used to continue on
     * the task's base model, the one it had escalated away from.
     */
    private Integer cascadeStepIndex;
    /**
     * The plan hash of this batch (see {@code HitlPlanHash}), the same value as the
     * snapshot's {@code hitlPlanHash}. Kept on the batch as well because the batch
     * outlives the bookmark on a resume: {@code Conversation.resume} clears the
     * bookmark before the pipeline re-enters, and {@code ToolLoopResumer}
     * re-derives the hash from the calls it is about to execute and compares it
     * with this one. Null on a batch persisted before plan hashing existed —
     * readers then execute as before.
     *
     * @since 6.8.0
     */
    private String planHash;
    /**
     * Random per-pause secret mixed into {@link #planHash}. The hash covers the RAW
     * arguments, and it is served to approvers next to the REDACTED ones; without a
     * secret input it would be the same offline guessing oracle the batch
     * {@link #fingerprint} is withheld for (guess the redacted value, hash,
     * compare). Never served: the approver projection nulls it, the names-only
     * projection never copies it, and the tail reads leave it on the server.
     *
     * @since 6.8.0
     */
    private String planNonce;

    public String getPlanHash() {
        return planHash;
    }

    public void setPlanHash(String planHash) {
        this.planHash = planHash;
    }

    public String getPlanNonce() {
        return planNonce;
    }

    public void setPlanNonce(String planNonce) {
        this.planNonce = planNonce;
    }

    public String getPauseEpoch() {
        return pauseEpoch;
    }

    public void setPauseEpoch(String pauseEpoch) {
        this.pauseEpoch = pauseEpoch;
    }

    public String getLlmTaskId() {
        return llmTaskId;
    }

    public void setLlmTaskId(String llmTaskId) {
        this.llmTaskId = llmTaskId;
    }

    public int getLlmTaskIndex() {
        return llmTaskIndex;
    }

    public void setLlmTaskIndex(int llmTaskIndex) {
        this.llmTaskIndex = llmTaskIndex;
    }

    public String getWorkflowId() {
        return workflowId;
    }

    public void setWorkflowId(String workflowId) {
        this.workflowId = workflowId;
    }

    public String getChatTranscriptJson() {
        return chatTranscriptJson;
    }

    public void setChatTranscriptJson(String chatTranscriptJson) {
        this.chatTranscriptJson = chatTranscriptJson;
    }

    public String getGatingAssistantMessageJson() {
        return gatingAssistantMessageJson;
    }

    public void setGatingAssistantMessageJson(String gatingAssistantMessageJson) {
        this.gatingAssistantMessageJson = gatingAssistantMessageJson;
    }

    public boolean isTranscriptOmitted() {
        return transcriptOmitted;
    }

    public void setTranscriptOmitted(boolean transcriptOmitted) {
        this.transcriptOmitted = transcriptOmitted;
    }

    public List<PendingToolCall> getCalls() {
        return calls;
    }

    public void setCalls(List<PendingToolCall> calls) {
        this.calls = calls;
    }

    public List<String> getExecutedUngatedCallNames() {
        return executedUngatedCallNames;
    }

    public void setExecutedUngatedCallNames(List<String> executedUngatedCallNames) {
        this.executedUngatedCallNames = executedUngatedCallNames;
    }

    public int getIterationIndex() {
        return iterationIndex;
    }

    public void setIterationIndex(int iterationIndex) {
        this.iterationIndex = iterationIndex;
    }

    public List<String> getActivatedToolNames() {
        return activatedToolNames;
    }

    public void setActivatedToolNames(List<String> activatedToolNames) {
        this.activatedToolNames = activatedToolNames;
    }

    public List<Map<String, Object>> getTraceSoFar() {
        return traceSoFar;
    }

    public void setTraceSoFar(List<Map<String, Object>> traceSoFar) {
        this.traceSoFar = traceSoFar;
    }

    public String getFingerprint() {
        return fingerprint;
    }

    public void setFingerprint(String fingerprint) {
        this.fingerprint = fingerprint;
    }

    public int getAutoApproveCount() {
        return autoApproveCount;
    }

    public void setAutoApproveCount(int autoApproveCount) {
        this.autoApproveCount = autoApproveCount;
    }

    public int getPauseCountThisTurn() {
        return pauseCountThisTurn;
    }

    public void setPauseCountThisTurn(int pauseCountThisTurn) {
        this.pauseCountThisTurn = pauseCountThisTurn;
    }

    public Integer getCascadeStepIndex() {
        return cascadeStepIndex;
    }

    public void setCascadeStepIndex(Integer cascadeStepIndex) {
        this.cascadeStepIndex = cascadeStepIndex;
    }

    public String getInterimText() {
        return interimText;
    }

    public void setInterimText(String interimText) {
        this.interimText = interimText;
    }

    @JsonIgnore
    public String getUnscreenedNarration() {
        return unscreenedNarration;
    }

    @JsonIgnore
    public void setUnscreenedNarration(String unscreenedNarration) {
        this.unscreenedNarration = unscreenedNarration;
    }

    public ToolApprovalsConfig getEffectiveToolApprovals() {
        return effectiveToolApprovals;
    }

    public void setEffectiveToolApprovals(ToolApprovalsConfig effectiveToolApprovals) {
        this.effectiveToolApprovals = effectiveToolApprovals;
    }

    public ToolApprovalsConfig.ApprovalRule getEffectiveRule() {
        return effectiveRule;
    }

    public void setEffectiveRule(ToolApprovalsConfig.ApprovalRule effectiveRule) {
        this.effectiveRule = effectiveRule;
    }
}
