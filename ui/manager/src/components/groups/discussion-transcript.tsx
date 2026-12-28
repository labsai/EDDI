import { toast } from "sonner";
import { copyToClipboard } from "@eddi/app-kit/lib/copy-to-clipboard";
import { useTranslation } from "react-i18next";
import { MessageSquareQuote, Copy, CheckCircle2, Code, ArrowRight, ArrowDown, ChevronDown, ChevronUp, Check } from "lucide-react";
import { useState, useRef, useEffect, useMemo, useCallback } from "react";
import { PhaseHeader } from "./phase-header";
import { ApprovalCard } from "@/components/hitl/approval-card";
import { HumanTurnBanner } from "@eddi/conversation/team";
import { DiscussionInsights } from "@eddi/conversation/team";
import { AgentResponseCard } from "./agent-response-card";
import { TaskBoard, PersistedTaskBoard } from "@eddi/conversation/team";
import { DecisionRecordCard } from "@eddi/conversation/team";
import { hasDisplayableDecision } from "@eddi/app-kit/lib/group-config";
import { isAgentFailurePlaceholder, parseTranscriptContent, safeFormatDate } from "@eddi/conversation/team";
import { AgentFailedNotice, DiscussionOutcomeNotice } from "@eddi/conversation/team";
import { isUnansweredOutcome } from "@eddi/core/groups";
import type { GroupConversation, TranscriptEntry, PhaseType, TranscriptEntryType, DiscussionStyle, TaskDefinition } from "@eddi/app-kit/lib/api/groups";
import { pendingHumanTask, pendingTurnTimeout, tieBreakOptions } from "@eddi/app-kit/lib/api/groups";
import type { HitlVerdict } from "@eddi/app-kit/lib/api/hitl";
import type { GroupStreamState } from "@eddi/app-kit/hooks/use-group-discussion-stream";
import { cn, formatUsd } from "@eddi/app-kit/lib/utils";
import { Badge } from "@eddi/ui";
import { Button } from "@eddi/ui";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { styleInfo as localizedStyleInfo } from "@eddi/conversation/team";
import { STYLE_THEME } from "./discussion-style-theme";
import { ConversationMarkdown } from "@eddi/conversation/i18next";

interface DiscussionTranscriptProps {
  conversation: GroupConversation | null;
  /** Live streaming state from SSE hook — takes priority over conversation */
  streamState?: GroupStreamState;
  isLoading?: boolean;
  /** Discussion style for visual theming */
  discussionStyle?: DiscussionStyle;
  /** Pre-configured tasks from group config (for TASK_FORCE style) */
  preConfiguredTasks?: TaskDefinition[];
  /**
   * Submit a HITL approve/reject decision for the paused discussion. Receives
   * the group conversation id so the parent can resume the right discussion.
   */
  onApprove?: (
    gcId: string,
    verdict: HitlVerdict,
    note?: string,
    taskApprovals?: Record<string, string>,
  ) => void;
  /** Cancel the paused/in-progress discussion. */
  onCancelDiscussion?: (gcId: string) => void;
  /** Whether an approve/reject/cancel decision is currently in-flight. */
  isDeciding?: boolean;
  /** Submit a HUMAN group member's turn (I6). Receives the group conversation id, the pending member id, and their response. */
  onSubmitHumanInput?: (gcId: string, memberId: string, content: string, choice?: string) => void;
  /** Whether a human-turn submission is currently in-flight. */
  isSubmittingHumanInput?: boolean;
  /** The group's `humanMemberConfig.turnTimeout` (I6), for the pending-turn countdown. */
  humanTurnTimeout?: string | null;
  /**
   * agentId → display name from the group's roster. The fallback for a live
   * stream, where no conversation document exists yet to carry
   * `memberDisplayNames` — without it a planned task named its assignee by id.
   */
  rosterDisplayNames?: Record<string, string>;
}

interface PhaseGroup {
  phaseIndex: number;
  phaseName: string;
  phaseType: PhaseType;
  entries: TranscriptEntry[];
}

/**
 * Infer PhaseType from TranscriptEntryType — used only to pick the phase
 * header's icon, from whichever entry opens the group.
 *
 * Several entry types have no PhaseType of their own because they are recorded
 * *inside* another phase rather than by one: DISSENT and ABSTAINED belong to the
 * SYNTHESIS phase that provoked them, CONVERGENCE to the repeating phase it
 * judged, BID to the EXECUTE phase its auction runs inside. They are mapped to
 * the phase they live in so a group that happens to open with one is not
 * mislabelled. The remaining unmapped types (FOLLOW_UP, and HUMAN_INPUT, which
 * is declared but never actually produced — a HUMAN member's turn is recorded
 * under the phase's own natural type instead) fall back to OPINION, and carry
 * their own `phaseName` from the backend — "Follow-up" for the follow-up
 * exchange — which is what the header actually shows.
 */
function entryTypeToPhaseType(type: TranscriptEntryType): PhaseType {
  const map: Partial<Record<TranscriptEntryType, PhaseType>> = {
    OPINION: "OPINION",
    CRITIQUE: "CRITIQUE",
    REVISION: "REVISION",
    CHALLENGE: "CHALLENGE",
    DEFENSE: "DEFENSE",
    ARGUMENT: "ARGUE",
    REBUTTAL: "REBUTTAL",
    SYNTHESIS: "SYNTHESIS",
    DISSENT: "SYNTHESIS",
    ABSTAINED: "SYNTHESIS",
    CONVERGENCE: "OPINION",
    PLAN: "PLAN",
    TASK_RESULT: "EXECUTE",
    VERIFICATION: "VERIFY",
    VOTE: "VOTE",
    PROPOSAL: "PROPOSAL",
    BARGAIN: "BARGAIN",
    RETRO: "RETRO",
    BID: "EXECUTE",
  };
  return map[type] || "OPINION";
}

function groupByPhase(entries: TranscriptEntry[]): PhaseGroup[] {
  const groups: PhaseGroup[] = [];
  let currentGroup: PhaseGroup | null = null;

  for (const entry of entries) {
    // Skip the user question — rendered separately
    if (entry.type === "QUESTION") continue;

    const phaseName = entry.phaseName || `Phase ${entry.phaseIndex}`;

    if (!currentGroup || currentGroup.phaseIndex !== entry.phaseIndex || currentGroup.phaseName !== phaseName) {
      currentGroup = {
        phaseIndex: entry.phaseIndex,
        phaseName,
        phaseType: entryTypeToPhaseType(entry.type),
        entries: [],
      };
      groups.push(currentGroup);
    }
    currentGroup.entries.push(entry);
  }

  return groups;
}

// State variants — labels resolved via i18n in component
const STATE_VARIANTS: Record<string, { variant: "default" | "secondary" | "success" | "warning" | "destructive" }> = {
  CREATED: { variant: "default" },
  IN_PROGRESS: { variant: "warning" },
  SYNTHESIZING: { variant: "warning" },
  COMPLETED: { variant: "success" },
  FAILED: { variant: "destructive" },
  // A rejection is a decision, not a fault: "secondary" is the neutral chip, so
  // it does not read as the system having broken.
  REJECTED: { variant: "secondary" },
  AWAITING_APPROVAL: { variant: "warning" },
  AWAITING_HUMAN_INPUT: { variant: "warning" },
  CANCELLED: { variant: "destructive" },
};

/** Height above which synthesis content is collapsed */
const SYNTHESIS_COLLAPSE_HEIGHT = 300;

export function DiscussionTranscript({
  conversation,
  streamState,
  isLoading,
  discussionStyle,
  preConfiguredTasks,
  onApprove,
  onCancelDiscussion,
  isDeciding,
  onSubmitHumanInput,
  isSubmittingHumanInput,
  humanTurnTimeout,
  rosterDisplayNames,
}: DiscussionTranscriptProps) {
  const { t } = useTranslation();
  const [copied, setCopied] = useState(false);
  const [allowHtml, setAllowHtml] = useState(false);
  const [synthExpanded, setSynthExpanded] = useState(false);
  const [synthCollapsible, setSynthCollapsible] = useState(false);
  const synthRef = useRef<HTMLDivElement>(null);
  const scrollRef = useRef<HTMLDivElement>(null);
  // The pause banner (approval or a member's turn) — scrolled to and focused
  // when the discussion reaches an AWAITING_* state, so the thing that unblocks
  // it is not left below the fold of a long transcript.
  const pauseBannerRef = useRef<HTMLDivElement>(null);
  // Whether the reader is at the bottom: new entries only pull the view down
  // while they are. Scrolled up reading an earlier phase, the view stays put
  // and a "new messages" button offers the way back.
  const nearBottomRef = useRef(true);
  const [hasNewBelow, setHasNewBelow] = useState(false);

  // Resolve theme colors
  const style = discussionStyle || "ROUND_TABLE";
  const theme = STYLE_THEME[style] || STYLE_THEME.ROUND_TABLE;
  const styleInfo = localizedStyleInfo(style, t);

  // Determine the effective data source: streaming or static
  const isStreaming = !!streamState && (streamState.isStreaming || streamState.state !== "CREATED");

  // Build effective transcript, state, and metadata
  const effectiveTranscript = useMemo(
    () => (isStreaming ? streamState!.transcript : (conversation?.transcript ?? [])),
    [isStreaming, streamState, conversation?.transcript]
  );
  const effectiveState = isStreaming ? streamState!.state : (conversation?.state ?? "CREATED");
  const effectiveCurrentPhase = isStreaming ? streamState!.currentPhase?.name : conversation?.currentPhaseName;
  const currentPhaseIndex = isStreaming ? streamState!.currentPhase?.index : conversation?.currentPhaseIndex;
  const effectiveSynthesis = isStreaming ? streamState!.synthesizedAnswer : conversation?.synthesizedAnswer;
  // How the latest round ended. A COMPLETED round without an answer is not a
  // success; `null` (running, cancelled, an older backend) leaves it to the state.
  const effectiveOutcome = isStreaming ? (streamState!.outcome ?? null) : (conversation?.outcome ?? null);
  const effectiveOutcomeReason = isStreaming
    ? (streamState!.outcomeReason ?? null)
    : (conversation?.outcomeReason ?? null);
  // A live stream learns the decision from `decision_reached`; a reloaded
  // conversation carries it on the document.
  const effectiveDecision = isStreaming ? streamState!.decision : conversation?.decision;
  const [questionExpanded, setQuestionExpanded] = useState(false);
  // S3 fix: memoize question extraction to avoid scanning transcript on every render
  const effectiveQuestion = useMemo(
    () => isStreaming
      ? (effectiveTranscript.find((e) => e.type === "QUESTION")?.content ?? "")
      : (conversation?.originalQuestion ?? ""),
    [isStreaming, effectiveTranscript, conversation?.originalQuestion]
  );
  // Roughly four lines of the header's width; a short question never gets a toggle.
  const questionIsLong = effectiveQuestion.length > 280;
  // C6 fix: use stable startedAt from stream state instead of new Date() per render
  const effectiveCreated = isStreaming
    ? (streamState!.startedAt ?? new Date().toISOString())
    : (conversation?.created ?? new Date().toISOString());
  const activeSpeakers = isStreaming ? streamState!.activeSpeakers : new Set<string>();
  const streamError = isStreaming ? streamState!.error : null;

  // The group conversation id to act on when paused: persisted conversation when
  // viewing history, else the live-streamed conversation id.
  const gcId = conversation?.id ?? streamState?.conversationId ?? null;

  // Task ids awaiting per-task approval (TASK granularity) — ONLY the persisted
  // task list's AWAITING_APPROVAL entries. We deliberately do NOT fall back to
  // the full live task plan: sending a decision for tasks the backend hasn't
  // gated would be rejected (400) or approve the wrong tasks. When paused, the
  // page switches to the persisted conversation (which carries these statuses);
  // with no awaiting list, the banner falls back to a plain phase-level decision.
  const pendingTaskIds = useMemo(() => {
    return (conversation?.taskList?.tasks ?? [])
      .filter((task) => task.status === "AWAITING_APPROVAL")
      .map((task) => task.id);
  }, [conversation?.taskList]);

  // Only surface the task-board "Awaiting Approval" column while actually paused.
  const tasksAwaitingApproval = useMemo(
    () => (effectiveState === "AWAITING_APPROVAL" ? new Set(pendingTaskIds) : undefined),
    [effectiveState, pendingTaskIds],
  );

  // The approval card's props, held while a decision is carried out. Approving
  // switches the transcript from the stored conversation to the live resumed
  // stream, which would unmount the card and lose the reviewer's per-task
  // choices if the resume then fails. The card stays mounted (hidden behind its
  // receipt) from the last props it had, and comes back when the stream fails.
  const awaitingNow = effectiveState === "AWAITING_APPROVAL";
  const liveCardProps = awaitingNow
    ? {
        cardKey: `${gcId ?? ""}:${conversation?.pausedAt ?? ""}`,
        pending: conversation?.state !== "AWAITING_APPROVAL",
        pauseReason: streamState?.hitlPause?.reason || conversation?.hitlPauseReason,
        pausedAt: conversation?.pausedAt,
        timeoutPolicy: conversation?.hitlTimeoutPolicy,
        approvalTimeout: conversation?.hitlApprovalTimeout,
        pausedPhaseName: streamState?.hitlPause?.phaseName || conversation?.pausedPhaseName,
        granularity: streamState?.hitlPause?.granularity || conversation?.hitlPauseType,
        pendingTaskIds,
        approvalContext: conversation?.hitlApprovalContext ?? null,
      }
    : null;
  const [frozenCard, setFrozenCard] = useState<typeof liveCardProps>(null);
  if (liveCardProps && !liveCardProps.pending && frozenCard?.cardKey !== liveCardProps.cardKey) {
    setFrozenCard(liveCardProps);
  }
  const streamFailed = streamState?.state === "FAILED";
  const cardProps =
    liveCardProps ?? (frozenCard && (isDeciding || streamFailed) ? { ...frozenCard, pending: false } : null);
  const cardHidden = !liveCardProps && !!cardProps && !!isDeciding;

  // Memoize phases to avoid re-grouping on every render
  const phases = useMemo(() => groupByPhase(effectiveTranscript), [effectiveTranscript]);

  const handleBodyScroll = useCallback(() => {
    const el = scrollRef.current;
    if (!el) return;
    const atBottom = el.scrollHeight - el.scrollTop - el.clientHeight <= 80;
    nearBottomRef.current = atBottom;
    if (atBottom) setHasNewBelow(false);
  }, []);

  const jumpToLatest = useCallback(() => {
    const el = scrollRef.current;
    if (!el) return;
    el.scrollTop = el.scrollHeight;
    nearBottomRef.current = true;
    setHasNewBelow(false);
  }, []);

  // Follow new entries while streaming — but only for a reader who is at the
  // bottom. It used to scroll down on every entry, yanking someone reading an
  // earlier phase away from what they were reading. Instant rather than smooth:
  // a smooth scroll is re-targeted by every entry and is indistinguishable from
  // the reader scrolling, which would make "at the bottom" flap.
  useEffect(() => {
    const el = scrollRef.current;
    if (!isStreaming || !el) return;
    if (nearBottomRef.current) el.scrollTop = el.scrollHeight;
    else setHasNewBelow(true);
  }, [isStreaming, effectiveTranscript.length]);

  // A new discussion (or a different one) starts at its own top.
  const conversationKey = conversation?.id ?? streamState?.conversationId ?? null;
  useEffect(() => {
    nearBottomRef.current = true;
    setHasNewBelow(false);
  }, [conversationKey]);

  // The discussion has stopped on a human: bring the banner into view and move
  // focus to it (unless the reader is typing somewhere), so the pause is neither
  // below the fold nor silent to a screen reader.
  const awaitingHuman = effectiveState === "AWAITING_APPROVAL" || effectiveState === "AWAITING_HUMAN_INPUT";
  useEffect(() => {
    if (!awaitingHuman) return;
    const el = pauseBannerRef.current;
    if (!el) return;
    if (typeof el.scrollIntoView === "function") el.scrollIntoView({ block: "nearest" });
    const active = document.activeElement;
    const typing =
      active instanceof HTMLElement &&
      active !== document.body &&
      (active.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(active.tagName));
    if (!typing) el.focus({ preventScroll: true });
  }, [awaitingHuman, effectiveState]);

  // Measure synthesis content for collapsible
  useEffect(() => {
    if (synthRef.current) {
      setSynthCollapsible(synthRef.current.scrollHeight > SYNTHESIS_COLLAPSE_HEIGHT);
    }
  }, [effectiveSynthesis]);

  if (isLoading) {
    return (
      <div className="space-y-4 p-4">
        <Skeleton className="h-16 w-full" />
        <Skeleton className="h-32 w-full" />
        <Skeleton className="h-32 w-full" />
      </div>
    );
  }

  if (!isStreaming && !conversation) {
    return (
      <div className="flex flex-col items-center justify-center h-full text-center p-8">
        <div className={cn(
          "flex h-16 w-16 items-center justify-center rounded-2xl mb-4",
          theme.flowBg
        )}>
          <MessageSquareQuote className={cn("h-8 w-8", theme.accent)} />
        </div>
        <p className="text-lg font-semibold text-foreground mb-1">
          {t("groups.readyToDiscuss", "Ready to discuss")}
        </p>
        <p className="text-sm text-muted-foreground max-w-sm">
          {t("groups.selectOrStart", "Select a past discussion from the history, or type a question below to start a new one.")}
        </p>
        {styleInfo && (
          <div className={cn("flex items-center gap-2 mt-4 rounded-lg px-3 py-2 border border-border", theme.flowBg)}>
            <span className="text-base">{styleInfo.icon}</span>
            <span className={cn("text-sm font-medium", theme.flowText)}>{styleInfo.label}</span>
            <span className="text-xs text-muted-foreground">— {styleInfo.flow}</span>
          </div>
        )}
      </div>
    );
  }

  // A COMPLETED round without an answer must not wear the green "Completed"
  // chip. (State FAILED keeps its own chip; the notice below the transcript says why.)
  const completedUnanswered = effectiveState === "COMPLETED" && isUnansweredOutcome(effectiveOutcome);
  const stateVariant = completedUnanswered
    ? { variant: effectiveOutcome === "FAILED" ? ("destructive" as const) : ("secondary" as const) }
    : STATE_VARIANTS[effectiveState] || STATE_VARIANTS.CREATED;
  const discussionStateLabels: Record<string, string> = {
    CREATED: t("groups.stateCreated", "Created"),
    IN_PROGRESS: t("conversations.stateInProgress", "In Progress"),
    SYNTHESIZING: t("groups.stateSynthesizing", "Synthesizing…"),
    COMPLETED: t("groups.stateCompleted", "Completed"),
    FAILED: t("groups.stateFailed", "Failed"),
    REJECTED: t("groups.stateRejected", "Rejected"),
    AWAITING_APPROVAL: t("groups.stateAwaitingApproval", "Awaiting Approval"),
    AWAITING_HUMAN_INPUT: t("groups.stateAwaitingHumanInput", "Awaiting Human Input"),
    CANCELLED: t("groups.stateCancelled", "Cancelled"),
  };
  const stateLabel = completedUnanswered
    ? effectiveOutcome === "FAILED"
      ? t("groups.stateRoundFailed", "Round failed")
      : t("groups.stateNoAnswer", "No answer")
    : (discussionStateLabels[effectiveState] ?? effectiveState);

  async function handleCopySynthesis() {
    const parsed = effectiveSynthesis ? parseTranscriptContent(effectiveSynthesis) : null;
    if (!parsed) return;
    // "Copied" only once the clipboard has the text: over plain http the write
    // fails, and the button used to say it worked anyway.
    if (await copyToClipboard(parsed)) {
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } else {
      toast.error(t("common.copyFailed", "Failed to copy to clipboard"));
    }
  }

  // Parse synthesis for display
  const parsedSynthesis = effectiveSynthesis ? parseTranscriptContent(effectiveSynthesis) : null;

  // Phase flow steps for breadcrumb
  const flowSteps = STYLE_INFO_FLOW[style] || [];

  // The cost ledger lives on the persisted conversation; no SSE event carries a
  // running total, so a live stream shows nothing until the document is reloaded.
  const costTotal = conversation?.totalCost;

  return (
    <div className="flex flex-col h-full">
      {/* Question header — style-aware background */}
      <div className={cn("border-b p-4 shrink-0", theme.questionBg)}>
        <div className="flex items-start gap-3">
          <div className={cn("flex h-8 w-8 items-center justify-center rounded-full text-xs font-bold text-white shrink-0 bg-primary")}>
            Q
          </div>
          <div className="flex-1 min-w-0">
            <div className="flex items-center gap-2 mb-1 flex-wrap">
              <span className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
                {t("groups.question", "Question")}
              </span>
              <Badge variant={stateVariant!.variant} className="text-[10px]">
                {stateLabel}
              </Badge>
              {isStreaming && (
                <Badge variant="outline" className={cn("text-[10px] animate-pulse border-current", theme.accent)}>
                  {t("groups.liveIndicator", "● LIVE")}
                </Badge>
              )}
              {/* Accumulated cost (EDDI F5 cost ledger) — what a configured cost
                  ceiling is measured against.

                  Rendered ONLY when positive, and deliberately so: the ledger
                  currently accrues cascade and priced-tool spend, so a discussion
                  of ordinary model calls totals exactly 0. Showing "$0.00" would
                  read as "this was free" rather than "this was not priced". */}
              {costTotal != null && costTotal > 0 && (
                <Badge
                  variant="outline"
                  className="text-[10px] tabular-nums"
                  title={formatMemberCostBreakdown(conversation?.memberCosts, conversation?.memberDisplayNames)}
                  data-testid="discussion-cost"
                >
                  {formatUsd(costTotal)}
                </Badge>
              )}
              {/* Allow HTML toggle — opt-in for trusted content */}
              <button
                type="button"
                aria-pressed={allowHtml}
                onClick={() => setAllowHtml((v) => !v)}
                className={cn(
                  "flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[10px] transition-colors border",
                  allowHtml
                    ? "bg-primary/10 border-primary/30 text-primary"
                    : "border-transparent text-muted-foreground hover:text-foreground hover:bg-secondary/50"
                )}
                title={t("groups.allowHtmlTooltip", "When enabled, renders HTML content (sanitized). Use only with trusted agents.")}
              >
                <Code className="h-3 w-3" />
                {t("groups.htmlToggle", "HTML")}
              </button>
              <span className="text-[10px] text-muted-foreground ms-auto">
                {safeFormatDate(effectiveCreated, "full")}
              </span>
            </div>
            {/* Clamped when long: this header is pinned above the transcript, and
                a teaching case's full brief took 70% of a tablet's height —
                leaving the discussion itself a sliver to scroll in.

                EXPANDED is bounded and scrolls in place. It used to grow without
                limit inside a `shrink-0` header in an `h-full` column, so a long
                brief pushed the transcript, the composer AND its own "Show less"
                button past the bottom of an `overflow-hidden` pane. Nothing
                scrolled — the scroll container is the transcript below, not this
                header — so the expansion could not be undone without reloading
                the page. */}
            <p
              className={cn(
                "text-sm sm:text-base font-medium text-foreground whitespace-pre-line",
                questionIsLong && !questionExpanded && "line-clamp-4",
                questionIsLong && questionExpanded && "max-h-[30vh] overflow-y-auto",
              )}
              data-testid="discussion-question"
            >
              {effectiveQuestion}
            </p>
            {questionIsLong && (
              <Button
                type="button"
                variant="link"
                size="sm"
                onClick={() => setQuestionExpanded((v) => !v)}
                className="mt-1 h-auto gap-1 px-0 py-0 text-xs hover:text-primary/80 [&_svg]:h-3 [&_svg]:w-3"
                data-testid="discussion-question-toggle"
              >
                {questionExpanded ? (
                  <>
                    <ChevronUp className="h-3 w-3" />
                    {t("common.showLess", "Show less")}
                  </>
                ) : (
                  <>
                    <ChevronDown className="h-3 w-3" />
                    {t("common.showMore", "Show more")}
                  </>
                )}
              </Button>
            )}
          </div>
        </div>
      </div>

      {/* Phase flow indicator — shows the style's phases as breadcrumb with progress */}
      {style !== "CUSTOM" && flowSteps.length > 0 && (
        // Wraps: a five-step flow (NEGOTIATION) ran past a phone's edge inside an
        // overflow-hidden column, so the last steps were clipped out of reach.
        <div className={cn("flex flex-wrap items-center gap-x-1 gap-y-0.5 px-4 py-1.5 border-b border-border shrink-0", theme.flowBg)}>
          {flowSteps.map((step, idx) => {
            const isActive = effectiveCurrentPhase?.toLowerCase().includes(step.toLowerCase());
            // Every step ticked only for a round that answered: an unanswered one
            // did not get through its flow (the synthesis failed or never ran).
            const isCompleted = (effectiveState === "COMPLETED" && !isUnansweredOutcome(effectiveOutcome))
              || (currentPhaseIndex != null && idx < currentPhaseIndex);
            return (
              <span key={idx} className="flex items-center gap-1">
                <span className={cn(
                  "flex items-center gap-0.5 text-[10px] font-medium rounded px-1.5 py-0.5 transition-colors",
                  isActive
                    ? `${theme.flowText} font-bold bg-white/50 dark:bg-white/10`
                    : isCompleted
                      ? `${theme.flowText} opacity-60`
                      : "text-muted-foreground"
                )}>
                  {isCompleted && !isActive && (
                    <Check className="h-2.5 w-2.5" />
                  )}
                  {t(`groups.flow.${step.replace(/\s+/g, "")}`, step)}
                </span>
                {idx < flowSteps.length - 1 && (
                  <ArrowRight className="h-2.5 w-2.5 text-muted-foreground/50 rtl:rotate-180" />
                )}
              </span>
            );
          })}
        </div>
      )}

      {/* Transcript body. `role="log"` is a polite live region: new entries are
          announced as they are ADDED (`aria-relevant`), not every token of one
          that is still being written. */}
      <div className="relative flex-1 min-h-0 flex flex-col">
      <div
        ref={scrollRef}
        onScroll={handleBodyScroll}
        role="log"
        aria-live="polite"
        aria-relevant="additions"
        aria-label={t("groups.transcriptLabel", "Discussion transcript")}
        className="flex-1 min-h-0 overflow-y-auto p-4 space-y-3"
      >
        {/* Said once when the discussion stops on a human, in addition to the
            banner: the state chip changing is not announced by anything else. */}
        {awaitingHuman && (
          <p className="sr-only" role="status" data-testid="transcript-pause-announcement">
            {effectiveState === "AWAITING_APPROVAL"
              ? t("groups.announceAwaitingApproval", "The discussion is paused and waiting for your approval.")
              : t("groups.announceAwaitingHuman", "The discussion is waiting for a member's response.")}
          </p>
        )}
        {/* Task Board — placed at top for better visibility */}
        {style === "TASK_FORCE" && streamState?.taskPlan && !conversation?.taskList && (
          <TaskBoard
            taskPlan={streamState.taskPlan}
            tasksInProgress={streamState.tasksInProgress}
            tasksCompleted={streamState.tasksCompleted}
            taskVerifications={streamState.taskVerifications}
            tasksAwaitingApproval={tasksAwaitingApproval}
            isStreaming={streamState.isStreaming}
          />
        )}
        {/* Show empty task board placeholder during TASK_FORCE streaming before plan arrives */}
        {style === "TASK_FORCE" && isStreaming && streamState && !streamState.taskPlan && !conversation?.taskList && (
          <TaskBoard
            taskPlan={null}
            tasksInProgress={new Set()}
            tasksCompleted={new Set()}
            taskVerifications={new Map()}
            isStreaming={true}
          />
        )}
        {/* Persisted task list — NOT gated on TASK_FORCE: any style can carry
            agent-filed tasks (I5) once `taskListConfig.allowAgentTaskCreation`
            is on, and the old style gate hid exactly those. */}
        {!isStreaming && (conversation?.taskList?.tasks?.length ?? 0) > 0 && (
          <PersistedTaskBoard
            taskList={conversation!.taskList!}
            memberDisplayNames={conversation!.memberDisplayNames}
          />
        )}

        {/* Artifacts, negotiation ledger and the windowing indicator (I17/I11/I9)
            — shared with the Workforce board and history viewer so all three
            transcript surfaces stay in step. Renders nothing when empty. */}
        <DiscussionInsights conversation={conversation} />

        {phases.map((phase, idx) => (
          <PhaseHeader
            key={`${phase.phaseIndex}-${phase.phaseName}-${idx}`}
            name={phase.phaseName}
            type={phase.phaseType}
            entryCount={phase.entries.length}
            isActive={
              (effectiveState === "IN_PROGRESS" || effectiveState === "SYNTHESIZING") &&
              phase.phaseIndex === (isStreaming ? streamState!.currentPhase?.index : conversation?.currentPhaseIndex)
            }
            defaultExpanded={true}
            // `?.` on the map as well as on streamState: a stream state created
            // before convergence tracking existed (a rehydrated store, a partial
            // test double) has no map, and reading `.get` off it would take down
            // the whole transcript rather than drop one badge.
            convergence={streamState?.convergence?.get(phase.phaseIndex)}
          >
            {phase.entries.map((entry, entryIdx) => (
              <AgentResponseCard
                key={`${entry.speakerAgentId}-${entry.phaseIndex}-${entryIdx}`}
                entry={entry}
                isSpeaking={activeSpeakers.has(entry.speakerAgentId) && entry.content === null && entry.outcome == null}
                toolName={
                  isStreaming && entry.content === null
                    ? streamState?.memberToolCalls?.get(entry.speakerAgentId)
                    : undefined
                }
                allowHtml={allowHtml}
                discussionStyle={style}
                preConfiguredTasks={preConfiguredTasks}
                memberDisplayNames={conversation?.memberDisplayNames ?? rosterDisplayNames}
              />
            ))}
          </PhaseHeader>
        ))}

        {/* Structured decision (verdict / tally / minority report). Rendered
            ABOVE the prose synthesis: for a DEBATE the synthesis body IS the
            judge's reasoning, so the finding it argues for has to come first. */}
        {hasDisplayableDecision(effectiveDecision) && (
          <DecisionRecordCard decision={effectiveDecision} />
        )}

        {/* Synthesized answer highlight */}
        {parsedSynthesis && (
          <div
            className={cn(
              "rounded-xl border-2 border-primary/40 bg-linear-to-b from-primary/10 to-primary/5 p-4 shadow-sm"
            )}
            data-testid="synthesis-card"
          >
            <div className="flex items-center justify-between mb-2">
              <div className="flex items-center gap-2">
                <span className="text-lg">⭐</span>
                <span className="text-sm font-bold text-primary">
                  {t("groups.synthesis", "Synthesis")}
                </span>
              </div>
              <button
                onClick={handleCopySynthesis}
                className="flex items-center gap-1 rounded-md px-2 py-1 text-xs text-muted-foreground hover:bg-primary/10 hover:text-primary transition-colors"
                title={t("common.copy", "Copy")}
              >
                {copied ? (
                  <>
                    <CheckCircle2 className="h-3 w-3" /> {t("common.copied", "Copied")}
                  </>
                ) : (
                  <>
                    <Copy className="h-3 w-3" /> {t("common.copy", "Copy")}
                  </>
                )}
              </button>
            </div>
            {/* Collapsible synthesis body */}
            <div
              ref={synthRef}
              className={cn(
                "relative transition-[max-height] duration-300 ease-in-out overflow-hidden",
                synthCollapsible && !synthExpanded && "max-h-72"
              )}
            >
              <div dir="auto" className="prose prose-sm dark:prose-invert max-w-none text-foreground [&_pre]:rounded-lg [&_pre]:bg-muted [&_pre]:p-3 [&_code]:rounded [&_code]:bg-muted [&_code]:px-1 [&_code]:py-0.5 [&_code]:text-xs">
                {/* Deliberately NO rehypeRaw: agent-produced synthesis text is
                    untrusted, so raw HTML stays escaped rather than injected. */}
                {isAgentFailurePlaceholder(effectiveSynthesis) ? (
                  <AgentFailedNotice />
                ) : (
                  <ConversationMarkdown escapeRawHtml>
                    {parsedSynthesis}
                  </ConversationMarkdown>
                )}
              </div>
              {/* Fade gradient when collapsed */}
              {synthCollapsible && !synthExpanded && (
                <div className="absolute bottom-0 inset-x-0 h-12 bg-gradient-to-t from-primary/5 to-transparent pointer-events-none" />
              )}
            </div>
            {synthCollapsible && (
              <button
                onClick={() => setSynthExpanded((v) => !v)}
                className="flex items-center gap-1 mt-2 text-xs font-medium text-primary hover:text-primary/80 transition-colors"
              >
                {synthExpanded ? (
                  <>
                    <ChevronUp className="h-3 w-3" />
                    {t("common.showLess", "Show less")}
                  </>
                ) : (
                  <>
                    <ChevronDown className="h-3 w-3" />
                    {t("common.showMore", "Show more")}
                  </>
                )}
              </button>
            )}
          </div>
        )}

        {/* A finished round that did not simply answer says so, in words. */}
        <DiscussionOutcomeNotice
          state={effectiveState}
          outcome={effectiveOutcome}
          outcomeReason={effectiveOutcomeReason}
          // Stored documents only: the stream does not carry it, and the state
          // stands in for it there.
          answeredRounds={isStreaming ? undefined : conversation?.answeredRounds}
        />

        {/* In-progress indicator — style-aware */}
        {(effectiveState === "IN_PROGRESS" || effectiveState === "SYNTHESIZING") && (
          <div className={cn("flex items-center gap-3 p-3 rounded-lg border", theme.progressBg, theme.progressBorder)}>
            <div className="flex gap-1">
              <span className={cn("h-2 w-2 rounded-full animate-bounce [animation-delay:0ms]", theme.dotColor)} />
              <span className={cn("h-2 w-2 rounded-full animate-bounce [animation-delay:150ms]", theme.dotColor)} />
              <span className={cn("h-2 w-2 rounded-full animate-bounce [animation-delay:300ms]", theme.dotColor)} />
            </div>
            <span className={cn("text-sm font-medium", theme.progressText)}>
              {effectiveState === "SYNTHESIZING"
                ? t("groups.synthesizing", "Moderator is synthesizing…")
                : t("groups.discussing", "Agents are discussing…")}
            </span>
            {effectiveCurrentPhase && (
              <Badge variant="outline" className="text-[10px]">
                {effectiveCurrentPhase}
              </Badge>
            )}
            {isStreaming && activeSpeakers.size > 0 && (
              <span className="text-[10px] text-muted-foreground">
                {t("groups.speakingCount", "{{count}} speaking", { count: activeSpeakers.size })}
              </span>
            )}
          </div>
        )}

        {/* HITL Approval Banner */}
        {cardProps && (
          // Focus target for a discussion that stopped on a human (see the
          // awaitingHuman effect); the card slot inside it hides behind the
          // decision receipt while the resumed discussion runs.
          <div
            ref={pauseBannerRef}
            tabIndex={-1}
            aria-live="off"
            className="px-6 py-4 focus:outline-none"
            data-testid="approval-banner-anchor"
          >
          <div className={cn(cardHidden && "hidden")} data-testid="group-approval-slot">
            <ApprovalCard
              surface="group"
              // The same card, receipt and verify-the-pause rule as every other
              // deciding surface. Identity is the persisted pause start.
              cardKey={cardProps.cardKey}
              isResolving={!!isDeciding}
              // The stream announces AWAITING_APPROVAL BEFORE the paused
              // conversation is stored. Until the persisted conversation says so
              // too, there is no phase/task data to decide from: Approve would
              // resume a pause nobody can see the particulars of.
              pauseDetailsPending={cardProps.pending}
              pauseReason={cardProps.pauseReason}
              pausedAt={cardProps.pausedAt}
              timeoutPolicy={cardProps.timeoutPolicy}
              approvalTimeout={cardProps.approvalTimeout}
              pausedPhaseName={cardProps.pausedPhaseName}
              granularity={cardProps.granularity}
              pendingTaskIds={cardProps.pendingTaskIds}
              approvalContext={cardProps.approvalContext}
              isSubmitting={isDeciding}
              onDecide={(verdict, note, taskApprovals) => {
                if (gcId) onApprove?.(gcId, verdict, note, taskApprovals);
              }}
              onCancel={
                onCancelDiscussion && gcId ? () => onCancelDiscussion(gcId) : undefined
              }
            />
          </div>
          </div>
        )}

        {/* Live-stream badges for retro harvests and artifact writes (I8/I17) —
            the same shared component as the persisted panels above, passed only
            the live payloads since neither count survives a reload. */}
        {isStreaming && (
          <DiscussionInsights
            className="px-6"
            retroRecorded={streamState?.retroRecorded}
            artifactUpdates={streamState?.artifactUpdates}
            teamHandoffs={streamState?.teamHandoffs}
          />
        )}

        {/* Human-turn banner (I6) — "you're up", not "approve/reject" */}
        {effectiveState === "AWAITING_HUMAN_INPUT" && (() => {
          const pending = streamState?.humanInputRequest;
          const persisted = conversation?.pendingHumanInput;
          const displayName = pending?.displayName ?? persisted?.displayName;
          const phaseName = pending?.phaseName ?? conversation?.pausedPhaseName ?? undefined;
          if (!displayName) return null;
          return (
            <div
              ref={pauseBannerRef}
              tabIndex={-1}
              aria-live="off"
              className="px-6 py-4 focus:outline-none"
              data-testid="human-turn-banner-anchor"
            >
              <HumanTurnBanner
                pauseKey={`${gcId ?? ""}:${persisted?.requestedAt ?? ""}:${persisted?.memberId ?? pending?.memberId ?? ""}`}
                displayName={displayName}
                renderedPrompt={persisted?.renderedPrompt ?? ""}
                pausedPhaseName={phaseName}
                requestedAt={persisted?.requestedAt}
                turnTimeout={pendingTurnTimeout(persisted, conversation?.hitlApprovalTimeout, humanTurnTimeout)}
                isSubmitting={isSubmittingHumanInput}
                options={tieBreakOptions(persisted)}
                task={pendingHumanTask(conversation)}
                onSubmit={(content, choice) => {
                  const memberId = persisted?.memberId ?? pending?.memberId;
                  if (gcId && memberId) onSubmitHumanInput?.(gcId, memberId, content, choice);
                }}
              />
            </div>
          );
        })()}

        {/* Error state */}
        {streamError && (
          <div className="flex items-center gap-2 p-3 rounded-lg bg-destructive/5 border border-destructive/20">
            <span className="text-sm text-destructive font-medium">⚠️ {streamError}</span>
          </div>
        )}
      </div>
      {hasNewBelow && (
        <button
          type="button"
          onClick={jumpToLatest}
          className="absolute bottom-3 inset-x-0 mx-auto z-10 flex w-fit items-center gap-1.5 rounded-full border border-border bg-card px-3 py-1.5 text-xs font-medium text-foreground shadow-lg hover:bg-muted"
          data-testid="transcript-new-messages"
        >
          <ArrowDown className="h-3.5 w-3.5" aria-hidden="true" />
          {t("groups.newMessages", "New messages")}
        </button>
      )}
      </div>
    </div>
  );
}

/**
 * Per-member spend, as the tooltip on the total. Only members that actually
 * accrued cost appear — a zero row says nothing the absence of a row does not.
 */
function formatMemberCostBreakdown(
  memberCosts: Record<string, number> | undefined,
  memberDisplayNames: Record<string, string> | undefined,
): string | undefined {
  if (!memberCosts) return undefined;
  const rows = Object.entries(memberCosts)
    .filter(([, cost]) => typeof cost === "number" && cost > 0)
    .sort(([, a], [, b]) => b - a)
    .map(([agentId, cost]) => `${memberDisplayNames?.[agentId] ?? agentId}: ${formatUsd(cost)}`);
  return rows.length ? rows.join("\n") : undefined;
}

/**
 * Phase flow steps per discussion style for the breadcrumb indicator.
 *
 * These mirror the phase names the engine actually emits (`getStylePhases`), so
 * they stay in the backend's English like every other phase name in the
 * transcript. NEGOTIATION was missing here, which left the newest style with an
 * empty breadcrumb while every older style showed one.
 */
const STYLE_INFO_FLOW: Record<string, string[]> = {
  ROUND_TABLE: ["Opinion", "Discussion", "Synthesis"],
  PEER_REVIEW: ["Opinion", "Critique", "Revision", "Synthesis"],
  DEVIL_ADVOCATE: ["Opinion", "Challenge", "Defense", "Synthesis"],
  DELPHI: ["Independent", "Anonymous Sharing", "Revised", "Synthesis"],
  DEBATE: ["Pro Opening", "Con Opening", "Rebuttals", "Judgment"],
  TASK_FORCE: ["Plan", "Execute", "Verify", "Synthesize"],
  // Arbitration is `skipIf: AGREEMENT_REACHED` — part of the advertised flow,
  // just not always run. Omitting it made the breadcrumb disagree with the
  // phases the engine emits.
  NEGOTIATION: ["Positions", "Proposals", "Bargaining", "Arbitration", "Synthesis"],
};

