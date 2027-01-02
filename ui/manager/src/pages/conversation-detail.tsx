import { useEffect, useMemo, useState } from "react";
import { useTranslation } from "react-i18next";
import { useParams, useSearchParams, Link, useLocation } from "react-router-dom";
import {
  ArrowLeft,
  MessageSquare,
  RefreshCw,
  AlertCircle,
  Settings,
  User,
  Bot,
  ChevronDown,
  ChevronUp,
  Trash2,
  Circle,
  CheckCircle2,
  Clock,
  AlertTriangle,
  Zap,
  Code,
  MessageCircle,
  Download,
  Search,
  Hand,
  Info,
} from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import { toast } from "sonner";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { AttachmentsSection } from "@/components/conversations/attachments-section";
import {
  useSimpleConversation,
  useDeleteConversation,
} from "@/hooks/use-conversations";
import type {
  ConversationState,
  ConversationOutput,
  SimpleConversationStep,
} from "@eddi/app-kit/lib/api/conversations";
import {
  extractInput,
  extractOutput,
  extractActions,
  displayUserInput,
  extractAgentSwitch,
  extractAgentVersion,
  extractTaskErrors,
  END_REASON_AGENT_VERSION_RETIRED,
} from "@eddi/app-kit/lib/api/conversations";
import { exportableMarkdown } from "@eddi/conversation/export-markdown";
import { AgentSwitchNotice } from "@eddi/app-kit/components/conversations/agent-switch-notice";
import { useNavigate } from "react-router-dom";
import { ApprovalCard } from "@/components/hitl/approval-card";
import { RequestPreview } from "@/components/operator/request-preview";
import { findBlockedCalls } from "@/lib/operator/blocked-calls";
import {
  useResumeConversation,
  useCancelConversation,
  useApprovalStatus,
} from "@eddi/app-kit/hooks/use-hitl";
import type { DecisionReview, HitlVerdict, ToolCallDecision, PendingToolCallView } from "@eddi/app-kit/lib/api/hitl";
import { showHiddenCharacters } from "@eddi/app-kit/lib/visible-text";
import { isPauseChanged, shownPauseOf } from "@eddi/app-kit/lib/hitl-pause-binding";
import { ConversationRatingPanel, StepRatingBadge } from "@/components/feedback/conversation-rating-panel";
import { useConversationRatings } from "@/hooks/use-ratings";
import type { RatingRow } from "@eddi/app-kit/lib/api/ratings";

/** Same redacted-preview render prop the approvals inbox uses. */
function renderCallExtra(call: PendingToolCallView) {
  if (!call.requestPreview) return null;
  return <RequestPreview preview={call.requestPreview} pinned={call.requestPinned} callId={call.callId} />;
}

// Status icons — labels resolved via i18n in component
const stateIcons: Record<
  ConversationState,
  { icon: typeof Circle; color: string; bg: string }
> = {
  READY: { icon: Circle, color: "text-emerald-500", bg: "bg-emerald-500/10" },
  IN_PROGRESS: { icon: Clock, color: "text-warn-500", bg: "bg-warn-500/10" },
  ERROR: { icon: AlertTriangle, color: "text-destructive", bg: "bg-destructive/10" },
  ENDED: { icon: CheckCircle2, color: "text-muted-foreground", bg: "bg-muted" },
  EXECUTION_INTERRUPTED: { icon: AlertTriangle, color: "text-warn-500", bg: "bg-warn-500/10" },
  AWAITING_HUMAN: { icon: Hand, color: "text-orange-500", bg: "bg-orange-500/10" },
};

export function ConversationDetailPage() {
  const { id } = useParams<{ id: string }>();
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [showDeleteDialog, setShowDeleteDialog] = useState(false);
  const [deletePermanent, setDeletePermanent] = useState(false);
  const [searchQuery, setSearchQuery] = useState("");
  const listPath = useListPath();

  // i18n labels
  const stateLabels: Record<ConversationState, string> = {
    READY: t("conversations.stateActive", "Active"),
    IN_PROGRESS: t("conversations.stateInProgress", "In Progress"),
    ERROR: t("status.error", "Error"),
    ENDED: t("conversations.stateEnded", "Ended"),
    EXECUTION_INTERRUPTED: t("conversations.stateInterrupted", "Interrupted"),
    AWAITING_HUMAN: t("hitl.awaitingHuman", "Awaiting Human"),
  };

  const deleteMutation = useDeleteConversation();
  const resumeMutation = useResumeConversation();
  const cancelMutation = useCancelConversation();

  const { data: conversation, isLoading, isError, refetch } =
    useSimpleConversation(id!, true, false, true);

  // Ratings of this conversation, for a caller the rating list admits (an
  // administrator, or an editor holding EDIT on the agent); anyone else gets
  // nothing, quietly — the transcript does not depend on it.
  const { data: ratingPage } = useConversationRatings(id, conversation?.agentId, !!conversation);
  const ratingRows = ratingPage?.ratings ?? [];
  const stepRatings = new Map<number, RatingRow>(
    ratingRows.filter((r) => r.kind === "message").map((r) => [r.stepIndex, r]),
  );

  // Structured pause details (incl. TOOL_CALL per-call tool names + redacted
  // arguments) — fetched only while the conversation is actually paused.
  const {
    data: approvalStatus,
    detailsPending: approvalStatusLoading,
    detailsError: approvalStatusError,
    retry: retryApprovalStatus,
  } = useApprovalStatus(
    id,
    conversation?.conversationState === "AWAITING_HUMAN",
    // Keyed by the pause instance so a later pause of the same conversation
    // never renders this pause's cached calls — see useApprovalStatus.
    conversation?.hitlPausedAt,
    // The same verify-the-pause rule every approval surface uses: a response that
    // does not describe THIS pause is withheld and re-polled, never rendered.
    { verifyPause: true },
  );

  // Arriving from a "Review" link the moment a turn paused: the stream announces
  // the pause before it is stored, so this page can read "not paused" for a second
  // or two. Re-read briefly (up to 10 s) rather than show nothing to decide.
  const [searchParams] = useSearchParams();
  const arrivedForPause = searchParams.get("awaiting") === "1";
  const [waitExpired, setWaitExpired] = useState(false);
  useEffect(() => {
    if (!arrivedForPause) return;
    const timer = setTimeout(() => setWaitExpired(true), 10_000);
    return () => clearTimeout(timer);
  }, [arrivedForPause]);
  const liveState = conversation?.conversationState;
  const waitingForPause =
    arrivedForPause &&
    !waitExpired &&
    (liveState === "READY" || liveState === "IN_PROGRESS");
  useEffect(() => {
    if (!waitingForPause) return;
    const timer = setInterval(() => void refetch(), 1000);
    return () => clearInterval(timer);
  }, [waitingForPause, refetch]);

  const blockedCalls = useMemo(() => {
    const details = approvalStatus?.pauseDetails;
    const pending = details?.type === "TOOL_CALL" ? details.calls : undefined;
    // The conversation's OWN agent, not the separately-fetched operator id: the
    // operator-config read is admin/editor-only, so keying on it would leave
    // this guard silently inert for an eddi-approver. See `blocked-calls.ts`.
    return findBlockedCalls(pending, conversation?.agentId, id, t);
  }, [approvalStatus, conversation?.agentId, id, t]);

  function handleDelete() {
    deleteMutation.mutate(
      { id: id!, permanent: deletePermanent },
      {
        onSuccess: () => {
          toast.success(
            deletePermanent
              ? t("conversations.permanentDeleteSuccess", "Permanently deleted")
              : t("conversations.softDeleteSuccess", "Conversation deleted")
          );
          navigate(listPath);
        },
        onError: (err) => toast.error(getErrorMessage(err)),
        // Closed when the delete has finished, not when it was asked for: the
        // dialog going away at once left a second click free to ask again (a 404).
        onSettled: () => {
          setShowDeleteDialog(false);
          setDeletePermanent(false);
        },
      }
    );
  }

  function handleExportMarkdown() {
    if (!conversation) return;
    const lines: string[] = [
      `# Conversation ${id}`,
      `**Agent**: ${conversation.agentId} v${conversation.agentVersion}`,
      `**State**: ${conversation.conversationState}`,
      `**Steps**: ${conversation.conversationSteps?.length ?? 0}`,
      "",
    ];
    conversation.conversationSteps?.forEach((step, i) => {
      const input = displayUserInput(extractInput(step));
      const output = extractOutput(conversation.conversationOutputs?.[i]);
      // A step's timestamp: its own, else the earliest data entry's.
      const stamp =
        step.timestamp ??
        step.conversationStep?.find((d) => d.timestamp)?.timestamp;
      const when = stamp ? ` _(${stamp})_` : "";
      if (input) lines.push(`**User**${when}: ${input}`, "");
      if (output) lines.push(`**Agent**${when}: ${output}`, "");
    });
    // Pictures as links, HTML as text: other viewers load them on opening the file.
    const blob = new Blob([exportableMarkdown(lines.join("\n"))], { type: "text/markdown" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `conversation-${id?.slice(0, 8)}.md`;
    a.click();
    URL.revokeObjectURL(url);
  }

  if (isLoading) {
    return (
      <div className="flex items-center justify-center py-20" data-testid="conversation-loading">
        <RefreshCw className="h-8 w-8 animate-spin text-primary" />
      </div>
    );
  }

  if (isError || !conversation) {
    return (
      <div className="space-y-4">
        <BackLink />
        <div className="flex flex-col items-center justify-center rounded-xl border border-destructive/30 bg-destructive/5 py-16">
          <AlertCircle className="h-12 w-12 text-destructive" />
          <p className="mt-4 text-lg font-medium text-destructive">
            {t("common.error")}
          </p>
          <button
            onClick={() => refetch()}
            className="mt-4 rounded-lg bg-destructive/10 px-4 py-2 text-sm font-medium text-destructive hover:bg-destructive/20"
          >
            {t("common.retry")}
          </button>
        </div>
      </div>
    );
  }

  const state = conversation.conversationState || "READY";
  const config = stateIcons[state];
  const StateIcon = config.icon;
  const stateLabel = stateLabels[state];
  const stepCount = conversation.conversationSteps?.length ?? 0;
  const stepMatches = (step: SimpleConversationStep, index: number) => {
    if (!searchQuery) return true;
    const q = searchQuery.toLowerCase();
    const input = extractInput(step)?.toLowerCase() ?? "";
    const output = extractOutput(conversation.conversationOutputs?.[index])?.toLowerCase() ?? "";
    return input.includes(q) || output.includes(q);
  };
  const matchCount = searchQuery
    ? (conversation.conversationSteps ?? []).filter(stepMatches).length
    : stepCount;

  return (
    <div className="space-y-6">
      {/* Header */}
      <div className="flex flex-col gap-4 sm:flex-row sm:items-start sm:justify-between">
        <div className="space-y-2">
          <BackLink />
          <h1 className="flex items-center gap-2 text-3xl font-bold text-foreground">
            <MessageSquare className="h-8 w-8 text-primary" />
            {t("conversationDetail.title", "Conversation")}
          </h1>
          <p className="font-mono text-sm text-muted-foreground">
            ID: {id}
          </p>
        </div>

        {/* Meta + Actions */}
        <div className="flex flex-wrap items-center gap-2">
          {/* State badge */}
          <span
            className={cn(
              "inline-flex items-center gap-1.5 rounded-full px-3 py-1.5 text-sm font-medium",
              config.bg,
              config.color
            )}
          >
            <StateIcon className="h-4 w-4" />
            {stateLabel}
          </span>

          {/* Agent info */}
          <span className="rounded-full bg-secondary px-3 py-1.5 text-sm font-medium text-secondary-foreground">
            {conversation.agentId} v{conversation.agentVersion}
          </span>

          {conversation.userId && (
            <span
              className="inline-flex max-w-full items-center gap-1.5 rounded-full bg-secondary px-3 py-1.5 text-sm font-medium text-secondary-foreground"
              data-testid="conversation-user"
            >
              <User className="h-4 w-4 shrink-0" aria-hidden="true" />
              <span className="min-w-0 break-all">
                {t("hitl.conversationUser", "User: {{user}}", { user: showHiddenCharacters(conversation.userId) })}
              </span>
            </span>
          )}

          {/* Step count */}
          <span className="rounded-full bg-primary/10 px-3 py-1.5 text-sm font-medium text-primary">
            {stepCount} {t("conversationDetail.steps", "steps")}
          </span>

          {/* Delete */}
          <button
            onClick={() => setShowDeleteDialog(true)}
            className="rounded-lg bg-destructive/10 px-4 py-2 text-sm font-medium text-destructive hover:bg-destructive/20 transition-colors"
            data-testid="delete-conversation-btn"
            aria-label={t("conversations.deleteConversation", "Delete conversation")}
          >
            <Trash2 className="h-4 w-4" aria-hidden="true" />
          </button>

          {/* Continue in Chat */}
          {(state === "READY" || state === "IN_PROGRESS") && (
            <button
              onClick={() => navigate(`/manage/chat?agentId=${conversation.agentId}&conversationId=${id}`)}
              className="inline-flex items-center gap-1.5 rounded-lg bg-primary/10 px-4 py-2 text-sm font-medium text-primary hover:bg-primary/20 transition-colors"
              data-testid="continue-in-chat"
            >
              <MessageCircle className="h-4 w-4" />
              {t("conversationDetail.continueChat", "Continue in Chat")}
            </button>
          )}

          {/* Export as Markdown */}
          <button
            onClick={() => handleExportMarkdown()}
            className="inline-flex items-center gap-1.5 rounded-lg bg-secondary px-4 py-2 text-sm font-medium text-secondary-foreground hover:bg-secondary/80 transition-colors"
            data-testid="export-md"
          >
            <Download className="h-4 w-4" />
            {t("conversationDetail.exportMd", "Export")}
          </button>
        </div>
      </div>

      {/* Why it ended, when the backend recorded a reason */}
      {state === "ENDED" && conversation.endReason === END_REASON_AGENT_VERSION_RETIRED && (
        <div
          role="status"
          className="flex items-center gap-2 rounded-lg border border-border bg-muted/40 px-4 py-3 text-sm text-foreground"
          data-testid="end-reason-retired"
        >
          <Info className="h-4 w-4 shrink-0 text-muted-foreground" aria-hidden="true" />
          {t("conversationDetail.endReasonRetired", "Ended: the agent version was retired")}
        </div>
      )}

      {waitingForPause && (
        <div
          role="status"
          className="flex items-center gap-2 rounded-lg border border-warn-500/30 bg-warn-500/5 px-4 py-3 text-sm text-muted-foreground"
          data-testid="awaiting-pause-notice"
        >
          <Clock className="h-4 w-4 shrink-0 animate-pulse text-warn-500" aria-hidden="true" />
          {t("conversationDetail.waitingForPause", "Waiting for the pause to be saved…")}
        </div>
      )}

      {/* Why the conversation is in ERROR: the failed tasks' own messages. The badge
          alone said that something failed and nothing about what. */}
      {state === "ERROR" && (
        <TaskErrorsNotice outputs={conversation.conversationOutputs} />
      )}

      {/* HITL Approval Banner */}
      {state === "AWAITING_HUMAN" && (
        /* Pause metadata comes from approval-status, not the conversation: this
           page reads the SIMPLE snapshot, which carries only hitlPausedAt and
           hitlPauseType — never the reason or the timeout fields, whatever the TS
           type claims. Reading them off `conversation` yielded undefined, so the
           countdown in ApprovalBanner never rendered for a 1:1 pause and the
           reason was blank. `conversation` stays as the fallback for pausedAt,
           which it genuinely does carry. */
        <ApprovalCard
          surface="regular"
          conversationUser={conversation.userId ?? null}
          cardKey={`${id}:${conversation.hitlPausedAt ?? ""}`}
          // The decision is in flight, or went through and the page has not yet
          // refetched the resumed state.
          isResolving={resumeMutation.isPending || resumeMutation.isSuccess}
          expectToolCall={conversation.hitlPauseType === "TOOL_CALL"}
          // approval-status only: the conversation snapshot never carried a
          // reason (the fallback read a phantom TS field, undefined always).
          pauseReason={approvalStatus?.pauseReason}
          pausedAt={approvalStatus?.pausedAt ?? conversation.hitlPausedAt}
          timeoutPolicy={approvalStatus?.timeoutPolicy}
          approvalTimeout={approvalStatus?.approvalTimeout}
          pauseDetails={approvalStatus?.pauseDetails ?? null}
          approvalContext={approvalStatus?.approvalContext ?? null}
          // The query's own flags rather than `!approvalStatus` — see the same
          // change in approvals.tsx. All three approval surfaces derive this
          // identically now, so the same pause can no longer be approvable on
          // one and permanently blocked on another.
          pauseDetailsPending={approvalStatusLoading}
          pauseDetailsError={approvalStatusError}
          onRetryPauseDetails={() => void retryApprovalStatus()}
          isSubmitting={resumeMutation.isPending || cancelMutation.isPending}
          // The THIRD approval surface, and the one an admin reaches by clicking
          // a conversation id in the approvals inbox — the natural "let me see
          // the context first" move. Without these it silently offered a WEAKER
          // decision than the row it was reached from: a self-targeting operator
          // write with Approve still enabled, no per-call review requirement,
          // and no server-verified request preview.
          blockedCalls={blockedCalls}
          // Every conversation: strictly more information about what a gated
          // call actually sends. No approver is worse off for seeing it.
          renderCallExtra={renderCallExtra}
          // Unconditional, matching the approvals inbox and the operator chat.
          // It used to be scoped to operator conversations, keyed on the
          // operator config's agentId — but that read is admin/editor-only, so
          // for an eddi-approver it 403s, the flag silently resolves false, and
          // the ONE role whose whole job is approving got the weakest review
          // contract of the three surfaces. That is the same inertness the
          // blockedCalls memo below documents and avoids. Requiring a verdict
          // per gated call is right for any multi-call batch anyway, whichever
          // agent raised it — which is why the other two surfaces never
          // conditioned it.
          requireExplicitPerCall
          onDecide={(
            verdict: HitlVerdict,
            note?: string,
            _taskApprovals?: Record<string, string>,
            toolDecisions?: Record<string, ToolCallDecision>,
            review?: DecisionReview,
          ) => {
            resumeMutation.mutate(
              {
                conversationId: id!,
                decision: { verdict, note, toolDecisions, ...review },
                // Bound to the pause this banner rendered, so a decision cannot
                // land on a later pause of the same conversation unseen.
                shown: approvalStatus
                  ? shownPauseOf(approvalStatus)
                  : { pausedAt: conversation.hitlPausedAt ?? null },
              },
              {
                onSuccess: () => {
                  toast.success(verdict === "APPROVED"
                    ? t("hitl.approved", "Approved")
                    : t("hitl.rejected", "Rejected"));
                  refetch();
                },
                onError: (err) => {
                  if (isPauseChanged(err)) {
                    toast.error(t(
                      "hitl.pauseChanged",
                      "This request changed since you opened it — nothing was decided. Review it again.",
                    ));
                    refetch();
                    return;
                  }
                  toast.error(getErrorMessage(err));
                },
              }
            );
          }}
          onCancel={() => {
            cancelMutation.mutate(id!, {
              onSuccess: () => {
                toast.success(t("hitl.cancelled", "Cancelled"));
                refetch();
              },
              onError: (err) => toast.error(getErrorMessage(err)),
            });
          }}
        />
      )}

      {/* Conversation Properties */}
      {conversation.conversationProperties &&
        Object.keys(conversation.conversationProperties).length > 0 && (
          <PropertiesSection
            properties={conversation.conversationProperties}
          />
        )}

      {/* Attachments the conversation owns (browse / download / delete) */}
      {id && (
        <section className="rounded-xl border bg-card p-5 shadow-sm">
          <AttachmentsSection conversationId={id} />
        </section>
      )}

      {ratingRows.length > 0 && <ConversationRatingPanel rows={ratingRows} />}

      {/* Chat-style conversation */}
      <section className="rounded-xl border bg-card shadow-sm" data-testid="conversation-chat">
        <div className="flex items-center gap-2 border-b border-border p-5">
          <MessageSquare className="h-5 w-5 text-primary" />
          <h2 className="text-lg font-semibold text-foreground">
            {t("conversationDetail.chatLog", "Chat Log")}
          </h2>
          <span className="rounded-full bg-primary/10 px-2 py-0.5 text-xs font-medium text-primary">
            {stepCount}
          </span>
          <div className="ms-auto">
            <div className="relative">
              <Search className="absolute start-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-muted-foreground" />
              <input
                type="text"
                value={searchQuery}
                onChange={(e) => setSearchQuery(e.target.value)}
                placeholder={t("conversationDetail.searchTranscript", "Search…")}
                className="h-8 w-48 rounded-lg border border-input bg-background ps-8 pe-3 text-xs placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-primary"
                aria-label={t("conversationDetail.searchTranscriptLabel", "Search the transcript")}
                data-testid="transcript-search"
              />
              {searchQuery.trim() && (
                <span className="sr-only" role="status" data-testid="transcript-match-count">
                  {t("conversationDetail.matchCount", {
                    matches: matchCount,
                    defaultValue: "Matching steps: {{matches}}",
                  })}
                </span>
              )}
            </div>
          </div>
        </div>

        <div className="p-4 sm:p-6 space-y-1">
          {stepCount === 0 && (
            <div className="flex flex-col items-center justify-center py-12 text-muted-foreground">
              <MessageSquare className="h-10 w-10 opacity-50" />
              <p className="mt-3 text-sm">
                {t(
                  "conversationDetail.noSteps",
                  "No conversation steps recorded"
                )}
              </p>
            </div>
          )}

          {conversation.conversationSteps?.map((step, index) => {
            // Filter by search query
            if (!stepMatches(step, index)) return null;
            return (
              <ChatBubbleStep
                key={index}
                step={step}
                conversationOutput={conversation.conversationOutputs?.[index]}
                stepNumber={index + 1}
                isLast={index === stepCount - 1}
                highlight={searchQuery}
                stepRating={stepRatings.get(index)}
              />
            );
          })}
        </div>
      </section>

      {/* Delete confirmation dialog */}
      <AlertDialog
        open={showDeleteDialog}
        onOpenChange={(open) => {
          setShowDeleteDialog(open);
          if (!open) setDeletePermanent(false);
        }}
        title={t("conversations.confirmDelete", "Delete Conversation")}
        description={t(
          "conversations.confirmDeleteSoft",
          "By default this is a soft delete — the conversation is hidden from listings but its stored data is kept on the server."
        )}
        confirmLabel={
          deletePermanent
            ? t("conversations.deletePermanentAction", "Delete permanently")
            : t("common.delete")
        }
        cancelLabel={t("common.cancel")}
        onConfirm={handleDelete}
        isPending={deleteMutation.isPending}
      >
        <label className="flex cursor-pointer items-start gap-2 rounded-lg border border-border/60 bg-muted/30 p-3 text-sm">
          <input
            type="checkbox"
            className="mt-0.5 h-4 w-4 accent-destructive"
            checked={deletePermanent}
            onChange={(e) => setDeletePermanent(e.target.checked)}
            data-testid="delete-permanent-checkbox"
          />
          <span className="text-muted-foreground">
            {t(
              "conversations.deletePermanentLabel",
              "Permanently delete — also erases attachments, the memory snapshot and approval history. This cannot be undone."
            )}
          </span>
        </label>
      </AlertDialog>
    </div>
  );
}

/** The list the user came from (filters and page intact), when they came from
 *  the conversations list; otherwise the bare list. */
function useListPath(): string {
  const location = useLocation();
  const from = (location.state as { from?: unknown } | null)?.from;
  return typeof from === "string" && from.startsWith("/manage/conversations")
    ? from
    : "/manage/conversations";
}

/** The `taskErrors` each step's output carries, one line per failed task, newest step last. */
function TaskErrorsNotice({ outputs }: { outputs: ConversationOutput[] | undefined }) {
  const { t } = useTranslation();
  const failures = (outputs ?? [])
    .map((output, index) => ({ step: index + 1, text: extractTaskErrors(output) }))
    .filter((f): f is { step: number; text: string } => f.text !== null);
  return (
    <div
      role="alert"
      className="rounded-lg border border-destructive/30 bg-destructive/5 px-4 py-3 text-sm text-foreground"
      data-testid="conversation-error-notice"
    >
      <p className="flex items-center gap-2 font-medium text-destructive">
        <AlertTriangle className="h-4 w-4 shrink-0" aria-hidden="true" />
        {t("conversationDetail.errorTitle", "This conversation is in an error state")}
      </p>
      {failures.length === 0 ? (
        <p className="mt-1 text-xs text-muted-foreground" data-testid="conversation-error-no-detail">
          {t("conversationDetail.errorNoDetail", "The engine recorded no reason for it. The server log of the failing turn has the details.")}
        </p>
      ) : (
        <ul className="mt-1 space-y-1 text-xs text-muted-foreground">
          {failures.map((f) => (
            <li key={f.step} data-testid={`conversation-error-step-${f.step}`}>
              <span className="font-medium text-foreground">
                {t("conversationDetail.errorStep", "Step {{step}}", { step: f.step })}
              </span>
              {": "}
              <span className="whitespace-pre-wrap break-words">{f.text}</span>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

function BackLink() {
  const { t } = useTranslation();
  const listPath = useListPath();
  return (
    <Link
      to={listPath}
      className="inline-flex items-center gap-1 text-sm text-muted-foreground hover:text-foreground transition-colors"
    >
      <ArrowLeft className="h-4 w-4 rtl:rotate-180" />
      {t("conversationDetail.backToConversations", "Back to Conversations")}
    </Link>
  );
}

function HighlightText({ text, highlight }: { text: string; highlight?: string }) {
  if (!highlight || !highlight.trim()) return <>{text}</>;
  const regex = new RegExp(`(${highlight.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")})`, "gi");
  const parts = text.split(regex);
  return (
    <>
      {parts.map((part, i) =>
        regex.test(part) ? (
          <mark key={i} className="bg-ochre-300/60 dark:bg-ochre-500/40 rounded-sm px-0.5">
            {part}
          </mark>
        ) : (
          <span key={i}>{part}</span>
        ),
      )}
    </>
  );
}

function ChatBubbleStep({
  step,
  conversationOutput,
  stepNumber,
  isLast,
  highlight,
  stepRating,
}: {
  step: SimpleConversationStep;
  conversationOutput?: ConversationOutput;
  stepNumber: number;
  isLast: boolean;
  highlight?: string;
  /** The reply rating of this step, when there is one and the caller may see it. */
  stepRating?: RatingRow;
}) {
  const { t } = useTranslation();
  const [showRaw, setShowRaw] = useState(false);

  // Parse input/output/actions from the conversationStep key/value pairs
  const input = displayUserInput(extractInput(step));
  const output = extractOutput(conversationOutput);
  const actions = extractActions(step);
  // Version following: which agent version ran this step, and whether the
  // conversation moved to it on this step. Both absent on older steps.
  const agentVersion = extractAgentVersion(step);
  const agentSwitch = extractAgentSwitch(step);

  // Calculate processing time from timestamps of conversationStep data entries
  const processingTime = (() => {
    const timestamps = step.conversationStep
      ?.map((d) => d.timestamp ? new Date(d.timestamp).getTime() : 0)
      .filter((t) => t > 0);
    if (!timestamps || timestamps.length < 2) return null;
    const min = Math.min(...timestamps);
    const max = Math.max(...timestamps);
    const diffMs = max - min;
    if (diffMs < 1000) return `${diffMs}ms`;
    return `${(diffMs / 1000).toFixed(1)}s`;
  })();

  return (
    <div className={cn("space-y-3", !isLast && "pb-3")}>
      {agentSwitch && (
        <div className="flex justify-center">
          <AgentSwitchNotice from={agentSwitch.from} to={agentSwitch.to} />
        </div>
      )}

      {/* User message — right aligned */}
      {input && (
        <div className="flex justify-end">
          <div className="flex items-end gap-2 max-w-[80%] sm:max-w-[70%]">
            <div className="min-w-0 rounded-2xl rounded-be-md bg-primary px-4 py-2.5 text-primary-foreground shadow-sm break-words">
              <p dir="auto" className="text-sm whitespace-pre-wrap"><HighlightText text={input} highlight={highlight} /></p>
            </div>
            <div className="flex h-7 w-7 shrink-0 items-center justify-center rounded-full bg-primary/20">
              <User className="h-3.5 w-3.5 text-primary" />
            </div>
          </div>
        </div>
      )}

      {/* Actions — centered */}
      {actions.length > 0 && (
        <div className="flex justify-center">
          <div className="flex flex-wrap items-center justify-center gap-1">
            <Zap className="h-3 w-3 text-ochre-500" />
            {actions.map((action, i) => (
              <span
                key={i}
                className="rounded-md bg-ochre-500/10 px-2 py-0.5 text-[10px] font-medium text-ochre-600 dark:text-ochre-400"
              >
                {action}
              </span>
            ))}
          </div>
        </div>
      )}

      {/* Agent message — left aligned */}
      {output && (
        <div className="flex justify-start">
          <div className="flex items-end gap-2 max-w-[80%] sm:max-w-[70%]">
            <div className="flex h-7 w-7 shrink-0 items-center justify-center rounded-full bg-secondary">
              <Bot className="h-3.5 w-3.5 text-primary" />
            </div>
            <div className="min-w-0 rounded-2xl rounded-bs-md bg-secondary px-4 py-2.5 shadow-sm break-words">
              <p dir="auto" className="text-sm text-foreground whitespace-pre-wrap"><HighlightText text={output} highlight={highlight} /></p>
            </div>
          </div>
        </div>
      )}
      {stepRating && <StepRatingBadge row={stepRating} />}

      {/* Raw data toggle + processing time */}
      <div className="flex justify-center">
        <button
          onClick={() => setShowRaw(!showRaw)}
          className="inline-flex items-center gap-1.5 rounded-md px-2 py-1 text-[10px] text-muted-foreground hover:bg-secondary transition-colors"
          title={t("conversationDetail.rawData", "View raw data")}
        >
          <Code className="h-3 w-3" />
          {t("conversationDetail.step", "Step")} {stepNumber}
          {agentVersion !== null && (
            <span
              className="rounded bg-muted px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground"
              title={t("conversationDetail.stepAgentVersion", "Answered by agent version {{version}}", { version: agentVersion })}
              data-testid={`step-agent-version-${stepNumber}`}
            >
              v{agentVersion}
            </span>
          )}
          {processingTime && (
            <span className="inline-flex items-center gap-0.5 rounded bg-primary/10 px-1.5 py-0.5 text-[10px] font-medium text-primary">
              <Clock className="h-2.5 w-2.5" />
              {processingTime}
            </span>
          )}
          {showRaw ? (
            <ChevronUp className="h-3 w-3" />
          ) : (
            <ChevronDown className="h-3 w-3" />
          )}
        </button>
      </div>

      {showRaw && (
        <div className="mx-4 sm:mx-8 rounded-lg bg-secondary/50 p-3 border border-border overflow-x-auto">
          <pre
            className="text-xs leading-relaxed"
            data-testid={`step-raw-${stepNumber}`}
            dangerouslySetInnerHTML={{ __html: syntaxHighlightJson(JSON.stringify(step, null, 2)) }}
          />
        </div>
      )}

      {/* Divider between steps */}
      {!isLast && (
        <div className="border-b border-border/50" />
      )}
    </div>
  );
}

function PropertiesSection({
  properties,
}: {
  properties: Record<string, unknown>;
}) {
  const { t } = useTranslation();
  const [expanded, setExpanded] = useState(false);

  return (
    <section className="rounded-xl border bg-card shadow-sm">
      <button
        onClick={() => setExpanded(!expanded)}
        className="flex w-full items-center justify-between p-5 text-start"
      >
        <div className="flex items-center gap-2">
          <Settings className="h-5 w-5 text-muted-foreground" />
          <h2 className="text-lg font-semibold text-foreground">
            {t("conversationDetail.properties", "Conversation Properties")}
          </h2>
        </div>
        <span className="text-sm text-muted-foreground">
          {expanded ? "▲" : "▼"}
        </span>
      </button>
      {expanded && (
        <div className="border-t border-border p-5">
          <pre className="overflow-x-auto rounded-lg bg-secondary p-4 text-sm text-foreground" data-testid="properties-json">
            {JSON.stringify(properties, null, 2)}
          </pre>
        </div>
      )}
    </section>
  );
}

/** Simple JSON syntax highlighter using regex — returns HTML string.
 *
 * The output is injected via dangerouslySetInnerHTML, and `json` can contain
 * attacker-controlled conversation content (user input / agent output), so we
 * HTML-escape first — otherwise a string value like `<img src=x onerror=…>`
 * would execute as markup (stored XSS). `&` must be escaped before `<`/`>`. */
function syntaxHighlightJson(json: string): string {
  const escaped = json
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;");
  return escaped.replace(
    /("(\\u[\da-fA-F]{4}|\\[^u]|[^\\"])*"(\s*:)?|\b(true|false|null)\b|-?\d+(?:\.\d*)?(?:[eE][+-]?\d+)?)/g,
    (match) => {
      let cls = "color: var(--color-ochre-400)"; // number
      if (/^"/.test(match)) {
        if (/:$/.test(match)) {
          cls = "color: var(--color-primary)"; // key
        } else {
          cls = "color: var(--color-emerald-400)"; // string
        }
      } else if (/true|false/.test(match)) {
        cls = "color: var(--color-sky-400)"; // boolean
      } else if (/null/.test(match)) {
        cls = "color: var(--color-rose-400)"; // null
      }
      return `<span style="${cls}">${match}</span>`;
    }
  );
}
