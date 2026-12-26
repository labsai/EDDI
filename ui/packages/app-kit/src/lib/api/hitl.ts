import { api, type ApiResponse } from "../api-client";
import { seg } from "./path-segment";
import type { ApprovalContextView, HitlGranularity, HitlTimeoutPolicy } from "@eddi/core";
import { isTerminalGroupState, type GroupConversation } from "@eddi/core/groups";

// In @eddi/core because a stored group discussion carries them too.
export type { ApprovalContextItem, ApprovalContextView, HitlGranularity, HitlTimeoutPolicy } from "@eddi/core";

// ── Enums ─────────────────────────────────────────────────────────

export type HitlVerdict = "APPROVED" | "REJECTED";

export type HitlRejectionPolicy = "FAIL" | "RETRY";

/** Loop-protection policy for a tool pause that re-pauses with no progress. */
export type HitlOnNoProgress = "WAIT_FOR_HUMAN" | "AUTO_REJECT" | "ABORT";

/** Behavior when a member agent's tool call is gated inside a group turn.
 *  Only REJECT is accepted in v1; INBOX is reserved (backend rejects it 400). */
export type HitlInGroupTurns = "REJECT";

/**
 * Distinguishes a behavior-rule pause from a gated-tool-call pause, or (group
 * surface only) a HUMAN group member's turn (I6) — rides the SAME
 * `PendingApprovalSummary`/pending-approvals endpoints as RULE/TOOL_CALL,
 * discriminated by this field, rather than a dedicated "my pending turns"
 * endpoint. A HUMAN_TURN pause is "you're up", not "approve/reject" — resume it
 * via `groups.ts`'s `submitHumanInput`, never the HITL approve endpoints.
 */
export type HitlPauseType = "RULE" | "TOOL_CALL" | "HUMAN_TURN";

/** Tool source qualifiers recognized by the backend pattern engine
 *  (ToolApprovalPatterns.KNOWN_SOURCES). */
export const TOOL_SOURCES = [
  "builtin",
  "http",
  "mcp",
  "a2a",
  "dynamic",
  "memory",
  "recall",
  "team",
] as const;

// ── Field limits (mirror the backend save-time validators) ────────

/** Top-level reviewer note cap — HitlDecision.MAX_NOTE_LENGTH. */
export const MAX_NOTE_LENGTH = 4096;
/** Per-call reviewer note cap — ToolCallDecision.MAX_NOTE_LENGTH. */
export const MAX_TOOL_CALL_NOTE_LENGTH = 1024;
/** pauseReason / pendingMessage cap — HitlConfigValidation.MAX_PAUSE_REASON_LENGTH. */
export const MAX_PAUSE_REASON_LENGTH = 500;
/** amendedArguments byte cap — PendingToolCallBatch.AMENDED_ARGS_MAX_BYTES. */
export const AMENDED_ARGS_MAX_BYTES = 32_768;

/**
 * Request header that tells EDDI which client made a HITL decision, recorded
 * as `channel: MANAGER` in the `hitl.approval` audit entry. A claim for
 * analytics only — the server never authorizes on it.
 */
export const HITL_CLIENT_HEADER = "X-EDDI-Client";
/** Headers every Manager HITL decision carries. */
export const HITL_CLIENT_HEADERS: Record<string, string> = { [HITL_CLIENT_HEADER]: "manager" };

// ── DTOs ──────────────────────────────────────────────────────────

/** Per-tool-call verdict inside a TOOL_CALL resume body. Calls not listed in
 *  `HitlDecision.toolDecisions` inherit the top-level verdict. `amendedArguments`
 *  is only valid on an APPROVED call, must be a JSON-object string, and cannot
 *  amend a call whose arguments were truncated at pause time. */
export interface ToolCallDecision {
  verdict: HitlVerdict;
  note?: string;
  amendedArguments?: string;
  /** Why this call was rejected or amended (`pauseDetails.reasonCodes`). */
  reasonCode?: string;
}

/** Human decision on a paused conversation or group discussion. */
export interface HitlDecision {
  verdict: HitlVerdict;
  note?: string;
  /** Per-callId verdicts for a TOOL_CALL pause (regular surface only).
   *  Omit for RULE pauses and group approvals. */
  toolDecisions?: Record<string, ToolCallDecision>;
  /** Set server-side — not sent by the client. */
  decidedBy?: string;
  /**
   * The pause this decision was made for (`ApprovalStatusSummary.pauseId`).
   * A backend that knows the field refuses the decision with 409 once the
   * conversation has been resumed and paused again; an older one ignores it.
   * See `lib/hitl-pause-binding.ts`.
   */
  pauseId?: string;
  /**
   * The plan this decision was made for (`ApprovalStatusSummary.planHash`): the
   * tool names and canonicalized arguments of a tool pause, the pending actions
   * of a rule pause, the work under review of a group pause. A backend that knows
   * the field refuses a decision for another plan with 409, and an agent with
   * `hitlConfig.requirePlanHash` refuses a decision without it with 400; an older
   * backend ignores it. See `lib/hitl-pause-binding.ts`.
   */
  planHash?: string;
  /**
   * APPROVED only: the final answer in place of the model's draft — a RULE pause
   * whose `pauseDetails.editableAnswer` is present (agents with
   * `hitlConfig.review.allowAnswerEdits`), or a group SYNTHESIS phase.
   */
  editedAnswer?: string;
  /** Why the request was rejected or edited (`pauseDetails.reasonCodes`). */
  reasonCode?: string;
}

/** The review fields a decision may carry beyond verdict and note. */
export interface DecisionReview {
  editedAnswer?: string;
  reasonCode?: string;
}

/** One task's decision in a group TASK approval (`taskDecisions`). */
export interface TaskDecision {
  verdict: HitlVerdict;
  note?: string;
  /** APPROVED only — replaces the task's result (`review.allowResultEdits`). */
  editedResult?: string;
  reasonCode?: string;
}

/** One entry of a reason-code vocabulary. */
export interface ReasonCodeOption {
  code: string;
  label: string;
}

/** The model's draft an approver may edit before approving a RULE pause. */
export interface EditableAnswer {
  draft: string;
  format: "text" | "json";
  maxChars: number;
}

/** Summary of a conversation awaiting human approval.
 *  Jackson serializes absent fields as null, so nullable fields are `| null`. */
export interface PendingApprovalSummary {
  conversationId: string;
  agentId?: string | null;
  /** Set only for group-surface pauses. */
  groupId?: string | null;
  userId?: string | null;
  pausedAt: string;
  pauseReason?: string | null;
  timeoutPolicy?: HitlTimeoutPolicy | string | null;
  /** ISO-8601 duration of the configured approval timeout. */
  approvalTimeout?: string | null;
  /** "RULE" (or null/legacy) = behavior-rule pause; "TOOL_CALL" = gated tool
   *  pause; "HUMAN_TURN" (group surface only, I6) = a HUMAN member's turn is up. */
  pauseType?: HitlPauseType | string | null;
  /** Names only (no arguments) of the gated tool calls — badges tool-call pauses
   *  in the inbox without a second round trip. */
  toolNames?: string[] | null;
  /** Set only when `pauseType === "HUMAN_TURN"` (I6) — the member whose turn is pending. */
  pendingMemberId?: string | null;
  /** What a HUMAN_TURN asks for: `TURN`, `TIE_BREAK` or `TASK`. */
  pendingKind?: "TURN" | "TIE_BREAK" | "TASK" | string | null;
  /** `true` when the member the turn waits on was taken out of the group since:
   *  they can no longer answer, so the owner cancels or waits for the timeout. */
  pendingMemberRemoved?: boolean | null;
}

/** Group discussion approval request body. */
export interface GroupApprovalRequest {
  decision: HitlDecision;
  /** taskId → "APPROVED" | "REJECTED" (for TASK granularity). */
  taskApprovals?: Record<string, string>;
  /** taskId → verdict, note, edited result, reason — exclusive with `taskApprovals`. */
  taskDecisions?: Record<string, TaskDecision>;
}

// ── approval-status / pauseDetails types ──────────────────────────

/**
 * The redacted HTTP request a gated call actually resolves to — backend-verified
 * at gate time (`IApiCallExecutor#resolve`) and, when `PendingToolCallView.requestPinned`
 * is true, re-derived and compared immediately before execution so what runs is
 * what was shown here. Credentials are already redacted; nothing on this object
 * is ever sensitive.
 *
 * Absent (`PendingToolCallView.requestPreview` is null/undefined) for every
 * non-http tool source, and for an http call whose config could not be resolved
 * without side effects — a client must read absence as "nothing to preview",
 * never as "this call is less real".
 */
export interface ResolvedRequestPreview {
  method: string;
  uri: string;
  queryParams: Record<string, string>;
  /** Shown even though mostly uninteresting: the fingerprint covers them too,
   *  so "approve what you are shown" has to include the whole of what is checked. */
  headers: Record<string, string>;
  body?: string | null;
  /** True when `body` was cut for display — never affects the fingerprint,
   *  which is computed over the full body before any capping. */
  bodyTruncated: boolean;
}

/** One gated tool call in a TOOL_CALL pause. `arguments` is ALWAYS the redacted,
 *  size-capped value — the raw arguments are never sent to a client. */
export interface PendingToolCallView {
  callId: string;
  toolName: string;
  /** builtin | http | mcp | a2a | dynamic | memory | recall | unknown. */
  source: string;
  /** Redacted, capped argument JSON (may itself be truncated). */
  arguments?: string | null;
  /** When true, the call cannot be executed on resume and cannot be amended. */
  argsTruncated: boolean;
  /** Why, when `argsTruncated` is true; absent on an older server. */
  argsNotShownReason?: "TOO_LARGE" | "NOT_ONE_JSON_OBJECT" | null;
  /** The requireApproval pattern that gated this call, e.g. "mcp:*". */
  gateReason?: string | null;
  /**
   * Why a rule, not a pattern, demands this approval: text the server or the
   * agent's author wrote, never the call's arguments. Present only on such a
   * call, together with `mandatoryReasonCode`; its arguments cannot be amended.
   */
  mandatorySummary?: string | null;
  mandatoryReasonCode?: string | null;
  /**
   * True when `requestPreview` is backed by a fingerprint that will be
   * re-checked immediately before execution — false for every non-http tool
   * AND for an http call previewed only best-effort (one with pre-request
   * property instructions, whose actual request can still change before it
   * runs). Independent of whether `requestPreview` itself is present: a
   * best-effort preview can exist while this is false.
   */
  requestPinned: boolean;
  /** The redacted resolved request, when determinable ahead of execution. */
  requestPreview?: ResolvedRequestPreview | null;
  /** The audit category of this call (`rules[].approvalCategory` or `tool:<pattern>`). */
  approvalCategory?: string | null;
}

/** pauseDetails for a gated-tool-call pause. */
export interface ToolCallPauseDetails {
  type: "TOOL_CALL";
  calls: PendingToolCallView[];
  /** Ungated calls in the same batch that already executed (side effects). */
  executedUngatedCalls: string[];
  /** callIds whose prior approval crashed mid-execution — outcome unknown. */
  outcomeUnknown: string[];
  /** The reason-code vocabulary for rejections and amendments. */
  reasonCodes?: ReasonCodeOption[];
}

/** pauseDetails for a behavior-rule pause (also legacy null-pauseType snapshots). */
export interface RulePauseDetails {
  type: "RULE";
  reason?: string | null;
  actions?: string[];
  /** The audit category of the pause. */
  approvalCategory?: string | null;
  /** The reason-code vocabulary for rejections and edits. */
  reasonCodes?: ReasonCodeOption[];
  /** Present when the agent lets approvers edit the answer before approving. */
  editableAnswer?: EditableAnswer | null;
  /** The engine refused the last approved edit (a guardrail, or a changed config). */
  lastEditRefused?: { reason: string; guardrail?: string | null; at?: string } | null;
  /**
   * The pause holds an email reply for review (email `replyReview`):
   * `editableAnswer` is then the whole reply, editable on every agent, and a
   * rejection sends nothing.
   */
  replyReview?: boolean;
}

export type PauseDetails = ToolCallPauseDetails | RulePauseDetails;

/**
 * One authored block of `hitlConfig.approvalContext` (agent or group) or of a
 * tool-approval rule's `context`. `template` is a runtime template over the
 * conversation's data, rendered ONCE when the pause starts. Mirrors the backend
 * `ApprovalContextBlock`; limits in `lib/hitl-approval-context.ts`.
 */
export interface ApprovalContextBlock {
  label: string;
  template: string;
  /** 50..2900; absent = 1000. */
  maxChars?: number | null;
}

/** Response of `GET /agents/{id}/approval-status?detail=summary`. Bookmark
 *  fields are `""` once the conversation is no longer paused; `pauseDetails` is
 *  `null` when not paused. */
export interface ApprovalStatusSummary {
  conversationId: string;
  /** ConversationState name, e.g. "AWAITING_HUMAN". */
  state: string;
  pausedAt?: string;
  pauseReason?: string;
  timeoutPolicy?: string;
  approvalTimeout?: string;
  pauseDetails?: PauseDetails | null;
  /** The designer's `approvalContext`, when configured; `null` otherwise. */
  approvalContext?: ApprovalContextView | null;
  /**
   * Identity of the current pause (its start, in epoch milliseconds), `""` when
   * not paused. Absent on a backend that predates decision binding.
   */
  pauseId?: string;
  /**
   * The hash of exactly what the pause would let run (`v1:` + 64 hex digits), to
   * send back as `HitlDecision.planHash`. `""` when not paused, or for a pause
   * committed before plan hashing; absent on a backend that predates it.
   */
  planHash?: string;
}

// ── Config types ──────────────────────────────────────────────────

/**
 * Config-driven tool-approval gating (tool-level HITL / surface 3). Mirrors the
 * backend `ToolApprovalsConfig`. Used in two homes: agent-level default
 * (`AgentHitlConfig.toolApprovals`) and per-LLM-task override
 * (`LlmTask.toolApprovals` — a FULL REPLACE of the agent block, no merge).
 * Every field is optional; an absent or empty `requireApproval` list disables
 * the gate entirely (backward compatible).
 */
export interface ToolApprovalsConfig {
  /** Glob patterns of tools requiring approval, e.g. "mcp:*", "delete_*". */
  requireApproval?: string[] | null;
  /** Exemptions — always beat requireApproval. */
  exempt?: string[] | null;
  /** Max tool pauses per turn (default 3, valid 1..10). Fail-closed at the cap. */
  maxPausesPerTurn?: number | null;
  /** Max consecutive system (timeout) auto-approvals per turn (default 2, 0..10). */
  maxAutoApprovalsPerTurn?: number | null;
  /** Loop-protection policy on identical-fingerprint re-pause (default WAIT_FOR_HUMAN). */
  onNoProgress?: HitlOnNoProgress | null;
  /** Tool-pause timeout override (ISO-8601 duration). */
  approvalTimeout?: string | null;
  /** Tool-pause timeout policy override. An INHERITED agent-level AUTO_APPROVE is
   *  demoted to WAIT_INDEFINITELY for tool pauses — set this explicitly to
   *  auto-approve tool pauses on timeout. */
  timeoutPolicy?: HitlTimeoutPolicy | null;
  /** Approver-facing reason; the literal "{toolNames}" is substituted. ≤500 chars. */
  pauseReason?: string | null;
  /** End-user-facing chat message stored as public output at pause commit;
   *  "{toolNames}" substituted. ≤500 chars. */
  pendingMessage?: string | null;
  /** Behavior inside group turns — REJECT only in v1 (INBOX reserved). */
  inGroupTurns?: HitlInGroupTurns | null;
  /**
   * Per-tool friction, most-specific-pattern-first. Mirrors the backend
   * `ToolApprovalsConfig.rules` (EDDI PR "per-endpoint approval friction").
   * A rule tunes HOW a gated call is reviewed — it never decides WHETHER one is
   * gated; that stays in `requireApproval`/`exempt` above.
   */
  rules?: ApprovalRule[] | null;
  /**
   * Who may decide this agent's tool-call pauses (default OWNER_OR_ROLE).
   * ROLE_ONLY: eddi-admin / eddi-approver (and the Slack approver list) only —
   * the conversation's owner gets 403. A task-level value can narrow it, never
   * widen it, in every task-approvals mode.
   */
  deciders?: "OWNER_OR_ROLE" | "ROLE_ONLY" | null;
  /** false refuses per-call `amendedArguments` with 400 (default true). */
  allowArgumentAmendments?: boolean | null;
  /** true: a person's decision must name its `pauseId`, else 400 (default false). */
  requirePauseId?: boolean | null;
}

/**
 * One per-tool override in `ToolApprovalsConfig.rules`. Every field but `match`
 * falls back individually to the enclosing `ToolApprovalsConfig` scalar.
 */
export interface ApprovalRule {
  /** Pattern selecting the calls this rule applies to. Same language as
   *  `requireApproval` — bare name, "source:name", or "source.method:path". */
  match: string;
  timeoutPolicy?: HitlTimeoutPolicy | null;
  approvalTimeout?: string | null;
  pauseReason?: string | null;
  pendingMessage?: string | null;
  /** Context blocks for the calls this rule governs; `call.*` is available. At most 4. */
  context?: ApprovalContextBlock[] | null;
  /** The category decisions on these calls are recorded under. Default `tool:<gating pattern>`. */
  approvalCategory?: string | null;
}

/** Agent-level HITL configuration. */
export interface AgentHitlConfig {
  /** ISO-8601 duration (e.g., "PT15M"), null = indefinite. */
  approvalTimeout?: string | null;
  timeoutPolicy?: HitlTimeoutPolicy;
  /** Designer-supplied reason shown to approvers in pending-approval listings
   *  and approval-status (e.g. "Deletion requires manager sign-off"). */
  pauseReason?: string | null;
  /** Tool-level approval gating applied to every LLM task in the agent (surface 3). */
  toolApprovals?: ToolApprovalsConfig | null;
  /**
   * What a REJECTED decision on a behavior-rule pause does. `SKIP` (default)
   * skips the remaining tasks and shows the note; `REVISE` has the model revise
   * the answer it gave before the pause, with the note as feedback. Tool-call
   * pauses are unaffected. Backend `HitlRejectionAction`.
   */
  onRejection?: HitlRejectionAction | null;
  /** Under `REVISE`, revisions one turn may take, 1..10 (absent = 3). */
  maxRevisionsPerTurn?: number | null;
  /** Who is told when this agent pauses — `notify.email.recipients` and
   *  `notify.slack.integration` (backend `HitlNotifyConfig`). Absent = nobody
   *  is mailed, and a Slack card only through the deployment default. */
  notify?: HitlNotifyConfig | null;
  /** What the approver sees next to the decision — draft, sources, claims. At most 8 blocks. */
  approvalContext?: ApprovalContextBlock[] | null;
  /** What an approver may change, and how decisions are classified. */
  review?: HitlReviewConfig | null;
  /** Spot checks of ungated tool calls, and earned autonomy. */
  oversight?: OversightConfig | null;
}

/** `hitlConfig.review` of an agent (backend `HitlReviewConfig`). */
export interface HitlReviewConfig {
  /** An approver may approve a rule pause with their own answer. Default false. */
  allowAnswerEdits?: boolean | null;
  /** Default `OUTPUT_GUARDRAILS`. */
  screenEdits?: "OUTPUT_GUARDRAILS" | "NONE" | null;
  /** 1..65536, default 16000. */
  maxEditChars?: number | null;
  /** Default `rule:<agentId>`. */
  approvalCategory?: string | null;
  /** Code → label. Present, it replaces the built-in vocabulary. */
  reasonCodes?: Record<string, string> | null;
}

/** `hitlConfig.oversight` (backend `OversightConfig`). See docs/hitl-oversight.md. */
export interface OversightConfig {
  sampledAudit?: SampledAuditConfig | null;
  autonomyPolicy?: AutonomyPolicyConfig | null;
}

export interface SampledAuditConfig {
  rules?: SampledAuditRule[] | null;
  /** 1..1000, default 50. */
  maxSamplesPerCategoryPerDay?: number | null;
  /** ISO-8601, PT1H..P30D, default P3D. */
  reviewWithin?: string | null;
  includeResult?: boolean | null;
}

export interface SampledAuditRule {
  /** A tool-approval pattern, matched against the calls the gate allowed. */
  match?: string | null;
  /** 0..1, required. */
  rate?: number | null;
  /** Default `tool:<match>`. */
  category?: string | null;
}

export interface AutonomyPolicyConfig {
  defaults?: AutonomyCategoryPolicy | null;
  /** Only the categories named here are evaluated. */
  categories?: Record<string, AutonomyCategoryPolicy | null> | null;
}

/** An absent field comes from `defaults`, then from the built-in default. */
export interface AutonomyCategoryPolicy {
  promoteAfter?: number | null;
  minUneditedRate?: number | null;
  window?: string | null;
  demoteOnReasonCodes?: string[] | null;
  demoteOnFlaggedSamples?: number | null;
  promotedSampleRate?: number | null;
  cooldownAfterDemotion?: string | null;
  evidenceChannels?: string[] | null;
}

/** Backend `hitlConfig.onRejection`. */
export type HitlRejectionAction = "SKIP" | "REVISE";

/** Backend `AgentConfiguration.HitlConfig.DEFAULT_MAX_REVISIONS_PER_TURN`. */
export const DEFAULT_MAX_REVISIONS_PER_TURN = 3;
/** Save-time bounds of `maxRevisionsPerTurn` (`HitlConfigValidation`). */
export const MIN_REVISIONS_PER_TURN = 1;
export const MAX_REVISIONS_PER_TURN = 10;

/** `hitlConfig.notify`. `email` needs the deployment's system mailer (`eddi.mail.smtp.*`); groups take `slack` only. */
export interface HitlNotifyConfig {
  email?: {
    /** 1–20 plain ASCII addresses; the backend refuses an empty list (400). */
    recipients: string[];
  } | null;
  /** A Slack approval card, posted by the named channel integration into its `hitlApprovalChannel` (6.8+). */
  slack?: {
    /** The integration's `name`: not blank, at most {@link MAX_NOTIFY_INTEGRATION_NAME} characters, no `|`. */
    integration: string;
  } | null;
}

/** Mirrors `HitlConfigValidation.MAX_NOTIFY_INTEGRATION_NAME`. */
export const MAX_NOTIFY_INTEGRATION_NAME = 255;

/** Mirrors `HitlConfigValidation.MAX_NOTIFY_RECIPIENTS`. */
export const MAX_NOTIFY_RECIPIENTS = 20;

/** A group's `hitlConfig.review` (`GroupHitlReviewConfig`). */
export interface GroupHitlReviewConfig {
  /** An approver may replace a task's result or a synthesis phase's output. Absent = false. */
  allowResultEdits?: boolean | null;
  /** Longest edited result in characters, 1..65536. Absent = 16000. */
  maxEditChars?: number | null;
  /** Phase name to approval category; absent = derived from the group and phase. */
  phaseCategories?: Record<string, string> | null;
  /** Code to label; replaces the built-in reasons. Edited in the JSON only. */
  reasonCodes?: Record<string, string> | null;
}

/** Group-level HITL configuration (extends agent-level with granularity). */
export interface GroupHitlConfig {
  approvalTimeout?: string | null;
  timeoutPolicy?: HitlTimeoutPolicy;
  granularity?: HitlGranularity;
  onTaskRejection?: HitlRejectionPolicy;
  /**
   * Standing teams: a backlog task a person approved at a TASK gate stays done at
   * cadence writeback instead of returning to PENDING. Timeout auto-approvals do
   * not count. Absent = false.
   */
  approvalCompletesBacklogTask?: boolean;
  /**
   * Standing teams: how many paused cadence runs may be set aside while new ones
   * start (0 to 10). Absent = 0: a paused run holds the whole team.
   */
  maxPausedCadenceRuns?: number | null;
  /**
   * Standing teams: a run that ends without completing keeps the tasks it had
   * finished. Absent = false: all of them return to the backlog.
   */
  stoppedRunKeepsFinishedTasks?: boolean;
  /** What the approver sees next to the decision; `group.*` is available. At most 8 blocks. */
  approvalContext?: ApprovalContextBlock[] | null;
  /** `notify.slack` only — the backend refuses `notify.email` for groups (6.8+). */
  notify?: HitlNotifyConfig | null;
  /** What an approver may edit and how decisions are recorded; absent = approve or reject only. */
  review?: GroupHitlReviewConfig | null;
}

// ── SSE payload types (group surface) ─────────────────────────────

export interface HitlPauseEvent {
  phaseIndex: number;
  phaseName: string;
  reason: string;
  granularity: string;
}

export interface HitlResumeEvent {
  verdict: string;
  note?: string;
  decidedBy?: string;
}

export interface CancelledEvent {
  reason?: string;
  cancelledBy?: string;
}

// ── Regular conversation HITL API ─────────────────────────────────

/** Submit a human decision to resume a paused conversation.
 *  POST /agents/{conversationId}/resume */
export function resumeConversation(
  conversationId: string,
  decision: HitlDecision,
): Promise<void> {
  return api.post(`/agents/${seg(conversationId)}/resume`, decision, HITL_CLIENT_HEADERS);
}

/** Get the approval status of a paused conversation (summary view, incl.
 *  structured `pauseDetails` for RULE and TOOL_CALL pauses).
 *  GET /agents/{conversationId}/approval-status */
export function getApprovalStatus(
  conversationId: string,
): Promise<ApprovalStatusSummary> {
  return api.get<ApprovalStatusSummary>(
    `/agents/${seg(conversationId)}/approval-status?detail=summary`,
  );
}

/** List conversations currently awaiting human approval.
 *  GET /agents/pending-approvals */
export function listPendingApprovals(
  limit = 200,
): Promise<PendingApprovalSummary[]> {
  return api.get<PendingApprovalSummary[]>(
    `/agents/pending-approvals?limit=${limit}`,
  );
}

/** Cancel a paused or in-progress conversation.
 *  POST /agents/{conversationId}/cancel */
export function cancelConversation(
  conversationId: string,
): Promise<void> {
  return api.post(`/agents/${seg(conversationId)}/cancel`);
}

// ── Group discussion HITL API ─────────────────────────────────────

/** Approve or reject a paused group discussion phase.
 *
 *  The manager UI resumes group discussions via the streaming variant
 *  (`streamGroupApproval` in `lib/api/groups.ts`, `POST .../approve/stream`),
 *  which submits the decision AND streams the resumed progress on one
 *  connection. This non-streaming binding is kept for programmatic callers that
 *  only need the decision submitted.
 *  POST /groups/{groupId}/conversations/{gcId}/approve */
export function approveGroupPhase(
  groupId: string,
  gcId: string,
  request: GroupApprovalRequest,
): Promise<void> {
  return api.post(
    `/groups/${seg(groupId)}/conversations/${seg(gcId)}/approve`,
    request,
    HITL_CLIENT_HEADERS,
  );
}

/** Get the approval status of a paused group conversation.
 *  GET /groups/{groupId}/conversations/{gcId}/approval-status
 *
 *  The summary (default) is the pause's coordinates, no transcript.
 *  `detail=full` returns the whole GroupConversation (RestGroupConversation
 *  serves the stored conversation itself, with its approval context
 *  re-redacted) — to an approver only while it awaits approval, and to its
 *  owner and admins. */
export function getGroupApprovalStatus(groupId: string, gcId: string, detail: "full"): Promise<GroupConversation>;
export function getGroupApprovalStatus(
  groupId: string,
  gcId: string,
  detail?: "summary",
): Promise<Record<string, unknown>>;
export function getGroupApprovalStatus(
  groupId: string,
  gcId: string,
  detail: "summary" | "full" = "summary",
): Promise<Record<string, unknown> | GroupConversation> {
  return api.get(
    `/groups/${seg(groupId)}/conversations/${seg(gcId)}/approval-status?detail=${detail}`,
  );
}

/** Cross-group HITL inbox: group conversations awaiting approval across ALL
 *  groups, in one request (backend answers this natively — no per-group fan-out).
 *  GET /groups/pending-approvals */
export function listAllGroupPendingApprovals(
  limit = 200,
): Promise<PendingApprovalSummary[]> {
  return api.get<PendingApprovalSummary[]>(
    `/groups/pending-approvals?limit=${limit}`,
  );
}

/**
 * Cancel a group discussion. POST /groups/{groupId}/conversations/{gcId}/cancel
 *
 * Resolves with the status, because the endpoint answers two different things
 * with a 2xx: **202** while a running discussion is stopping (the body is the
 * still-running conversation — not cancelled yet), and **200** otherwise, with
 * the state in the body: `CANCELLED`; `COMPLETED` / `FAILED` when it finished
 * before the cancel landed; or a paused state when the cancel reached a run
 * that was committing a pause, which is still stopping. An approver gets only a
 * `{state}` receipt. A 409 (already terminal) is thrown as usual. Read it with
 * {@link groupCancelResult}.
 */
export function cancelGroupDiscussion(
  groupId: string,
  gcId: string,
): Promise<ApiResponse<GroupCancelBody | undefined>> {
  return api.postWithResponse<GroupCancelBody | undefined>(
    `/groups/${seg(groupId)}/conversations/${seg(gcId)}/cancel`,
  );
}

/**
 * What a cancel answer means for the person who pressed Stop:
 * - `stopping` — 202: the running discussion stops once its current turn is done. Also a
 *   200 naming a state that is not terminal: the cancel was signalled to a run
 *   that was committing a pause (AWAITING_APPROVAL, AWAITING_HUMAN_INPUT), and
 *   it is not over yet either;
 * - `cancelled` — 200 with state CANCELLED (or no body, from an older backend);
 * - `ended` — 200 with another terminal state: it finished before the cancel
 *   landed, so saying "cancelled" would be false.
 */
export function groupCancelResult(
  answer: Pick<ApiResponse<GroupCancelBody | undefined>, "status" | "data"> | null | undefined,
): "stopping" | "cancelled" | "ended" {
  if (answer?.status === 202) return "stopping";
  const state = answer?.data?.state;
  if (!state || state === "CANCELLED") return "cancelled";
  return isTerminalGroupState(state) ? "ended" : "stopping";
}

/** The cancel endpoint's body: the conversation, or a `{state}` receipt. */
export type GroupCancelBody = Pick<GroupConversation, "state"> &
  Partial<Pick<GroupConversation, "id" | "outcome" | "outcomeReason">>;
