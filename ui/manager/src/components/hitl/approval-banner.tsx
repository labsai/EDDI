import { useEffect, useMemo, useState, type ReactNode } from "react";
import { RowActions } from "@eddi/app-kit/components/ui/row-actions";
import { useTranslation } from "react-i18next";
import {
  CheckCircle2,
  XCircle,
  Clock,
  AlertTriangle,
  ChevronDown,
  Wrench,
  ShieldAlert,
  Pencil,
  Hand,
  Mail,
  User,
} from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import {
  argumentsForEditing,
  formatToolArguments,
  parseToolArgumentsForDisplay,
  REDACTION_MARKER,
  sameJsonText,
} from "@eddi/app-kit/lib/hitl-format-args";
import { humanizeToolName, toolArgumentFields } from "@eddi/app-kit/lib/tool-labels";
import { ToolArgumentFields } from "@eddi/app-kit/components/shared/tool-argument-fields";
import { timeoutPolicyLabel, granularityLabel } from "@eddi/app-kit/lib/hitl-labels";
import { parseIsoDurationMs, formatDurationMs, formatIsoDuration } from "@eddi/app-kit/lib/hitl-config";
import {
  AMENDED_ARGS_MAX_BYTES,
  type ApprovalContextView,
  type DecisionReview,
  type HitlVerdict,
  type PauseDetails,
  type PendingToolCallView,
  type ToolCallDecision,
} from "@eddi/app-kit/lib/api/hitl";
import { AnswerEditor, ReasonCodeSelect } from "@/components/hitl/answer-editor";
import { ApprovalContext } from "@/components/hitl/approval-context";
import { validateEditedAnswer } from "@/lib/hitl-edit";
import { callerCredentialUse, isSignedInUser } from "@/lib/hitl-credentials";
import { useAuth } from "@eddi/app-kit/hooks/use-auth";
import { showHiddenCharacters } from "@eddi/app-kit/lib/visible-text";

export interface ApprovalBannerProps {
  /** What kind of surface this approval is for. */
  surface: "regular" | "group";
  /** Why the conversation/discussion paused. */
  pauseReason?: string;
  /**
   * Whose conversation this is, as the server records it; null when it records
   * nobody. Shown on the card, and compared with the signed-in user: a call
   * somebody else's conversation raised runs with the approver's credentials, and
   * the card then says so. Left out by a surface that only ever shows the
   * signed-in user's own conversation (the operator chat).
   */
  conversationUser?: string | null;
  /** ISO timestamp of when the pause started. */
  pausedAt?: string;
  /** Timeout policy name. */
  timeoutPolicy?: string;
  /** ISO-8601 duration string (e.g., "PT15M"). */
  approvalTimeout?: string;
  /** For group: which phase is paused. */
  pausedPhaseName?: string;
  /** For group: PHASE or TASK granularity. */
  granularity?: string;
  /** For group/TASK: list of task IDs awaiting approval. */
  pendingTaskIds?: string[];
  /** Structured pause details from GET …/approval-status. When this is a
   *  TOOL_CALL pause, the per-call tool approval UI is rendered (regular only). */
  pauseDetails?: PauseDetails | null;
  /** The designer's `approvalContext` for this pause (draft, sources, claims …),
   *  shown above the decision. Absent/empty = nothing is rendered. */
  approvalContext?: ApprovalContextView | null;
  /** Whether the mutation is in-flight. */
  isSubmitting?: boolean;
  /** True while the structured pause details are still loading for a paused
   *  conversation. Blocks Approve so the reviewer can't blind approve-all
   *  before knowing whether this is a RULE or TOOL_CALL pause; Reject/Cancel
   *  stay available (both are safe with details unknown). */
  pauseDetailsPending?: boolean;
  /**
   * True when loading those details FAILED, as distinct from still loading.
   *
   * Both block Approve, and must — but they are not the same thing to a human.
   * Folding a failure into `pauseDetailsPending` (as every caller here used to)
   * left a pulsing "Loading approval details…" on screen forever with Approve
   * permanently disabled, no error, and no way to retry: a dead end on the one
   * surface the whole feature exists for. Callers pass their query's own error
   * flag, and `onRetryPauseDetails` to offer a way out.
   */
  pauseDetailsError?: boolean;
  /**
   * The caller knows this is a tool-call pause (the operator's gate is
   * tool-call based) and so expects `pauseDetails` to be a TOOL_CALL with at
   * least one call. Until it is, Approve stays disabled: a RULE-shaped (or
   * absent) detail on such a pause means the details have not caught up, and
   * the card would otherwise offer a blind batch Approve. Optional — every
   * other caller keeps its own semantics.
   */
  expectToolCall?: boolean;
  /** Retries the pause-details read. Renders a Retry action when provided
   *  alongside `pauseDetailsError`. */
  onRetryPauseDetails?: () => void;
  /** Called when the user submits a decision. `toolDecisions` is populated only
   *  for a TOOL_CALL pause (per-call verdicts / amended arguments); `review`
   *  carries an edited answer and a reason code when the reviewer gave them. */
  onDecide: (
    verdict: HitlVerdict,
    note?: string,
    taskApprovals?: Record<string, string>,
    toolDecisions?: Record<string, ToolCallDecision>,
    review?: DecisionReview,
  ) => void;
  /** Called when the user cancels. */
  onCancel?: () => void;
  /**
   * On a TOOL_CALL pause, disables top-level Approve until every gated call has
   * an explicit per-call verdict — an untouched call otherwise inherits the
   * top-level verdict silently (see the hint text below the call list). Regular
   * conversation and group review intentionally keep that default; this exists
   * for a surface where a swept-in call executes an unreviewed write against the
   * platform itself (the Platform Operator), so "I clicked Approve" must mean
   * "I looked at every call", not "I looked at the batch".
   */
  requireExplicitPerCall?: boolean;
  /**
   * Call ids that must NOT be approvable, with the reason shown to the
   * approver. Unlike every other signal on this banner these are a refusal, not
   * a warning: Approve is disabled outright while any is present.
   *
   * Used by the operator surfaces for a write the operator aimed at its own
   * agent document — see `self-guard.ts` for why that specific write ends with
   * an operator that no longer needs approval for anything. Reject stays
   * available, so the pause is never a dead end.
   */
  blockedCalls?: readonly { callId: string; reason: string }[];
  /**
   * Rendered per call, above the redacted arguments — e.g. the reconstructed
   * "METHOD /path" a generated tool actually calls, which `PendingToolCallView`
   * does not carry (only the operationId-derived tool name does). Kept as a
   * render prop rather than a new required field so this stays optional for
   * every other caller.
   */
  renderCallExtra?: (call: PendingToolCallView) => ReactNode;
}

/** Whether a date string parses to a real instant. */
function isValidDate(iso?: string): boolean {
  return !!iso && !Number.isNaN(new Date(iso).getTime());
}

/** Calculate time remaining from pausedAt + duration, evaluated at `nowMs`.
 *  Returns a structured result (not a display string) so the "overdue" branch
 *  isn't keyed off a translatable literal. */
function getTimeRemaining(
  pausedAt: string | undefined,
  duration: string | undefined,
  nowMs: number,
): { overdue: boolean; ms: number } | null {
  if (!isValidDate(pausedAt) || !duration) return null;
  const durationMs = parseIsoDurationMs(duration);
  if (durationMs == null) return null;
  const deadline = new Date(pausedAt!).getTime() + durationMs;
  const remaining = deadline - nowMs;
  return { overdue: remaining <= 0, ms: Math.max(0, remaining) };
}

/** Format a remaining-milliseconds value as "5m 3s" / "42s". */
function formatRemaining(ms: number): string {
  return formatDurationMs(ms);
}

/** UTF-8 byte length — mirrors the backend's byte-based amendedArguments cap. */
function byteLength(s: string): number {
  return new TextEncoder().encode(s).length;
}

/** True when `s` parses to a JSON object (not an array, string, or null). */
function isJsonObject(s: string): boolean {
  try {
    const parsed = JSON.parse(s);
    return typeof parsed === "object" && parsed !== null && !Array.isArray(parsed);
  } catch {
    return false;
  }
}

/** How a gated call's arguments are shown: label/value rows, formatted JSON, or the exact text. */
type ArgsView = "fields" | "formatted" | "raw";

/** Per-call reviewer state for a TOOL_CALL pause. Absent verdict = "inherit the
 *  top-level verdict"; a non-empty `amend` replaces the call's arguments. */
interface CallState {
  verdict?: HitlVerdict;
  amend?: string;
  showAmend?: boolean;
}

export function ApprovalBanner({
  surface,
  pauseReason,
  conversationUser,
  pausedAt,
  timeoutPolicy,
  approvalTimeout,
  pausedPhaseName,
  granularity,
  pendingTaskIds,
  pauseDetails,
  approvalContext,
  isSubmitting,
  pauseDetailsPending,
  pauseDetailsError,
  onRetryPauseDetails,
  expectToolCall = false,
  onDecide,
  onCancel,
  requireExplicitPerCall = false,
  blockedCalls,
  renderCallExtra,
}: ApprovalBannerProps) {
  const { t } = useTranslation();
  const [note, setNote] = useState("");
  const [showNote, setShowNote] = useState(false);
  const [taskApprovals, setTaskApprovals] = useState<Record<string, string>>({});
  const [callStates, setCallStates] = useState<Record<string, CallState>>({});
  const [submitError, setSubmitError] = useState<string | null>(null);
  // Which irreversible action is awaiting confirmation. Approve/Reject/Cancel
  // must never fire on a single click: resuming a TOOL_CALL pause runs real
  // gated tools, reject cannot be undone, and cancel aborts in-flight work.
  const [confirmAction, setConfirmAction] = useState<HitlVerdict | "CANCEL" | null>(null);
  // Edit-on-approve (RULE pause with pauseDetails.editableAnswer) and reason codes.
  const [editing, setEditing] = useState(false);
  const [editedAnswer, setEditedAnswer] = useState("");
  const [reasonCode, setReasonCode] = useState("");

  // Tick every second so the countdown updates live and flips to "Overdue"
  // while the banner is on screen (the banner shows precisely when paused, so
  // no other render is forcing updates).
  const [nowMs, setNowMs] = useState(() => Date.now());
  useEffect(() => {
    if (!pausedAt || !approvalTimeout) return;
    const id = setInterval(() => setNowMs(Date.now()), 1000);
    return () => clearInterval(id);
  }, [pausedAt, approvalTimeout]);

  const timeRemaining = getTimeRemaining(pausedAt, approvalTimeout, nowMs);
  const isTaskGranularity =
    granularity === "TASK" && !!pendingTaskIds && pendingTaskIds.length > 0;

  const toolPause = pauseDetails?.type === "TOOL_CALL" ? pauseDetails : null;
  const isToolCall = !!toolPause;
  // With sign-in off there are no credentials for a call to carry.
  const { method: authMethod, user: signedInUser } = useAuth();
  const credentialUse =
    toolPause && conversationUser !== undefined && authMethod !== "none" && !isSignedInUser(conversationUser, signedInUser)
      ? callerCredentialUse(toolPause.calls)
      : "no";
  const rulePause = pauseDetails?.type === "RULE" ? pauseDetails : null;
  const editableAnswer = surface === "regular" ? (rulePause?.editableAnswer ?? null) : null;
  const reasonCodes = (toolPause?.reasonCodes ?? rulePause?.reasonCodes ?? []);
  const isEditing = editing && !!editableAnswer;
  // The same test handleSubmit applies: an editor opened and left as it was is a plain approval.
  const hasEdit = isEditing && !!editableAnswer && editedAnswer !== editableAnswer.draft;

  // Every gated call must carry an explicit verdict before Approve is offered.
  // Checked against callStates directly (not toolDecisions, which is built only
  // at submit time) so the button reflects the CURRENT review state live.
  const decidedCount = isToolCall
    ? toolPause!.calls.filter((call) => callStates[call.callId]?.verdict !== undefined).length
    : 0;
  // ONE gated call needs no per-call verdict: the reviewer is looking at the one
  // call, so Approve on the batch IS the explicit decision (and is sent as an
  // explicit per-call APPROVED below). Two or more keep the deliberate per-call
  // review, and that review is the confirmation, so the submit needs no dialog.
  const singleCall = requireExplicitPerCall && isToolCall && toolPause!.calls.length === 1;
  const perCallReview = requireExplicitPerCall && isToolCall && !singleCall;
  const explicitReviewMissing = perCallReview && decidedCount < toolPause!.calls.length;

  // A tool-call pause with nothing to review is never approvable: a TOOL_CALL
  // detail with zero calls would otherwise have no per-call verdict to wait for
  // (`decidedCount < 0` is false) and Approve would resume the whole batch; and
  // when the caller expects a tool call but got anything else, the details are
  // not what the pause is about. Reject stays available.
  const toolCallsMissing =
    (isToolCall && toolPause!.calls.length === 0) || (expectToolCall && !isToolCall);

  // A refusal, not a nudge. Any blocked call disables Approve for the whole
  // batch rather than only for itself: the per-call verdicts are submitted
  // together, and letting the rest through would still run the batch that
  // contains the write we are refusing to authorise.
  // A send-out (sendMail) is approved as the exact mail it sends: one whose
  // preview was cut cannot be approved, since part of it was never seen. The
  // backend refuses such bodies already; this holds for an older server too.
  const truncatedSendOuts = (isToolCall ? toolPause!.calls : [])
    .filter((call) => call.toolName === "sendMail" && call.requestPreview?.bodyTruncated)
    .map((call) => ({
      callId: call.callId,
      reason: t("hitl.sendOutTruncated", "The mail's text is longer than the preview shows; it cannot be approved unseen."),
    }));
  const blocked = [...(blockedCalls ?? []), ...truncatedSendOuts];
  const approvalBlocked = blocked.length > 0;

  const setCall = (callId: string, patch: Partial<CallState>) => {
    setCallStates((prev) => ({ ...prev, [callId]: { ...prev[callId], ...patch } }));
    setSubmitError(null);
  };

  /**
   * The review fields to send. A reason code explains a change — a rejection,
   * an edit, an amended or rejected call — so the backend refuses one on a plain
   * approval; it is dropped there rather than turned into a 400.
   */
  const reviewFor = (verdict: HitlVerdict, changed: boolean, edited?: string): DecisionReview | undefined => {
    const review: DecisionReview = {};
    if (edited !== undefined) review.editedAnswer = edited;
    if (reasonCode && (verdict === "REJECTED" || changed)) review.reasonCode = reasonCode;
    return Object.keys(review).length ? review : undefined;
  };

  const submitToolDecision = (topVerdict: HitlVerdict) => {
    if (!toolPause) return;
    const finalNote = note.trim() || undefined;
    // Rejecting the batch is all-or-nothing: mixing per-call APPROVED with a
    // top-level REJECTED is contradictory (the backend 400s it). To approve
    // some and reject others, use the Approve action with per-call toggles.
    if (topVerdict === "REJECTED") {
      const review = reviewFor("REJECTED", true);
      if (review) onDecide("REJECTED", finalNote, undefined, undefined, review);
      else onDecide("REJECTED", finalNote, undefined, undefined);
      return;
    }
    // No prototype: a provider-chosen call id of "__proto__" would otherwise re-prototype this object
    // instead of becoming a key, the reviewer's explicit decision on it would vanish from the JSON sent,
    // and the backend would read the missing entry as an approval.
    const toolDecisions = Object.create(null) as Record<string, ToolCallDecision>;
    for (const call of toolPause.calls) {
      const s = callStates[call.callId];
      // An amendment identical to the arguments shown is no amendment: the server
      // compares it with the stored arguments and would answer a reason code on
      // that "plain approval" with a 400. Arguments redacted for display differ from
      // the stored ones, so equality cannot be shown there and a copy goes out as typed.
      // The editor is pre-filled with the arguments pretty-printed, so a copy
      // that differs from them only in whitespace is untouched, not amended.
      const typed = s?.amend?.trim();
      const amend = typed && !(call.arguments && sameJsonText(typed, call.arguments)) ? typed : undefined;
      // A call nobody touched inherits the top-level APPROVED — except the lone
      // call under explicit review, which is always sent as its own decision.
      if (!singleCall && (!s || (!s.verdict && !amend))) continue;
      const verdict = s?.verdict ?? "APPROVED";
      const decision: ToolCallDecision = { verdict };
      if (verdict === "APPROVED" && amend) {
        if (call.argsTruncated) {
          setSubmitError(t("hitl.amendTruncated", "Cannot amend a call whose arguments were truncated — approve or reject it as-is."));
          return;
        }
        if (!isJsonObject(amend)) {
          setSubmitError(t("hitl.amendInvalidJson", "Amended arguments must be a valid JSON object."));
          return;
        }
        if (amend.includes(REDACTION_MARKER)) {
          setSubmitError(
            t(
              "hitl.amendRedactedMarker",
              "The amended arguments still contain <REDACTED>. Replace it with the real value, or approve without amending: an amendment is sent exactly as written.",
            ),
          );
          return;
        }
        if (byteLength(amend) > AMENDED_ARGS_MAX_BYTES) {
          setSubmitError(t("hitl.amendTooLarge", "Amended arguments are too large."));
          return;
        }
        decision.amendedArguments = amend;
      }
      toolDecisions[call.callId] = decision;
    }
    const changed = Object.values(toolDecisions).some((d) => d.verdict === "REJECTED" || !!d.amendedArguments);
    const review = reviewFor("APPROVED", changed);
    const decisions = Object.keys(toolDecisions).length ? toolDecisions : undefined;
    // The review argument is passed only when there is one, so a decision without
    // review fields reaches the caller exactly as before.
    if (review) onDecide("APPROVED", finalNote, undefined, decisions, review);
    else onDecide("APPROVED", finalNote, undefined, decisions);
  };

  const handleSubmit = (verdict: HitlVerdict) => {
    if (isToolCall) {
      submitToolDecision(verdict);
      return;
    }
    const finalNote = note.trim() || undefined;
    if (verdict === "APPROVED" && isEditing && editableAnswer) {
      // An edit identical to the draft is a plain approval - and is not held to the
      // edit limits (a blank or over-long draft can still be approved as it stands).
      const changed = editedAnswer !== editableAnswer.draft;
      const error = changed
        ? editedAnswer.includes("<REDACTED>")
          ? t(
              "hitlReview.redactedMarkerRemains",
              "The text still contains the redaction marker <REDACTED>. Remove it, or approve without edits: the server cannot apply an edit that keeps it.",
            )
          : validateEditedAnswer(t, editedAnswer, editableAnswer)
        : null;
      if (error) {
        setSubmitError(error);
        return;
      }
      const review = reviewFor("APPROVED", changed, changed ? editedAnswer : undefined);
      if (review) onDecide("APPROVED", finalNote, undefined, undefined, review);
      else onDecide("APPROVED", finalNote, undefined);
      return;
    }
    // For TASK granularity, send an explicit decision for every pending task:
    // any task the reviewer didn't individually toggle defaults to the
    // top-level verdict, so no task is left ambiguous.
    let finalTaskApprovals: Record<string, string> | undefined;
    if (isTaskGranularity && pendingTaskIds) {
      finalTaskApprovals = {};
      for (const id of pendingTaskIds) {
        finalTaskApprovals[id] = taskApprovals[id] ?? verdict;
      }
    }
    const anyTaskRejected = !!finalTaskApprovals && Object.values(finalTaskApprovals).includes("REJECTED");
    const review = reviewFor(verdict, anyTaskRejected);
    if (review) onDecide(verdict, finalNote, finalTaskApprovals, undefined, review);
    else onDecide(verdict, finalNote, finalTaskApprovals);
  };

  const handleTaskToggle = (taskId: string, verdict: string) => {
    setTaskApprovals((prev) => ({ ...prev, [taskId]: verdict }));
  };

  const handleSetAll = (verdict: "APPROVED" | "REJECTED") => {
    if (!pendingTaskIds) return;
    const all: Record<string, string> = {};
    for (const id of pendingTaskIds) all[id] = verdict;
    setTaskApprovals(all);
  };

  const outcomeUnknown = new Set(toolPause?.outcomeUnknown ?? []);

  // Distinct gated tool names for the Approve confirmation on a TOOL_CALL pause,
  // so the reviewer sees exactly what will execute before it runs.
  const gatedToolNames = toolPause
    ? Array.from(new Set(toolPause.calls.map((c) => showHiddenCharacters(humanizeToolName(c.toolName) || c.toolName))))
    : [];

  // Fire the pending action only after the reviewer confirms. Validation and the
  // exact decision payload (per-call verdicts, amendments, notes, task
  // approvals) are unchanged — the confirm step is inserted before them.
  const runConfirmedAction = () => {
    const action = confirmAction;
    setConfirmAction(null);
    if (!action) return;
    if (action === "CANCEL") {
      onCancel?.();
      return;
    }
    handleSubmit(action);
  };

  const confirmDialog = (() => {
    switch (confirmAction) {
      case "APPROVED":
        return isToolCall
          ? {
              title: t("hitl.confirmApproveToolTitle", "Approve tool execution?"),
              description: t(
                "hitl.confirmApproveToolDescription",
                "Approving will run: {{toolNames}}. This performs real actions and cannot be undone.",
                { toolNames: gatedToolNames.join(", ") },
              ),
              confirmLabel: t("hitl.approve", "Approve"),
              variant: "warning" as const,
            }
          : hasEdit
            ? {
                title: t("hitlReview.confirmApproveEditedTitle", "Approve with your edits?"),
                description: t(
                  "hitlReview.confirmApproveEditedDescription",
                  "Your text replaces the agent's answer and the conversation resumes.",
                ),
                confirmLabel: t("hitlReview.approveEdited", "Approve with edits"),
                variant: "warning" as const,
              }
            : {
                title: t("hitl.confirmApproveTitle", "Approve request?"),
                description: t("hitl.confirmApproveDescription", "Approve and resume this conversation?"),
                confirmLabel: t("hitl.approve", "Approve"),
                variant: "warning" as const,
              };
      case "REJECTED":
        // Two different outcomes, and conflating them pushed the wrong way. A
        // TOOL_CALL rejection does NOT end the conversation: the backend
        // (Conversation.java — `verdict == REJECTED && !toolPause`) short-circuits
        // only RULE pauses; a rejected tool call becomes a synthetic rejection
        // result and the model answers without it. Telling an approver their
        // conversation dies is pressure toward Approve — precisely the
        // rubber-stamping this whole flow exists to avoid.
        return isToolCall
          ? {
              title: t("hitl.confirmRejectToolTitle", "Reject tool execution?"),
              description: t(
                "hitl.confirmRejectToolDescription",
                "Nothing will run. The conversation continues and the agent answers without {{toolNames}}.",
                { toolNames: gatedToolNames.join(", ") },
              ),
              confirmLabel: t("hitl.reject", "Reject"),
              variant: "destructive" as const,
            }
          : {
              title: t("hitl.confirmRejectTitle", "Reject request?"),
              description: t("hitl.confirmRejectDescription", "Reject this request? The conversation will not proceed."),
              confirmLabel: t("hitl.reject", "Reject"),
              variant: "destructive" as const,
            };
      case "CANCEL":
        return surface === "group"
          ? {
              title: t("hitl.confirmCancelGroupTitle", "Cancel discussion?"),
              description: t("hitl.confirmCancelGroupDescription", "Cancel this discussion? Any in-progress work is aborted."),
              confirmLabel: t("hitl.confirmCancelGroupButton", "Cancel discussion"),
              variant: "destructive" as const,
            }
          : {
              title: t("hitl.confirmCancelTitle", "Cancel conversation?"),
              description: t("hitl.confirmCancelDescription", "Cancel this conversation? Any in-progress work is aborted."),
              confirmLabel: t("hitl.confirmCancelButton", "Cancel conversation"),
              variant: "destructive" as const,
            };
      default:
        return null;
    }
  })();

  return (
    <div
      data-testid="approval-banner"
      data-pause-type={isToolCall ? "TOOL_CALL" : "RULE"}
      // min-w-0/max-w-full: a gated call's arguments are one long unbreakable
      // JSON line; without the width clamp the card's intrinsic width blew the
      // whole page out horizontally instead of scrolling inside its own <pre>.
      className="min-w-0 max-w-full rounded-xl border border-warn-500/30 bg-warn-500/5 p-4 backdrop-blur-sm"
    >
      {/* Header */}
      <div className="mb-3 flex items-start gap-3">
        <div className="rounded-lg bg-warn-500/10 p-2">
          {isToolCall ? (
            <Wrench className="h-5 w-5 text-warn-500" aria-hidden="true" />
          ) : (
            <Hand className="h-5 w-5 text-warn-500" aria-hidden="true" />
          )}
        </div>
        <div className="min-w-0 flex-1">
          <h3 className="text-sm font-semibold text-foreground">
            {isToolCall
              ? t("hitl.toolApprovalRequired", "Tool Approval Required")
              : surface === "regular"
                ? t("hitl.awaitingHuman", "Awaiting Human Decision")
                : t("hitl.awaitingApproval", "Awaiting Approval")}
          </h3>
          {pauseReason && (
            <p className="mt-0.5 text-sm text-muted-foreground">{pauseReason}</p>
          )}
        </div>
      </div>

      {/* Metadata chips */}
      <div className="mb-3 flex flex-wrap gap-2 text-xs">
        {conversationUser && (
          <span
            className="inline-flex max-w-full items-center gap-1 rounded-full bg-muted px-2.5 py-1 text-muted-foreground"
            data-testid="approval-conversation-user"
          >
            <User className="h-3 w-3 shrink-0" aria-hidden="true" />
            <span className="min-w-0 break-all">
              {t("hitl.conversationUser", "User: {{user}}", { user: showHiddenCharacters(conversationUser) })}
            </span>
          </span>
        )}
        {isValidDate(pausedAt) && (
          <span className="inline-flex items-center gap-1 rounded-full bg-muted px-2.5 py-1 text-muted-foreground">
            <Clock className="h-3 w-3" aria-hidden="true" />
            {t("hitl.pausedAt", "Paused")}:{" "}
            {new Intl.DateTimeFormat(undefined, {
              dateStyle: "short",
              timeStyle: "medium",
            }).format(new Date(pausedAt!))}
          </span>
        )}
        {timeoutPolicy && timeoutPolicy !== "WAIT_INDEFINITELY" && (
          <span className="inline-flex items-center gap-1 rounded-full bg-muted px-2.5 py-1 text-muted-foreground">
            <AlertTriangle className="h-3 w-3" aria-hidden="true" />
            {timeoutPolicyLabel(t, timeoutPolicy)}
            {approvalTimeout && ` (${formatIsoDuration(approvalTimeout)})`}
          </span>
        )}
        {timeRemaining && (
          <span className={cn(
            "inline-flex items-center gap-1 rounded-full px-2.5 py-1 font-medium",
            timeRemaining.overdue
              ? "bg-destructive/10 text-destructive"
              : "bg-warn-500/10 text-warn-600",
          )}>
            <Clock className="h-3 w-3" aria-hidden="true" />
            {timeRemaining.overdue
              ? t("hitl.overdue", "Overdue")
              : `${t("hitl.timeRemaining", "Remaining")}: ${formatRemaining(timeRemaining.ms)}`}
          </span>
        )}
        {pausedPhaseName && (
          <span className="inline-flex items-center gap-1 rounded-full bg-muted px-2.5 py-1 text-muted-foreground">
            {t("hitl.phase", "Phase")}: {pausedPhaseName}
          </span>
        )}
        {granularity && (
          <span className="inline-flex items-center gap-1 rounded-full bg-muted px-2.5 py-1 text-muted-foreground">
            {t("hitl.granularity", "Granularity")}: {granularityLabel(t, granularity)}
          </span>
        )}
      </div>

      <ApprovalContext context={approvalContext} />

      {/* Tool-call approvals (TOOL_CALL pause) */}
      {toolPause && (
        <div className="mb-3 space-y-2" data-testid="tool-call-approvals">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <p className="text-xs font-medium text-muted-foreground">
              {t("hitl.toolCallsAwaiting", "Tool calls awaiting approval")}
            </p>
            {/* Under requireExplicitPerCall, Approve is withheld until every call
                carries a verdict — and the per-call buttons are small enough that
                an approver reads a disabled Approve as a broken button rather than
                as unfinished work. This says how much is left. */}
            {perCallReview && (
              <span
                className={cn(
                  "shrink-0 rounded-full px-2 py-0.5 text-[11px] font-medium",
                  explicitReviewMissing
                    ? "bg-warn-500/15 text-warn-700 dark:text-warn-400"
                    : "bg-emerald-500/15 text-emerald-700 dark:text-emerald-400",
                )}
                data-testid="per-call-progress"
              >
                {t("hitl.decidedProgress", "{{decided}} of {{total}} decided", {
                  decided: decidedCount,
                  total: toolPause.calls.length,
                })}
              </span>
            )}
          </div>
          {/* The backend never sends raw arguments to a client — only the
              redacted, size-capped form. A secret inside the payload reads as
              the literal text "<REDACTED>" here — the marker must match
              `RequestRedactor.REDACTED` / `SecretRedactionFilter` exactly,
              because this sentence is telling an approver what string to look
              for. It said "[REDACTED]" until a review caught it, which sent
              them hunting for something that never appears; an
              approver who doesn't know that can mistake it for "nothing
              sensitive was in this call" rather than "something was, and it was
              hidden from you". */}
          <p className="text-[11px] text-muted-foreground" data-testid="redaction-caveat">
            {t("hitl.redactionCaveat", "Arguments shown below are redacted — a secret value appears as \"<REDACTED>\", not omitted.")}
          </p>
          {credentialUse !== "no" && (
            <p
              className="flex items-start gap-1 text-xs font-medium text-warn-700 dark:text-warn-400"
              data-testid="approval-your-credentials"
              data-certainty={credentialUse}
            >
              <ShieldAlert className="mt-px h-3.5 w-3.5 shrink-0" aria-hidden="true" />
              {credentialUse === "yes"
                ? t("hitl.sentWithYourCredentials", "Approving sends this request with your credentials.")
                : t(
                    "hitl.maybeSentWithYourCredentials",
                    "Approving may send this request with your credentials: its sign-in header is hidden.",
                  )}
            </p>
          )}
          {toolPause.calls.map((call) => (
            <ToolCallRow
              key={call.callId}
              call={call}
              state={callStates[call.callId] ?? {}}
              awaitingDecision={perCallReview && callStates[call.callId]?.verdict === undefined}
              hideVerdict={singleCall}
              outcomeUnknown={outcomeUnknown.has(call.callId)}
              extra={renderCallExtra?.(call)}
              onToggle={(verdict) =>
                setCall(call.callId, {
                  verdict: callStates[call.callId]?.verdict === verdict ? undefined : verdict,
                })
              }
              onToggleAmend={() => {
                const current = callStates[call.callId];
                // Edit-on-approve starts from the call as the model wrote it
                // (redacted), so the approver changes a value instead of
                // retyping the whole object. An untouched copy is no amendment.
                setCall(call.callId, {
                  showAmend: !current?.showAmend,
                  amend: current?.amend ?? (call.arguments ? argumentsForEditing(call.arguments) : ""),
                });
              }}
              onAmendChange={(amend) => setCall(call.callId, { amend })}
            />
          ))}
          {toolPause.executedUngatedCalls.length > 0 && (
            <p className="text-xs text-muted-foreground" data-testid="executed-ungated">
              {t("hitl.executedUngated", "Already executed (ungated)")}: {toolPause.executedUngatedCalls.join(", ")}
            </p>
          )}
          {toolPause.outcomeUnknown.length > 0 && (
            <p className="flex items-center gap-1 text-xs text-destructive" data-testid="outcome-unknown">
              <ShieldAlert className="h-3.5 w-3.5" aria-hidden="true" />
              {t("hitl.outcomeUnknown", "A previous approval was interrupted mid-execution — its effect is unknown; verify externally before retrying.")}
            </p>
          )}
          <p className="text-[11px] text-muted-foreground">
            {singleCall
              ? t("hitl.toolApprovalHintSingle", "Approve runs this call. Reject cancels it.")
              : requireExplicitPerCall
              ? t("hitl.toolApprovalHintExplicit", "Choose Approve or Reject for every call, then submit your decisions. Reject rejects the whole batch.")
              : t("hitl.toolApprovalHint", "Approve applies your per-call choices (calls you didn't change are approved). Reject rejects the whole batch.")}
          </p>
          {explicitReviewMissing && (
            <p className="flex items-center gap-1 text-xs text-warn-600 dark:text-warn-400" data-testid="explicit-review-missing">
              <AlertTriangle className="h-3.5 w-3.5" aria-hidden="true" />
              {t("hitl.explicitReviewMissing", "Review every call above before approving.")}
            </p>
          )}
          {approvalBlocked && (
            // role="alert" rather than a styled paragraph: Approve has just been
            // taken away, and an approver who does not know why will assume the
            // UI is broken and go looking for another way to do it.
            <div
              role="alert"
              className="rounded-md border border-destructive/50 bg-destructive/10 p-2 text-xs text-destructive"
              data-testid="approval-blocked"
            >
              <p className="flex items-center gap-1 font-medium">
                <ShieldAlert className="h-3.5 w-3.5" aria-hidden="true" />
                {t("hitl.approvalBlockedHeading", "This cannot be approved here")}
              </p>
              <ul className="mt-1 list-disc space-y-0.5 ps-5">
                {blocked.map((entry) => (
                  <li key={entry.callId}>{entry.reason}</li>
                ))}
              </ul>
            </div>
          )}
        </div>
      )}

      {/* Task-level approvals (TASK granularity) */}
      {isTaskGranularity && (
        <div className="mb-3 rounded-lg border border-border bg-background/50 p-3">
          <div className="mb-2 flex items-center justify-between">
            <p className="text-xs font-medium text-muted-foreground">
              {t("hitl.taskApprovals", "Task Approvals")}
            </p>
            <div className="flex gap-2">
              <button
                type="button"
                onClick={() => handleSetAll("APPROVED")}
                className="text-xs text-emerald-600 hover:text-emerald-500 transition-colors"
                data-testid="approve-all-tasks"
              >
                {t("hitl.approveAll", "Approve All")}
              </button>
              <button
                type="button"
                onClick={() => handleSetAll("REJECTED")}
                className="text-xs text-destructive hover:text-destructive/80 transition-colors"
                data-testid="reject-all-tasks"
              >
                {t("hitl.rejectAll", "Reject All")}
              </button>
            </div>
          </div>
          <div className="space-y-1.5">
            {pendingTaskIds.map((taskId) => (
              <div
                key={taskId}
                className="flex items-center justify-between rounded-md bg-muted/50 px-3 py-2 text-sm"
              >
                <span className="truncate text-foreground">{taskId}</span>
                <div className="flex gap-1">
                  <button
                    type="button"
                    aria-pressed={taskApprovals[taskId] === "APPROVED"}
                    aria-label={`${t("hitl.approve", "Approve")} — ${taskId}`}
                    onClick={() => handleTaskToggle(taskId, "APPROVED")}
                    className={cn(
                      "rounded-md px-2 py-0.5 text-xs transition-colors",
                      taskApprovals[taskId] === "APPROVED"
                        ? "bg-emerald-500/20 text-emerald-600 font-medium"
                        : "bg-muted text-muted-foreground hover:bg-emerald-500/10",
                    )}
                    data-testid={`task-approve-${taskId}`}
                  >
                    {t("hitl.approve", "Approve")}
                  </button>
                  <button
                    type="button"
                    aria-pressed={taskApprovals[taskId] === "REJECTED"}
                    aria-label={`${t("hitl.reject", "Reject")} — ${taskId}`}
                    onClick={() => handleTaskToggle(taskId, "REJECTED")}
                    className={cn(
                      "rounded-md px-2 py-0.5 text-xs transition-colors",
                      taskApprovals[taskId] === "REJECTED"
                        ? "bg-destructive/20 text-destructive font-medium"
                        : "bg-muted text-muted-foreground hover:bg-destructive/10",
                    )}
                    data-testid={`task-reject-${taskId}`}
                  >
                    {t("hitl.reject", "Reject")}
                  </button>
                </div>
              </div>
            ))}
          </div>
        </div>
      )}

      {/* Edit-on-approve: the agent's answer, editable before approving (RULE) */}
      {rulePause?.lastEditRefused && (
        <p
          role="alert"
          className="mb-3 flex items-center gap-1 rounded-md border border-warn-500/40 bg-warn-500/10 p-2 text-xs text-warn-700 dark:text-warn-400"
          data-testid="last-edit-refused"
        >
          <AlertTriangle className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
          {rulePause.lastEditRefused.reason === "SCREENED_OUT"
            ? t("hitlReview.lastEditScreenedOut", "Your last edit was blocked by the agent's output guardrails ({{guardrail}}) — the original answer is up for review again.", {
                guardrail: rulePause.lastEditRefused.guardrail ?? "",
              })
            : rulePause.lastEditRefused.reason === "REDACTED_CONTENT"
              ? t("hitlReview.lastEditRedacted", "Your last edit was not applied: the answer contains concealed (redacted) content, so it can only be approved or rejected as it is.")
              : t("hitlReview.lastEditDrift", "Your last edit could not be applied because the agent changed — the original answer is up for review again.")}
        </p>
      )}
      {rulePause?.replyReview && (
        <p
          className="flex items-start gap-1.5 rounded-md border border-primary/30 bg-primary/5 px-2.5 py-1.5 text-xs"
          data-testid="reply-review-notice"
        >
          <Mail className="h-3.5 w-3.5 shrink-0 mt-0.5" aria-hidden="true" />
          <span>
            <span className="font-medium">{t("hitlReview.replyReviewTitle", "Email reply waiting for review")}</span>
            {" — "}
            {t("hitlReview.replyReviewHint", "This is the draft of the reply {{productName}} will send. The email integration chooses the recipient, and the final email may add its template and disclosure. Approve it, edit it and approve, or reject it; a rejected or expired review sends nothing. The recipient and the subject cannot be changed.")}
          </span>
        </p>
      )}
      {editableAnswer && (
        <AnswerEditor
          editable={editableAnswer}
          editing={isEditing}
          value={editedAnswer}
          onToggle={() => {
            if (!editing) setEditedAnswer(editableAnswer.draft);
            setEditing((v) => !v);
            setSubmitError(null);
          }}
          onChange={(v) => {
            setEditedAnswer(v);
            setSubmitError(null);
          }}
        />
      )}
      {reasonCodes.length > 0 && (
        <ReasonCodeSelect options={reasonCodes} value={reasonCode} onChange={setReasonCode} />
      )}

      {/* Note toggle + input */}
      <div className="mb-3">
        <button
          type="button"
          onClick={() => setShowNote((p) => !p)}
          className="flex items-center gap-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
          data-testid="toggle-note"
        >
          <ChevronDown
            className={cn("h-3 w-3 transition-transform", showNote && "rotate-180")}
            aria-hidden="true"
          />
          {t("hitl.note", "Add note (optional)")}
        </button>
        {showNote && (
          <textarea
            value={note}
            onChange={(e) => setNote(e.target.value)}
            aria-label={t("hitl.note", "Add note (optional)")}
            placeholder={t("hitl.notePlaceholder", "Add a note for the decision...")}
            className="mt-2 w-full resize-none rounded-lg border border-border bg-background px-3 py-2 text-sm placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring"
            rows={2}
            maxLength={4096}
            data-testid="approval-note"
          />
        )}
      </div>

      {submitError && (
        <p className="mb-2 text-xs text-destructive" data-testid="approval-submit-error">
          {submitError}
        </p>
      )}

      {pauseDetailsPending && !pauseDetailsError && (
        <p className="mb-2 flex items-center gap-1 text-xs text-muted-foreground" data-testid="approval-details-pending">
          <Clock className="h-3 w-3 animate-pulse" aria-hidden="true" />
          {t("hitl.loadingApprovalDetails", "Loading approval details…")}
        </p>
      )}

      {toolCallsMissing && !pauseDetailsPending && !pauseDetailsError && (
        <p
          className="mb-2 flex items-center gap-1 text-xs text-destructive"
          role="alert"
          data-testid="approval-details-missing"
        >
          <AlertTriangle className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
          {t(
            "hitl.toolDetailsMissing",
            "This tool-call pause has no calls to review, so it can't be approved from here. Rejecting is still safe.",
          )}
        </p>
      )}

      {pauseDetailsError && (
        <div
          className="mb-2 flex flex-wrap items-center gap-2 rounded-md border border-destructive/40 bg-destructive/10 p-2 text-xs text-destructive"
          role="alert"
          data-testid="approval-details-error"
        >
          <AlertTriangle className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
          <span className="flex-1">
            {t(
              "hitl.approvalDetailsError",
              "Couldn't load what this request would do, so it can't be approved from here. Rejecting is still safe.",
            )}
          </span>
          {onRetryPauseDetails && (
            <button
              type="button"
              onClick={onRetryPauseDetails}
              className="rounded border border-destructive/40 px-2 py-1 font-medium transition-colors hover:bg-destructive/20"
              data-testid="approval-details-retry"
            >
              {t("common.retry", "Retry")}
            </button>
          )}
        </div>
      )}

      {/* Action buttons */}
      <RowActions className="justify-start">
        <button
          type="button"
          // `pauseDetailsError` belongs here as much as `pauseDetailsPending`:
          // when the read FAILED, `pauseDetails` is null, so `blockedCalls` is
          // empty and `explicitReviewMissing` is false — every other guard in
          // this list silently evaluates to "nothing to object to" precisely
          // because we know nothing. Omitting it (as this did when the error
          // state was introduced) left the screen rendering "it can't be
          // approved from here" above a live Approve that resumed the whole
          // batch with no per-call decisions, executing calls nobody saw.
          disabled={
            isSubmitting ||
            pauseDetailsPending ||
            pauseDetailsError ||
            explicitReviewMissing ||
            approvalBlocked ||
            toolCallsMissing
          }
          // Per-call review is itself the confirmation for a multi-call batch, so
          // its submit goes straight through; everything else confirms first.
          onClick={() => (perCallReview ? handleSubmit("APPROVED") : setConfirmAction("APPROVED"))}
          className="inline-flex items-center gap-1.5 rounded-lg bg-primary px-4 py-2 text-sm font-medium text-primary-foreground transition-colors hover:bg-primary/90 disabled:opacity-50 disabled:cursor-not-allowed"
          data-testid="approve-button"
        >
          <CheckCircle2 className="h-4 w-4" aria-hidden="true" />
          {perCallReview
            ? t("hitl.submitDecisions", "Submit decisions")
            : hasEdit
              ? t("hitlReview.approveEdited", "Approve with edits")
              : t("hitl.approve", "Approve")}
        </button>
        <button
          type="button"
          disabled={isSubmitting}
          onClick={() => setConfirmAction("REJECTED")}
          className="inline-flex items-center gap-1.5 rounded-lg bg-destructive px-4 py-2 text-sm font-medium text-destructive-foreground transition-colors hover:bg-destructive/90 disabled:opacity-50 disabled:cursor-not-allowed"
          data-testid="reject-button"
        >
          <XCircle className="h-4 w-4" aria-hidden="true" />
          {t("hitl.reject", "Reject")}
        </button>
        {onCancel && (
          <button
            type="button"
            disabled={isSubmitting}
            onClick={() => setConfirmAction("CANCEL")}
            className="inline-flex items-center gap-1.5 rounded-lg border border-border bg-background px-4 py-2 text-sm font-medium text-muted-foreground transition-colors hover:bg-muted hover:text-foreground disabled:opacity-50 disabled:cursor-not-allowed"
            data-testid="cancel-button"
          >
            {t("hitl.cancel", "Cancel")}
          </button>
        )}
      </RowActions>

      {/* Confirmation gate — no destructive HITL action fires on a single click. */}
      {confirmDialog && (
        <AlertDialog
          open={confirmAction !== null}
          onOpenChange={(open) => {
            if (!open) setConfirmAction(null);
          }}
          title={confirmDialog.title}
          description={confirmDialog.description}
          confirmLabel={confirmDialog.confirmLabel}
          cancelLabel={t("hitl.confirmDismiss", "Go back")}
          variant={confirmDialog.variant}
          onConfirm={runConfirmedAction}
        />
      )}
    </div>
  );
}

/** A single gated tool call inside a TOOL_CALL pause — shows the redacted
 *  arguments and gate reason so a reviewer sees exactly what they are approving,
 *  with per-call APPROVE/REJECT and optional argument amendment. */
function ToolCallRow({
  call,
  state,
  awaitingDecision,
  hideVerdict,
  outcomeUnknown,
  extra,
  onToggle,
  onToggleAmend,
  onAmendChange,
}: {
  call: PendingToolCallView;
  state: CallState;
  /** Explicit per-call review is on and this call has no verdict yet. */
  awaitingDecision?: boolean;
  /** Single gated call under explicit review: the batch Approve is the verdict. */
  hideVerdict?: boolean;
  outcomeUnknown: boolean;
  /** Optional caller-supplied content rendered above the arguments block —
   *  see `ApprovalBannerProps.renderCallExtra`. */
  extra?: ReactNode;
  onToggle: (verdict: HitlVerdict) => void;
  onToggleAmend: () => void;
  onAmendChange: (amend: string) => void;
}) {
  const { t } = useTranslation();
  // DISPLAY ONLY — the amend flow and the decision payload read `call.arguments`.
  const formattedArguments = useMemo(
    () => formatToolArguments(call.arguments ?? "", call.argsTruncated),
    [call.arguments, call.argsTruncated],
  );
  const argumentFields = useMemo(
    () => toolArgumentFields(parseToolArgumentsForDisplay(call.arguments, call.argsTruncated)),
    [call.arguments, call.argsTruncated],
  );
  // Fields (label/value rows) when the arguments are a JSON object, the
  // formatted JSON when it reads differently from the raw text, and always the
  // exact raw text — the one the decision is made on.
  const views: ArgsView[] = [
    ...(argumentFields ? (["fields"] as const) : []),
    ...(formattedArguments !== call.arguments ? (["formatted"] as const) : []),
    "raw",
  ];
  const [chosenView, setView] = useState<ArgsView | null>(null);
  const view: ArgsView = chosenView && views.includes(chosenView) ? chosenView : views[0]!;
  const toolLabel = humanizeToolName(call.toolName) || call.toolName;
  const viewLabel: Record<ArgsView, string> = {
    fields: t("hitl.argsViewFields", "Fields"),
    formatted: t("hitl.argsViewJson", "JSON"),
    raw: t("hitl.argsViewRaw", "Raw"),
  };
  return (
    <div
      className={cn(
        "rounded-lg border p-3",
        // An undecided call is the thing standing between the approver and the
        // Approve button, so it is the thing that should catch the eye. Decided
        // rows fall back to the neutral card.
        awaitingDecision
          ? "border-warn-500/40 bg-warn-500/[0.04]"
          : "border-border bg-background/50",
      )}
      data-testid={`tool-call-${call.callId}`}
      data-awaiting={awaitingDecision ? "true" : undefined}
    >
      <div className="mb-1.5 flex items-start justify-between gap-2">
        <div className="min-w-0">
          <div className="flex flex-wrap items-center gap-1.5">
            <Wrench className="h-3.5 w-3.5 text-warn-500" aria-hidden="true" />
            <span className="text-sm font-medium text-foreground" data-testid={`tool-label-${call.callId}`}>
              {showHiddenCharacters(toolLabel)}
            </span>
            {/* The exact name stays visible: it is what the gate patterns and the
                audit trail name, and two tools can humanise alike. */}
            {toolLabel !== call.toolName && (
              <span className="font-mono text-[11px] text-muted-foreground" data-testid={`tool-name-${call.callId}`}>
                {showHiddenCharacters(call.toolName)}
              </span>
            )}
            {call.source && (
              <span className="rounded bg-muted px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground">
                {call.source}
              </span>
            )}
            {call.gateReason && (
              <span className="rounded bg-warn-500/10 px-1.5 py-0.5 text-[10px] font-medium text-warn-600" title={t("hitl.gateReason", "Matched pattern")}>
                {call.gateReason}
              </span>
            )}
            {call.argsTruncated && (
              <span
                className="rounded bg-destructive/10 px-1.5 py-0.5 text-[10px] font-medium text-destructive"
                data-testid={`tool-args-badge-${call.callId}`}
              >
                {call.argsNotShownReason === "NOT_ONE_JSON_OBJECT"
                  ? t("hitl.argsNotReliable", "not shown reliably")
                  : t("hitl.argsTruncated", "arguments truncated")}
              </span>
            )}
            {outcomeUnknown && (
              <span className="inline-flex items-center gap-0.5 rounded bg-destructive/10 px-1.5 py-0.5 text-[10px] font-medium text-destructive">
                <ShieldAlert className="h-3 w-3" aria-hidden="true" />
                {t("hitl.outcomeUnknownShort", "outcome unknown")}
              </span>
            )}
          </div>
        </div>
        {!hideVerdict && (
        <div className="flex shrink-0 gap-1">
          <button
            type="button"
            aria-pressed={state.verdict === "APPROVED"}
            aria-label={`${t("hitl.approve", "Approve")} — ${toolLabel}`}
            onClick={() => onToggle("APPROVED")}
            // Undecided reads as an OUTLINED control, not flat muted-on-muted:
            // these were being mistaken for disabled labels, which made a
            // withheld batch-Approve look like a broken button rather than an
            // unfinished review.
            className={cn(
              "rounded-md border px-2.5 py-1 text-xs transition-colors",
              state.verdict === "APPROVED"
                ? "border-emerald-500/40 bg-emerald-500/20 font-medium text-emerald-600"
                : "border-border bg-background text-foreground hover:border-emerald-500/40 hover:bg-emerald-500/10 hover:text-emerald-600",
            )}
            data-testid={`tool-approve-${call.callId}`}
          >
            {t("hitl.approve", "Approve")}
          </button>
          <button
            type="button"
            aria-pressed={state.verdict === "REJECTED"}
            aria-label={`${t("hitl.reject", "Reject")} — ${toolLabel}`}
            onClick={() => onToggle("REJECTED")}
            className={cn(
              "rounded-md border px-2.5 py-1 text-xs transition-colors",
              state.verdict === "REJECTED"
                ? "border-destructive/40 bg-destructive/20 font-medium text-destructive"
                : "border-border bg-background text-foreground hover:border-destructive/40 hover:bg-destructive/10 hover:text-destructive",
            )}
            data-testid={`tool-reject-${call.callId}`}
          >
            {t("hitl.reject", "Reject")}
          </button>
        </div>
        )}
      </div>
      {extra}
      {call.mandatorySummary && (
        <p className="mb-1.5 break-words text-xs text-foreground" data-testid={`tool-mandatory-${call.callId}`}>
          {call.mandatorySummary}
        </p>
      )}
      {call.arguments && (
        <div className="min-w-0">
          {views.length > 1 && (
            <div
              className="mb-1 flex justify-end gap-1"
              role="group"
              aria-label={t("hitl.argsViewLabel", "Show arguments as")}
              data-testid={`tool-args-views-${call.callId}`}
              data-view={view}
            >
              {views.map((v) => (
                <button
                  key={v}
                  type="button"
                  aria-pressed={view === v}
                  onClick={() => setView(v)}
                  className={cn(
                    "rounded border px-1.5 py-0.5 text-[10px] font-medium transition-colors",
                    view === v
                      ? "border-primary/40 bg-primary/10 text-foreground"
                      : "border-border text-muted-foreground hover:text-foreground",
                  )}
                  data-testid={`tool-args-view-${v}-${call.callId}`}
                >
                  {viewLabel[v]}
                </button>
              ))}
            </div>
          )}
          {view === "fields" && argumentFields ? (
            <ToolArgumentFields
              fields={argumentFields}
              className="max-h-96 overflow-auto rounded bg-muted/60 p-2"
              testId={`tool-args-fields-${call.callId}`}
            />
          ) : (
            <pre
              className="max-h-96 max-w-full overflow-auto whitespace-pre-wrap break-words rounded bg-muted/60 p-2 text-[11px] leading-relaxed text-foreground [overflow-wrap:anywhere]"
              data-testid={`tool-args-${call.callId}`}
            >
              {showHiddenCharacters(view === "raw" ? call.arguments : formattedArguments)}
            </pre>
          )}
        </div>
      )}
      {call.argsTruncated && (
        <p className="mt-1.5 text-[11px] text-destructive" data-testid={`tool-args-not-shown-${call.callId}`}>
          {call.argsNotShownReason === "NOT_ONE_JSON_OBJECT"
            ? t(
                "hitl.argsMalformedHint",
                "This call will not run, even if you approve it: its arguments are not one clean JSON object, so what you read here may differ from what the tool would receive. Reject it and ask the agent to try again.",
              )
            : t(
                "hitl.argsTooLargeHint",
                "This call will not run, even if you approve it: its arguments are too large to show in full. Reject it and ask for smaller steps.",
              )}
        </p>
      )}
      {/* The server refuses amended arguments on a mandatory call. */}
      {!call.argsTruncated && !call.mandatoryReasonCode && (
        <div className="mt-1.5">
          <button
            type="button"
            onClick={onToggleAmend}
            className="inline-flex items-center gap-1 text-[11px] text-muted-foreground hover:text-foreground transition-colors"
            data-testid={`tool-amend-toggle-${call.callId}`}
          >
            <Pencil className="h-3 w-3" aria-hidden="true" />
            {t("hitl.amendArguments", "Amend arguments (optional)")}
          </button>
          {state.showAmend && (
            <textarea
              value={state.amend ?? ""}
              onChange={(e) => onAmendChange(e.target.value)}
              aria-label={t("hitl.amendArguments", "Amend arguments (optional)")}
              placeholder={t("hitl.amendPlaceholder", 'Full replacement JSON object, e.g. {"to":"ops@acme.com"}. Leave blank to keep original.')}
              className="mt-1 w-full resize-none rounded-lg border border-border bg-background px-2 py-1.5 font-mono text-[11px] focus:outline-none focus:ring-2 focus:ring-ring"
              rows={3}
              // Cap at the byte budget (chars ≤ bytes in UTF-8) so the input can't
              // hold far more than the backend accepts; submit still does the exact
              // byte check (amendTooLarge) for multi-byte content.
              maxLength={AMENDED_ARGS_MAX_BYTES}
              data-testid={`tool-amend-${call.callId}`}
            />
          )}
        </div>
      )}
    </div>
  );
}
