import { AppLink } from "@eddi/app-kit/components/shared/app-link";
import { useState, useCallback, useEffect, useRef, useMemo, lazy, Suspense } from "react";
import { usePersistedBoolean } from "@/hooks/use-persisted-boolean";
import { useLocation, useNavigate, useParams, useSearchParams } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { toast } from "sonner";
import { ChevronLeft, FileStack, ListChecks, PanelRightOpen, PanelRightClose, Plus, ShieldAlert } from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import { useWorkforceGroup } from "@/hooks/use-workforce-group";
import { useWorkforceAccess } from "@eddi/app-kit/hooks/use-workforce-access";
import {
  useGroupConversations,
  useGroupConversation,
  isActiveConversationState,
  GROUP_CONVERSATIONS_KEY,
} from "@eddi/app-kit/hooks/use-groups";
import {
  persistedHasCaughtUp,
  streamErrorOf,
  useGroupDiscussionStream,
  whenStreamAccepted,
} from "@eddi/app-kit/hooks/use-group-discussion-stream";
import { BoardTranscript } from "@/components/workforce/board-transcript";
import { BoardInput } from "@/components/workforce/board-input";
import { SessionHistory } from "@/components/workforce/session-history";
import { MembersSheet } from "@/components/workforce/members-sheet";
import { ExportMenu } from "@/components/workforce/export-menu";
import { DiscussionActions } from "@eddi/app-kit/components/groups/discussion-actions";
import { DiscussionInsights } from "@eddi/conversation/team";
import { DiscussionPanel } from "@eddi/app-kit/components/groups/overview/discussion-panel";
import { DecisionRecordCard } from "@eddi/conversation/team";
import { hasDisplayableDecision } from "@eddi/app-kit/lib/group-config";
import { HumanTurnBanner, decisionSummary } from "@eddi/conversation/team";
import { TaskBoard, PersistedTaskBoard } from "@eddi/conversation/team";
import { Button } from "@eddi/ui";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { GroupConfigPanel } from "@eddi/app-kit/components/groups/group-config-panel";
import {
  followupGroupMember,
  closeGroupConversation,
  getGroupConversation,
  pendingTurnTimeout,
  tieBreakOptions,
  pendingHumanTask,
  type GroupAttachmentRef,
  type GroupConversationState,
} from "@eddi/app-kit/lib/api/groups";
import { useSubmitHumanInput } from "@eddi/app-kit/hooks/use-hitl";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import { useAuth } from "@eddi/app-kit/hooks/use-auth";
import { useEvidenceSheets } from "@eddi/app-kit/hooks/use-evidence";
import { useEvidenceStrings } from "@eddi/app-kit/hooks/use-evidence-strings";
import { useWorkforceHandoffs } from "@eddi/app-kit/lib/workforce-handoffs";
import { readInitialTeamQuestion, type InitialTeamQuestion } from "@/lib/workforce-team-start";
import { linkTeamHandoffWhenNamed } from "@/lib/team-handoff-link";
import { HandoffTargetMarker } from "@/components/workforce/handoff-marker";
import { isTerminalGroupState, isUnansweredOutcome } from "@eddi/core/groups";

// The artifacts side panel loads when it is first opened (T2.6).
const ArtifactsDrawer = lazy(() =>
  import("@/components/workforce/artifacts-drawer").then((m) => ({ default: m.ArtifactsDrawer })),
);
const EvidenceDrawer = lazy(() =>
  import("@/components/workforce/evidence-drawer").then((m) => ({ default: m.EvidenceDrawer })),
);

// ─── Icons ───────────────────────────────────────────────────────

function UsersIcon() {
  return (
    <svg
      xmlns="http://www.w3.org/2000/svg"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth={2}
      strokeLinecap="round"
      strokeLinejoin="round"
      className="h-4 w-4"
    >
      <path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2" />
      <circle cx="9" cy="7" r="4" />
      <path d="M22 21v-2a4 4 0 0 0-3-3.87" />
      <path d="M16 3.13a4 4 0 0 1 0 7.75" />
    </svg>
  );
}

function SettingsIcon() {
  return (
    <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth={2} strokeLinecap="round" strokeLinejoin="round" className="h-4 w-4">
      <path d="M12.22 2h-.44a2 2 0 0 0-2 2v.18a2 2 0 0 1-1 1.73l-.43.25a2 2 0 0 1-2 0l-.15-.08a2 2 0 0 0-2.73.73l-.22.38a2 2 0 0 0 .73 2.73l.15.1a2 2 0 0 1 1 1.72v.51a2 2 0 0 1-1 1.74l-.15.09a2 2 0 0 0-.73 2.73l.22.38a2 2 0 0 0 2.73.73l.15-.08a2 2 0 0 1 2 0l.43.25a2 2 0 0 1 1 1.73V20a2 2 0 0 0 2 2h.44a2 2 0 0 0 2-2v-.18a2 2 0 0 1 1-1.73l.43-.25a2 2 0 0 1 2 0l.15.08a2 2 0 0 0 2.73-.73l.22-.39a2 2 0 0 0-.73-2.73l-.15-.08a2 2 0 0 1-1-1.74v-.5a2 2 0 0 1 1-1.74l.15-.09a2 2 0 0 0 .73-2.73l-.22-.38a2 2 0 0 0-2.73-.73l-.15.08a2 2 0 0 1-2 0l-.43-.25a2 2 0 0 1-1-1.73V4a2 2 0 0 0-2-2z" />
      <circle cx="12" cy="12" r="3" />
    </svg>
  );
}

function ClockIcon() {
  return (
    <svg
      xmlns="http://www.w3.org/2000/svg"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth={2}
      strokeLinecap="round"
      strokeLinejoin="round"
      className="h-4 w-4"
    >
      <circle cx="12" cy="12" r="10" />
      <polyline points="12 6 12 12 16 14" />
    </svg>
  );
}

function StopIcon() {
  return (
    <svg
      xmlns="http://www.w3.org/2000/svg"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth={2}
      strokeLinecap="round"
      strokeLinejoin="round"
      className="h-4 w-4"
    >
      <rect x="6" y="6" width="12" height="12" rx="2" />
    </svg>
  );
}

// ─── Component ───────────────────────────────────────────────────

/** States the backend never cancels out of; a 409 on one of them is a real "already ended". */
const ENDED_STATES: ReadonlySet<GroupConversationState> = new Set<GroupConversationState>([
  "COMPLETED",
  "FAILED",
  "REJECTED",
  "CANCELLED",
  "CLOSED",
]);

/**
 * After a cancel answered 409: did the discussion in fact end? The backend
 * answers 409 both for a terminal discussion and for a cancel that lost a state
 * race (`GroupHitlCoordinator.cancelDiscussion`), so only the stored state can
 * say. A read that fails says nothing — `unknown`, never taken as "ended": the
 * run may well still be going.
 */
async function stateAfterConflict(groupId: string, gcId: string): Promise<"ended" | "going" | "unknown"> {
  try {
    const doc = await getGroupConversation(groupId, gcId);
    return ENDED_STATES.has(doc.state) ? "ended" : "going";
  } catch {
    return "unknown";
  }
}

function WorkforceBoard() {
  const { t } = useTranslation();
  const { boardId } = useParams<{ boardId: string }>();
  const [searchParams, setSearchParams] = useSearchParams();
  // Resolved rather than defaulted to 1: a version-less link used to open the
  // group's FIRST version (see `useResolvedGroupVersion`). An end user reads the
  // catalog entry instead of the group store (see `useWorkforceGroup`).
  const {
    version: resolvedVersion,
    data: groupConfig,
    isLoading: configLoading,
    forbidden,
  } = useWorkforceGroup(boardId, searchParams.get("version"));
  const version = resolvedVersion ?? 1;
  const { canAuthor } = useWorkforceAccess();
  // Who is looking: a HUMAN member's turn, and the hand-off records, are theirs.
  const { user } = useAuth();
  const principal = user?.username || user?.email || null;

  // ─── Selected conversation (URL-backed) ────────────────────────
  // The selection lives in the URL so a page reload — or a shared link — lands
  // back on the same discussion instead of an empty new one.
  const selectedConvId = searchParams.get("conversation");
  const setSelectedConvId = useCallback(
    (convId: string | null) => {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          if (convId) next.set("conversation", convId);
          else next.delete("conversation");
          return next;
        },
        { replace: true },
      );
    },
    [setSearchParams],
  );

  // ─── State ─────────────────────────────────────────────────────
  const [showMembers, setShowMembers] = useState(false);
  const [showHistory, setShowHistory] = useState(false);
  const [showArtifacts, setShowArtifacts] = useState(false);
  const [showEvidence, setShowEvidence] = useState(false);
  const artifactsRef = useRef<HTMLDivElement>(null);
  const [showConfig, setShowConfig] = usePersistedBoolean("workforce-board-config-panel", true);
  const membersRef = useRef<HTMLDivElement>(null);
  const historyRef = useRef<HTMLDivElement>(null);
  const panelTriggerRef = useRef<HTMLElement | null>(null);

  // ─── Data ──────────────────────────────────────────────────────
  const { data: conversations } = useGroupConversations(boardId ?? "");
  // The caller's own sessions only, for adopting a running discussion after a
  // reload: an administrator's unfiltered listing holds every user's sessions,
  // and only the caller's own discussion is theirs to continue or stop.
  const { data: ownConversations } = useGroupConversations(boardId ?? "", 20, 0, true);
  const { data: selectedConversation } = useGroupConversation(
    boardId ?? "",
    selectedConvId ?? "",
  );
  // Bound to this board, so a discussion started here keeps streaming (and
  // stays visible) after navigating away and back.
  const { streamState, startStream, continueStream, cancelStream, clearCancelError, resetStream } =
    useGroupDiscussionStream(boardId);
  const queryClient = useQueryClient();

  // ─── Per-board one-shot guards ────────────────────────────────
  // Switching task forces keeps this component mounted (same route, different
  // param), so the guards below have to be cleared by hand — otherwise board B
  // inherits board A's "already restored / already synced" state. Declared
  // before the effects that use them so it runs first on a board switch.
  const syncedStreamConvRef = useRef<string | null>(null);
  const restoredRef = useRef(false);
  useEffect(() => {
    syncedStreamConvRef.current = null;
    restoredRef.current = false;
  }, [boardId]);

  // ─── Keep the URL pointed at the streaming conversation ────────
  // Written as soon as the backend hands out the id (not only on completion),
  // so a reload mid-discussion resumes on the running conversation. Synced once
  // per conversation, so browsing older sessions mid-stream isn't yanked back.
  useEffect(() => {
    const streamConvId = streamState.conversationId;
    if (!streamConvId || syncedStreamConvRef.current === streamConvId) return;
    syncedStreamConvRef.current = streamConvId;
    setSelectedConvId(streamConvId);
  }, [streamState.conversationId, setSelectedConvId]);

  // Refresh the sessions list when a round settles, so its state badge and the
  // conversation's availableActions reflect the new state.
  useEffect(() => {
    if (!boardId || streamState.isStreaming || !streamState.conversationId) return;
    queryClient.invalidateQueries({ queryKey: [...GROUP_CONVERSATIONS_KEY, boardId] });
  }, [streamState.isStreaming, streamState.state, streamState.conversationId, boardId, queryClient]);

  // ─── Restore an ongoing discussion after a reload ──────────────
  // Runs once per board: if we arrive without a conversation in the URL and
  // nothing is streaming in this tab, adopt the most recent still-running
  // discussion so a refresh mid-discussion keeps following it.
  useEffect(() => {
    if (restoredRef.current || !ownConversations) return;
    restoredRef.current = true;
    if (selectedConvId || streamState.conversationId) return;
    const ongoing = ownConversations
      .filter((c) => isActiveConversationState(c.state))
      .sort(
        (a, b) =>
          new Date(b.lastModified ?? b.created ?? 0).getTime() -
          new Date(a.lastModified ?? a.created ?? 0).getTime(),
      )[0];
    if (ongoing) setSelectedConvId(ongoing.id);
  }, [ownConversations, selectedConvId, streamState.conversationId, setSelectedConvId]);

  /*
   * These panels used to trap Tab, and were `aria-modal`. Both are gone with
   * the move off `fixed`, and deliberately so: the panels no longer cover the
   * action bar, and the whole point of that is that "+ New" and the Team /
   * Sessions toggles stay usable while one is open. A trap would have given
   * that back to mouse users only — a keyboard user would still have been
   * unable to Tab to the button the fix exists to reach, and a screen-reader
   * user would have been told the rest of the page was inert when it is not.
   *
   * What remains is the non-modal drawer contract, which is coherent: Escape
   * closes, clicking the scrim closes, focus moves into the panel on open and
   * returns to the trigger on close, and Tab leaves the panel like any other
   * region.
   */

  // Close slide-over panels on Escape + restore focus
  useEffect(() => {
    if (!showMembers && !showHistory && !showArtifacts && !showEvidence) return;
    const handleEscape = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        if (showMembers) setShowMembers(false);
        else if (showHistory) setShowHistory(false);
        else if (showArtifacts) setShowArtifacts(false);
        else if (showEvidence) setShowEvidence(false);
        requestAnimationFrame(() => panelTriggerRef.current?.focus());
      }
    };
    document.addEventListener("keydown", handleEscape);
    return () => document.removeEventListener("keydown", handleEscape);
  }, [showMembers, showHistory, showArtifacts, showEvidence]);

  // Auto-focus first element in slide-over panels. The artifacts panel is
  // lazy: it focuses its own close button once it has loaded.
  useEffect(() => {
    const ref = showMembers ? membersRef : showHistory ? historyRef : null;
    if (!ref) return;
    requestAnimationFrame(() => {
      const first = ref.current?.querySelector<HTMLElement>(
        'button, [href], input, select, textarea, [tabindex]:not([tabindex="-1"])'
      );
      first?.focus();
    });
  }, [showMembers, showHistory]);


  // ─── Derived state ─────────────────────────────────────────────
  const isStreaming = streamState.isStreaming;
  const hasStreamTranscript = streamState.transcript.length > 0;

  /** The stream belongs to what's on screen: either nothing is selected yet
   *  (the URL sync lands a tick later) or the selection is the stream's own
   *  conversation. Single source of truth for every signal below, so they
   *  cannot disagree about a null selection. */
  const streamIsForCurrentView =
    !selectedConvId || selectedConvId === streamState.conversationId;

  /**
   * The stored document has everything the stream showed.
   *
   * Once a stream stops — it finished, paused, was stopped, or the connection
   * dropped — its transcript is frozen at the last frame, while the stored
   * document keeps moving: follow-ups and closes are appended to it over REST,
   * and a run whose connection dropped goes on writing phases the stream never
   * delivers. Holding on to the live copy after that froze the board on it for
   * good. It is only kept while the refetched document is still behind it, so
   * the switch does not flash an older transcript.
   */
  const persistedCaughtUp = persistedHasCaughtUp(selectedConversation, streamState);

  // Show the live transcript for the conversation the stream is driving while
  // it is running; when the user browses another session, or once the stream
  // has stopped and the stored document has caught up, show the server's copy.
  const viewingStream =
    hasStreamTranscript && streamIsForCurrentView && (isStreaming || !persistedCaughtUp);

  const displayTranscript = viewingStream
    ? streamState.transcript
    : selectedConversation?.transcript ?? [];

  const displaySynthesis = viewingStream
    ? streamState.synthesizedAnswer
    : selectedConversation?.synthesizedAnswer ?? null;

  // Structured conclusion (F3): the live stream learns it from
  // `decision_reached`; a browsed/reloaded conversation carries it on the
  // document. Same resolution the Manager transcript uses.
  const displayDecision = viewingStream
    ? streamState.decision
    : selectedConversation?.decision ?? null;

  // How the latest round ended — a COMPLETED round without an answer is not a
  // success. Null while it runs and from an older backend.
  const displayOutcome = viewingStream ? (streamState.outcome ?? null) : (selectedConversation?.outcome ?? null);
  const displayOutcomeReason = viewingStream
    ? (streamState.outcomeReason ?? null)
    : (selectedConversation?.outcomeReason ?? null);

  const members = groupConfig?.members ?? [];
  // For a live stream's planned tasks, which name their assignee by agent id
  // before any conversation document exists to map it.
  const rosterDisplayNames = Object.fromEntries(members.map((m) => [m.agentId, m.displayName]));
  const style = groupConfig?.style;

  // ─── Task board (TASK_FORCE, or any style with agent-filed tasks) ──
  // Two sources with different strengths: while this tab is actively streaming,
  // the SSE-fed plan carries statuses in real time and wins; once the run
  // pauses or settles, the persisted `taskList` wins — it is the richer record
  // (filed-by attribution, awarded bids, AWAITING_APPROVAL statuses) and the
  // stream stops updating anyway.
  const persistedTaskList =
    (selectedConversation?.taskList?.tasks?.length ?? 0) > 0
      ? selectedConversation!.taskList
      : null;
  // Live also covers the gap right after a stream settles, before the refetched
  // conversation (with its persisted list) has landed.
  const showLiveTaskBoard =
    viewingStream && !!streamState.taskPlan && (streamState.isStreaming || !persistedTaskList);
  const showPersistedTaskBoard = !!persistedTaskList && !showLiveTaskBoard;
  // TASK_FORCE runs open on an empty board while the moderator is still
  // planning, so the surface never looks like an ordinary chat that later
  // sprouts a board.
  const showTaskBoardPlaceholder =
    style === "TASK_FORCE" &&
    isStreaming &&
    streamIsForCurrentView &&
    !persistedTaskList &&
    !streamState.taskPlan;
  /**
   * Whether ANY task board wants to render. The transcript component owns the
   * scroll box and everything above it, so with an empty transcript the board
   * would otherwise be swapped out for the "Ready for discussion" placeholder —
   * exactly during the stream-start gap the placeholder board exists to cover.
   */
  const showAnyTaskBoard =
    showPersistedTaskBoard || showLiveTaskBoard || showTaskBoardPlaceholder;

  // ─── Ongoing-discussion signals ───────────────────────────────
  // Two ways a discussion can be running: this tab holds the SSE connection
  // (isStreaming), or the backend is still working on it and we only see it
  // through polling — after a reload, or when it was started elsewhere.
  // Deliberately not gated on hasStreamTranscript: the gap between "stream
  // opened" and the first group_start event would otherwise render the idle
  // "Ready for discussion" placeholder over a discussion that is under way.
  const viewingRunningConversation = isActiveConversationState(selectedConversation?.state);
  const streamingCurrentView = isStreaming && streamIsForCurrentView;
  const isOngoing = streamingCurrentView || viewingRunningConversation;
  /** Running server-side, but this tab isn't the one streaming it. */
  const isFollowingRemotely = isOngoing && !streamingCurrentView;
  /** A live stream is running for a conversation other than the one on screen.
   *  Requires an explicit selection — "nothing selected" means we are already
   *  looking at the stream, not away from it. */
  const liveElsewhere =
    isStreaming && !!streamState.conversationId && !!selectedConvId && !streamIsForCurrentView;

  // ─── Context-aware input mode ─────────────────────────────────
  const inputMode = useMemo((): "new" | "continue" | "disabled" => {
    if (isStreaming) return "disabled";
    if (!selectedConvId) return "new";
    if (!selectedConversation) return "disabled";
    const actions = selectedConversation.availableActions ?? [];
    if (actions.includes("continue")) return "continue";
    return "disabled";
  }, [isStreaming, selectedConvId, selectedConversation]);

  const disabledMessage = useMemo(() => {
    if (isStreaming) return t("groups.inputDisabledInProgress", "Discussion in progress…");
    if (!selectedConvId) return undefined;
    if (!selectedConversation) return t("common.loading", "Loading…");
    const state = selectedConversation.state;
    if (state === "CLOSED") return t("groups.inputDisabledClosed", "This discussion is closed");
    // Not "ended": a rejection is a decision someone made, and the Manager says so.
    if (state === "REJECTED") return t("groups.inputDisabledRejected", "This recommendation was rejected");
    if (state === "FAILED" || state === "CANCELLED") return t("groups.inputDisabledEnded", "This discussion has ended");
    if (state === "AWAITING_APPROVAL") return t("groups.inputDisabledApproval", "Awaiting approval…");
    if (state === "AWAITING_HUMAN_INPUT") return t("groups.inputDisabledHumanTurn", "Awaiting a member's turn…");
    if (state === "IN_PROGRESS" || state === "SYNTHESIZING") return t("groups.inputDisabledInProgress", "Discussion in progress…");
    if (state === "COMPLETED") {
      return isUnansweredOutcome(selectedConversation.outcome)
        ? t("groups.inputDisabledNoAnswer", "Discussion ended without an answer")
        : t("groups.inputDisabledCompleted", "Discussion completed");
    }
    return undefined;
  }, [isStreaming, selectedConvId, selectedConversation, t]);

  // ─── Shared artifacts (T2.6) ───────────────────────────────────
  // Only the single-conversation read carries them, and it is polled while
  // the discussion runs, so the panel follows a live session too.
  const artifacts = selectedConversation?.artifacts ?? [];
  const artifactCount = artifacts.length;
  useEffect(() => {
    if (artifactCount === 0) setShowArtifacts(false);
  }, [artifactCount]);

  // The team's evidence sheets. The server lets only editors and administrators
  // read them, so nobody else is asked; no sheets (or a refusal) shows no button.
  // A failure shows it: the panel says what went wrong and offers a retry.
  const evidence = useEvidenceSheets(boardId ?? "", canAuthor);
  const evidenceCount = canAuthor ? (evidence.data?.length ?? 0) : 0;
  const refused = (evidence.error as { status?: number } | null)?.status;
  const evidenceShown = canAuthor && (evidenceCount > 0 || (evidence.isError && refused !== 403 && refused !== 404));
  const evidenceStringsReady = useEvidenceStrings(evidenceShown);
  // A discussion polled to its end (no stream in this tab) may have written sheets.
  const { refetch: refetchEvidence } = evidence;
  const selectedState = selectedConversation?.state;
  useEffect(() => {
    if (canAuthor && selectedState) void refetchEvidence({ cancelRefetch: false });
  }, [selectedState, canAuthor, refetchEvidence]);
  // If the last sheet goes away, the panel closes rather than reopening by itself later.
  const evidenceGone = !evidenceShown && !evidence.isFetching;
  useEffect(() => {
    if (evidenceGone) setShowEvidence(false);
  }, [evidenceGone]);

  // ─── A member's turn and a decision, announced (T2.1) ──────────
  const pendingHuman =
    selectedConversation?.state === "AWAITING_HUMAN_INPUT" ? selectedConversation.pendingHumanInput ?? null : null;
  /** Whether the pending member is the person looking; unknown without a signed-in principal. */
  const viewerIsMember =
    pendingHuman && principal
      ? pendingHuman.memberId === user?.username || pendingHuman.memberId === user?.email
      : undefined;
  const teamAnnouncement = useMemo(() => {
    if (pendingHuman) {
      return viewerIsMember === false
        ? t("Workforce.board.announceOtherTurn", "The discussion is waiting for {{name}}.", { name: pendingHuman.displayName })
        : t("Workforce.board.announceYourTurn", "It's your turn in this discussion.");
    }
    if (displayDecision && hasDisplayableDecision(displayDecision)) {
      return decisionSummary(displayDecision)
        .map(([key, fallback, values]) => t(key, fallback, values))
        .join(" ");
    }
    return "";
  }, [pendingHuman, viewerIsMember, displayDecision, t]);

  // ─── Handlers ──────────────────────────────────────────────────
  const [refusedDraft, setRefusedDraft] = useState<{
    boardId?: string;
    message: string;
    attachments?: GroupAttachmentRef[];
  }>({ message: "" });
  const handleSend = useCallback(
    (question: string, attachments?: GroupAttachmentRef[]) => {
      if (!boardId) return;
      if (inputMode === "continue" && selectedConvId) {
        // Attachments are deliberately not forwarded: the backend shares files
        // with member agents only when a discussion starts and rejects a
        // continuation carrying any. `BoardInput` hides the affordance in this
        // mode, so there should be none to drop.
        // The stored document seeds the stream: the continue endpoint replays
        // nothing, so after a reload the live view would otherwise hold only
        // the new round.
        void continueStream(boardId, selectedConvId, question, selectedConversation);
        // Confirmed on the first frame, not on the click: a refused request
        // (a 409, a 403) used to toast "streaming live" over a failure. The
        // composer keeps the draft until this settles.
        return whenStreamAccepted(boardId).then((ok) => {
          if (ok) toast.success(t("groups.continueStreamStarted", "Continuation started — streaming live"));
          else toast.error(streamErrorOf(boardId) ?? t("common.error", "Something went wrong"));
          return ok;
        });
      }
      setSelectedConvId(null);
      void startStream(boardId, question, attachments);
      return whenStreamAccepted(boardId).then((ok) => {
        if (ok) {
          setRefusedDraft({ message: "" });
        } else {
          // The refused-start screen replaces the composer; hand the question
          // back when it returns (see `BoardInput.defaultMessage`).
          setRefusedDraft({ boardId, message: question, attachments });
          toast.error(streamErrorOf(boardId) ?? t("common.error", "Something went wrong"));
        }
        return ok;
      });
    },
    [boardId, inputMode, selectedConvId, selectedConversation, continueStream, startStream, setSelectedConvId, t],
  );

  // ─── A question handed to this team from elsewhere (T2.1, T2.2) ──
  // Home's composer with a team picked, or an @mention hand-off from a chat,
  // carries the question in router state (never the URL). It is taken once the
  // board is ready and dropped from the history entry, so a reload cannot start
  // it again. With nothing streaming here it starts a NEW session; while a
  // discussion streams it is held, on screen, until the person starts or
  // discards it — never started later on its own (a session costs money).
  const location = useLocation();
  const navigate = useNavigate();
  const initialTeamQuestion = useMemo(() => readInitialTeamQuestion(location.state), [location.state]);
  const takenTeamQuestionRef = useRef<typeof initialTeamQuestion>(null);
  const [heldQuestion, setHeldQuestion] = useState<InitialTeamQuestion | null>(null);
  const startTeamQuestion = useCallback(
    (q: InitialTeamQuestion) => {
      setSelectedConvId(null);
      void startStream(q.groupId, q.text);
      const accepted = whenStreamAccepted(q.groupId);
      // Linked from this start's own stream, wherever the person is by then.
      if (q.handoffId) void linkTeamHandoffWhenNamed(principal, q.handoffId, q.groupId, accepted);
      void accepted.then((ok) => {
        if (ok) return;
        // As for a typed question: hand it back when the composer returns.
        setRefusedDraft({ boardId: q.groupId, message: q.text });
        toast.error(streamErrorOf(q.groupId) ?? t("common.error", "Something went wrong"));
      });
    },
    [principal, setSelectedConvId, startStream, t],
  );
  useEffect(() => {
    const q = initialTeamQuestion;
    if (!q || takenTeamQuestionRef.current === q) return;
    if (!boardId || q.groupId !== boardId || configLoading || !groupConfig) return;
    takenTeamQuestionRef.current = q;
    navigate({ pathname: location.pathname, search: location.search }, { replace: true, state: null });
    if (isStreaming) setHeldQuestion(q);
    else startTeamQuestion(q);
  }, [initialTeamQuestion, boardId, configLoading, groupConfig, isStreaming, navigate, location.pathname, location.search, startTeamQuestion]);
  const shownHeldQuestion = heldQuestion && heldQuestion.groupId === boardId ? heldQuestion : null;
  // The marker above a session that a chat handed its question to.
  const handoffs = useWorkforceHandoffs(principal);
  const startedByHandoff = useMemo(
    () =>
      selectedConvId
        ? handoffs.find((h) => h.to.kind === "team" && h.to.id === boardId && h.to.conversationId === selectedConvId)
        : undefined,
    [handoffs, boardId, selectedConvId],
  );

  const handleSelectConversation = useCallback(
    (convId: string) => {
      setSelectedConvId(convId);
      setShowHistory(false);
    },
    [setSelectedConvId],
  );

  const startFresh = useCallback(() => {
    resetStream();
    setSelectedConvId(null);
    // Whichever slide-over was open is about the discussion being left behind.
    setShowHistory(false);
    setShowMembers(false);
    setShowArtifacts(false);
    setShowEvidence(false);
  }, [resetStream, setSelectedConvId]);

  /**
   * Which stop the confirmation dialog is asking about: `stop` (the Stop
   * button) or `new` ("+ New" while a discussion is streaming, which stops it
   * and then clears the board), and the discussion it addresses — fixed when
   * the dialog opens, so a selection that settles or changes while it is open
   * cannot redirect the cancel to another run. `targetId` undefined means this
   * tab's live stream.
   *
   * It belongs to the board it was asked on and is dismissed when the board
   * changes. Switching boards keeps this page mounted, and `cancelStream`
   * addresses the board on screen, so a confirmation carried over would send
   * the old board's discussion id under the new board's group — cancelling
   * nothing there and leaving the old run going.
   */
  const [confirmStop, setConfirmStop] = useState<{ kind: "stop" | "new"; targetId?: string } | null>(null);
  const [isStopping, setIsStopping] = useState(false);
  /**
   * "Stop and start new" was confirmed before `group_start` had named the
   * conversation, so the cancel is still pending. The board is cleared once it
   * lands, not left on the run the user chose to leave. Holds the board it was
   * asked on: the landing it waits for is that board's stream, and clearing
   * another board would discard what the user moved on to.
   *
   * `awaitStored` names a discussion whose end only the stored (polled)
   * document can confirm: one stopped without a stream here. A stream that
   * drops before its terminal event (`interrupted`) hands over to the same
   * wait. Until that document is terminal the board keeps the discussion on
   * screen — the server may still be finishing its current turn — and its end
   * is confirmed by a fresh read (`confirmedEnded`), never by the cached copy
   * alone: after a continuation that copy can still be the previous round's.
   *
   * `discussion` is the discussion being stopped (null while `group_start` has
   * not named it yet) and `selectedAt` what was selected when the user
   * confirmed. Selecting any other discussion meanwhile discards the pending
   * action, whichever way the wait ends.
   */
  const [newAfterCancel, setNewAfterCancel] = useState<{
    board: string;
    awaitStored: string | null;
    discussion: string | null;
    selectedAt: string | null;
    confirmedEnded?: boolean;
  } | null>(null);
  /** The pending action a fresh read is in flight for, so it is read once. */
  const freshReadFor = useRef<object | null>(null);
  /** The board on screen now, for a stop that settles after the user moved on. */
  const currentBoardRef = useRef(boardId);
  useEffect(() => {
    currentBoardRef.current = boardId;
    setConfirmStop(null);
    setNewAfterCancel(null);
  }, [boardId]);

  /**
   * The discussion on screen is running, whether or not this tab holds its
   * stream. A connection that dropped (`interrupted`) and a discussion adopted
   * from the stored list after a reload both run on without one, and both need
   * a Stop — and a "+ New" that asks first — as much as a live stream does.
   */
  const canStop = isStreaming || viewingRunningConversation;
  /**
   * The Stop button is about the discussion on screen: the stream when it is
   * the one on screen, otherwise the selected discussion if it is running. A
   * finished discussion browsed while another one streams gets no Stop — that
   * Stop would cancel a run the user is not looking at ("Back to live
   * discussion" leads to it).
   */
  const canStopView = streamingCurrentView || viewingRunningConversation;
  /**
   * What each stop addresses. `undefined` is this tab's stream before
   * `group_start` has named it; the stop is then deferred until it does.
   *
   * Stop cancels the discussion on screen: the stream when it is that one,
   * otherwise the selected discussion — including while ANOTHER discussion
   * streams here, which it must leave running. "+ New" stops the stream when
   * there is one, because clearing the board detaches from it; only without
   * one does it stop the selection.
   */
  const streamTargetId = streamState.conversationId ?? undefined;
  const selectedRunningId = viewingRunningConversation ? (selectedConversation?.id ?? undefined) : undefined;
  const stopTargetId = streamingCurrentView ? streamTargetId : selectedRunningId;
  const newTargetId = isStreaming ? streamTargetId : selectedRunningId;

  /**
   * Cancel the running discussion on the server.
   *
   * Stop and "+ New" used to close this tab's connection and nothing else: the
   * discussion went on running and spending, the board froze on the aborted
   * stream while still saying new answers would appear, and "+ New" could start
   * a second run beside it. Returns whether the discussion is no longer running.
   */
  const stopDiscussion = useCallback(async (targetId: string | undefined): Promise<boolean | "stopping"> => {
    setIsStopping(true);
    try {
      const outcome = await cancelStream(targetId);
      if (outcome === "cancelled") {
        toast.success(t("hitl.discussionCancelled", "Discussion cancelled"));
      } else if (outcome === "stopping") {
        // 202: the server stops it once its current turn is done. Not cancelled yet — it
        // may still finish first — so the stream (or the stored document) says
        // how it ended.
        toast.info(t("hitl.discussionStopping", "Stopping the discussion — it ends once the current turn is done"));
        if (boardId) queryClient.invalidateQueries({ queryKey: [...GROUP_CONVERSATIONS_KEY, boardId] });
        return "stopping";
      } else if (outcome === "alreadyEnded") {
        // A 409 also means the cancel lost a state race on a paused discussion
        // (an approval, resume or timeout landed first). The stored state says
        // which: "already ended" is only claimed when it has. Until it has, the
        // Stop did not take effect — Stop stays on offer, and "Stop and start
        // new" does not clear the board.
        const gcId = targetId ?? streamState.conversationId;
        const after = boardId && gcId ? await stateAfterConflict(boardId, gcId) : "unknown";
        if (after !== "ended") {
          toast.error(
            after === "going"
              ? t(
                  "Workforce.board.stopRaced",
                  "The discussion changed state as you stopped it and is still going. Try Stop again.",
                )
              : t(
                  "Workforce.board.stopUnconfirmed",
                  "Could not confirm that the discussion stopped. Check its state and try Stop again.",
                ),
          );
          if (boardId) queryClient.invalidateQueries({ queryKey: [...GROUP_CONVERSATIONS_KEY, boardId] });
          return false;
        }
        toast.info(t("Workforce.board.alreadyEnded", "The discussion had already ended."));
      }
      if (boardId) queryClient.invalidateQueries({ queryKey: [...GROUP_CONVERSATIONS_KEY, boardId] });
      return outcome !== "pending";
    } catch (err) {
      toast.error(
        t("Workforce.board.stopFailed", "Could not stop the discussion: {{error}}", {
          error: getErrorMessage(err),
        }),
      );
      return false;
    } finally {
      setIsStopping(false);
    }
  }, [cancelStream, streamState.conversationId, boardId, queryClient, t]);

  // A Stop pressed before `group_start` is sent later, from the stream, so its
  // failure cannot reach the catch above. Reported the same way, as a failed
  // Stop: the discussion is still running, and the stream's `error` banner would
  // have read as the discussion itself failing.
  useEffect(() => {
    if (!streamState.cancelError) return;
    toast.error(
      t("Workforce.board.stopFailed", "Could not stop the discussion: {{error}}", {
        error: streamState.cancelError,
      }),
    );
    clearCancelError();
  }, [streamState.cancelError, clearCancelError, t]);

  const handleNewDiscussion = useCallback(() => {
    // A running discussion is stopped first, and only after asking: "+ New"
    // alone must not leave it spending in the background.
    if (canStop) {
      setConfirmStop({ kind: "new", targetId: newTargetId });
      return;
    }
    startFresh();
  }, [canStop, newTargetId, startFresh]);

  const handleConfirmStop = useCallback(async () => {
    if (!confirmStop) return;
    const { kind, targetId } = confirmStop;
    const askedOn = boardId;
    const pendingBefore = !streamState.conversationId && isStreaming;
    // What is being stopped, and what was on screen: a later change of
    // selection is the user moving on, and discards the pending "new".
    const discussion = targetId ?? streamState.conversationId ?? null;
    const selectedAt = selectedConvId;
    const stopped = await stopDiscussion(targetId);
    // The user moved to another board while the cancel was in flight: the
    // board change already dismissed the dialog, and clearing now would clear
    // the board they are looking at instead of the one they asked about.
    if (currentBoardRef.current !== askedOn) return;
    setConfirmStop(null);
    if (kind !== "new") return;
    if (stopped === "stopping") {
      // Still running until its next turn: a live stream is left to deliver how
      // it ended, and the new discussion starts once it has.
      // Only when the stopped discussion is the one this tab streams; a stopped
      // background one has no stream to wait for.
      const streamsStopped = isStreaming && (!targetId || targetId === streamState.conversationId);
      // A stopped background one has no stream to wait for, but is not over
      // either: its stored document says when it is.
      if (askedOn && (streamsStopped || targetId)) {
        setNewAfterCancel({ board: askedOn, awaitStored: streamsStopped ? null : targetId!, discussion, selectedAt });
      } else startFresh();
    } else if (stopped) startFresh();
    else if (pendingBefore && askedOn) setNewAfterCancel({ board: askedOn, awaitStored: null, discussion, selectedAt });
  }, [confirmStop, boardId, stopDiscussion, startFresh, streamState.conversationId, isStreaming, selectedConvId]);

  // The pending cancel has landed (or the run ended some other way): the
  // stream is no longer running, so the new discussion the user asked for can
  // start. A cancel that failed leaves the stream running and drops the intent
  // — the discussion was not stopped, so nothing should be cleared.
  useEffect(() => {
    if (!newAfterCancel || newAfterCancel.board !== boardId) return;
    // The user selected another discussion meanwhile: the board is theirs now,
    // however the stopped one ends. The one change that is not theirs is the
    // board selecting the stopped discussion once `group_start` named it.
    const stoppedId = newAfterCancel.discussion ?? streamState.conversationId;
    if (selectedConvId !== newAfterCancel.selectedAt && selectedConvId !== stoppedId) {
      setNewAfterCancel(null);
      return;
    }
    // A stream that dropped before its terminal event says nothing about how the
    // run ended, and neither does a 202 for a discussion this tab does not
    // stream: only the stored document, polled while it runs, can confirm it.
    const awaited =
      newAfterCancel.awaitStored ??
      (streamState.interrupted && !streamState.isStreaming ? streamState.conversationId : null);
    if (awaited) {
      if (selectedConvId !== awaited) {
        setNewAfterCancel(null);
        return;
      }
      if (newAfterCancel.confirmedEnded) {
        setNewAfterCancel(null);
        startFresh();
        return;
      }
      if (selectedConversation?.id !== awaited || !isTerminalGroupState(selectedConversation.state)) return;
      // The cached copy can still be the previous round's (a continuation does
      // not touch it), so its end is confirmed by a fresh read. One that reports
      // the run still going updates the cache, which polls again until it ends.
      if (freshReadFor.current === newAfterCancel || !boardId) return;
      const pending = newAfterCancel;
      freshReadFor.current = pending;
      void queryClient
        .fetchQuery({
          queryKey: [...GROUP_CONVERSATIONS_KEY, boardId, awaited],
          queryFn: () => getGroupConversation(boardId, awaited),
          staleTime: 0,
        })
        .then((doc) => {
          if (!isTerminalGroupState(doc.state)) return;
          setNewAfterCancel((current) => (current === pending ? { ...current, confirmedEnded: true } : current));
        })
        // A failed read confirms nothing: the board keeps the discussion.
        .catch(() => undefined)
        .finally(() => {
          if (freshReadFor.current === pending) freshReadFor.current = null;
        });
      return;
    }
    if (streamState.cancelRequested || streamState.stopping) return;
    setNewAfterCancel(null);
    if (!streamState.isStreaming) startFresh();
  }, [
    newAfterCancel,
    boardId,
    streamState.cancelRequested,
    streamState.stopping,
    streamState.isStreaming,
    streamState.interrupted,
    streamState.conversationId,
    selectedConvId,
    selectedConversation?.id,
    selectedConversation?.state,
    startFresh,
    queryClient,
  ]);

  // ─── Lifecycle mutations ──────────────────────────────────────
  const invalidateConversations = useCallback(() => {
    if (boardId) {
      queryClient.invalidateQueries({ queryKey: [...GROUP_CONVERSATIONS_KEY, boardId] });
    }
  }, [boardId, queryClient]);

  const followupMutation = useMutation({
    mutationFn: ({
      gcId,
      targetAgentId,
      question,
    }: {
      gcId: string;
      targetAgentId: string;
      question: string;
    }) => followupGroupMember(boardId!, gcId, question, targetAgentId),
    onSuccess: () => {
      toast.success(t("groups.followupSent", "Follow-up sent"));
      invalidateConversations();
    },
    onError: (err) => toast.error(getErrorMessage(err)),
  });

  const closeMutation = useMutation({
    mutationFn: ({ gcId }: { gcId: string }) =>
      closeGroupConversation(boardId!, gcId),
    onSuccess: () => {
      toast.success(t("groups.discussionClosed", "Discussion closed"));
      invalidateConversations();
    },
    onError: (err) => toast.error(getErrorMessage(err)),
  });

  const handleFollowupMember = useCallback(
    (targetAgentId: string, question: string) => {
      if (!boardId || !selectedConvId) return;
      // Settles to whether it landed, so the composer keeps the question on a
      // failure (the mutation's own onError has already toasted it).
      return followupMutation
        .mutateAsync({ gcId: selectedConvId, targetAgentId, question })
        .then(() => true, () => false);
    },
    [boardId, selectedConvId, followupMutation],
  );

  const handleCloseConversation = useCallback(() => {
    if (!boardId || !selectedConvId) return;
    closeMutation.mutate({ gcId: selectedConvId });
  }, [boardId, selectedConvId, closeMutation]);

  // I6 — a HUMAN member's turn. Unlike the approval pause below (which is a
  // governance decision and deliberately lives only on the Manager page), this
  // is a member SPEAKING: the board is where participants are, so the submit
  // form belongs here rather than behind a link to another surface.
  const submitHumanInputMutation = useSubmitHumanInput();
  const handleSubmitHumanInput = useCallback(
    (memberId: string, content: string, choice?: string) => {
      if (!boardId || !selectedConvId) return;
      submitHumanInputMutation.mutate(
        { groupId: boardId, gcId: selectedConvId, memberId, content, choice },
        {
          onSuccess: () => toast.success(t("groups.humanTurnSubmitted", "Your response was recorded")),
          onError: (err) =>
            toast.error(
              isApiError(err) && err.status === 403
                ? t(
                    "Workforce.board.humanTurnForbidden",
                    "Only the member whose turn it is, or an administrator, can answer this turn.",
                  )
                : getErrorMessage(err),
            ),
        },
      );
    },
    [boardId, selectedConvId, submitHumanInputMutation, t],
  );

  const actionPending =
    followupMutation.isPending ||
    closeMutation.isPending;


  // ─── Loading state ─────────────────────────────────────────────
  if (configLoading || !boardId) {
    return (
      <div className="flex h-full items-center justify-center p-8">
        <div className="w-full max-w-md space-y-4">
          <Skeleton className="h-8 w-3/4 mx-auto" />
          <Skeleton className="h-40 w-full rounded-xl" />
          <Skeleton className="h-12 w-full rounded-xl" />
        </div>
      </div>
    );
  }

  // A team the caller may not open: without this the board rendered empty, with
  // a composer whose every request was refused.
  if (forbidden) {
    return (
      <div className="flex h-full items-center justify-center p-8" data-testid="board-no-access">
        <div className="text-center max-w-md">
          <p className="text-sm text-destructive mb-2">
            {t("Workforce.board.noAccess", "You don't have access to this agent team.")}
          </p>
          <div className="mt-4 flex items-center justify-center gap-2">
            <Button size="sm" asChild>
              <AppLink to="/workforce">{t("notFound.backToWorkforce", "Back to Workforce")}</AppLink>
            </Button>
          </div>
        </div>
      </div>
    );
  }

  // ─── Error state ───────────────────────────────────────────────
  // A discussion that could not even start (the request was refused). The
  // error lives in the per-board stream store, which outlives navigation, so
  // this screen used to be a dead end: no way back to the composer short of a
  // full reload. Starting over clears it.
  if (streamState.error && !hasStreamTranscript) {
    return (
      <div className="flex h-full items-center justify-center p-8" data-testid="board-start-error">
        <div className="text-center max-w-md">
          <p className="text-sm text-destructive mb-2">
            {t("Workforce.board.error", "Something went wrong")}
          </p>
          <p className="text-xs text-muted-foreground">{streamState.error}</p>
          <div className="mt-4 flex items-center justify-center gap-2">
            <Button size="sm" onClick={startFresh} data-testid="board-error-start-over">
              {t("Workforce.board.startOver", "Start over")}
            </Button>
            {conversations && conversations.length > 0 && (
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  resetStream();
                  setShowEvidence(false);
                  setShowHistory(true);
                }}
              >
                {t("Workforce.board.viewSessions", "View past discussions")}
              </Button>
            )}
          </div>
        </div>
      </div>
    );
  }

  return (
    <div className="flex flex-1 min-h-0 flex-col relative">
      {/* Action bar */}
      {/* The title gives way first (it wraps, so the whole name is readable without
          a pointer); where even that is not enough, the actions take a second line
          rather than leave the screen. */}
      <div className="flex flex-wrap items-center justify-between gap-2 ps-4 pe-4 py-2 border-b border-border">
        <div className="flex min-w-40 flex-1 items-center gap-2">
          <AppLink
            to="/workforce"
            className="flex h-7 w-7 shrink-0 items-center justify-center rounded-md text-muted-foreground hover:bg-muted hover:text-foreground transition-colors"
            aria-label={t("Workforce.back", "Back")}
          >
            <ChevronLeft className="h-4 w-4 rtl:rotate-180" />
          </AppLink>
          <h2 className="min-w-0 wrap-anywhere text-sm font-semibold text-foreground" data-testid="board-team-name">
            {groupConfig?.name ?? t("Workforce.board.title", "Agent team")}
          </h2>

          {/* Announcement channel for the badge below. Mounted unconditionally:
              a live region inserted together with its content is usually not
              announced, and this also carries the running hint, which is
              otherwise title-only and so invisible to keyboard and touch. */}
          <span className="sr-only" role="status">
            {isOngoing
              ? isFollowingRemotely
                ? t(
                    "Workforce.board.runningHint",
                    "This discussion is still running — new answers appear automatically.",
                  )
                : t("Workforce.board.live", "Live")
              : ""}
          </span>

          {/* Said politely when a member's turn opens or the team decides —
              the two moments a person following the discussion acts on. */}
          <span className="sr-only" role="status" data-testid="board-team-announcement">
            {teamAnnouncement}
          </span>

          {/* Ongoing indicator — the discussion is running, whether this tab is
              streaming it or only polling for it after a reload. */}
          {isOngoing && (
            <span
              className={cn(
                "flex shrink-0 items-center gap-1.5 rounded-full ps-2 pe-2.5 py-0.5",
                "border border-primary/30 bg-primary/10 text-xs font-medium text-primary",
              )}
              data-testid="board-live-badge"
              title={
                isFollowingRemotely
                  ? t(
                      "Workforce.board.runningHint",
                      "This discussion is still running — new answers appear automatically.",
                    )
                  : undefined
              }
            >
              <span className="inline-block h-2 w-2 rounded-full bg-primary animate-pulse" />
              {isFollowingRemotely
                ? t("Workforce.board.running", "In progress")
                : t("Workforce.board.live", "Live")}
              {!isFollowingRemotely && streamState.currentPhase?.name && (
                <span className="max-sm:hidden font-normal text-primary/70">
                  · {streamState.currentPhase.name}
                </span>
              )}
            </span>
          )}

          {/* A discussion is streaming, but the user is looking at another one */}
          {liveElsewhere && (
            <Button
              variant="ghost"
              size="sm"
              className="h-6 gap-1 text-xs text-primary"
              onClick={() => setSelectedConvId(streamState.conversationId)}
              data-testid="back-to-live-btn"
            >
              <span className="inline-block h-2 w-2 rounded-full bg-primary animate-pulse" />
              {t("Workforce.board.backToLive", "Back to live discussion")}
            </Button>
          )}
        </div>

        <div className="ms-auto flex max-w-full flex-wrap items-center justify-end gap-1">
          {canStopView && (
            <Button
              variant="ghost"
              size="sm"
              onClick={() => setConfirmStop({ kind: "stop", targetId: stopTargetId })}
              disabled={isStopping || (streamingCurrentView && (streamState.cancelRequested || streamState.stopping))}
              className="text-destructive gap-1"
              data-testid="board-stop-btn"
            >
              <StopIcon />
              {isStopping || (streamingCurrentView && (streamState.cancelRequested || streamState.stopping))
                ? t("Workforce.board.stopping", "Stopping…")
                : t("Workforce.board.stop", "Stop")}
            </Button>
          )}
          <Button
            variant="ghost"
            size="sm"
            onClick={handleNewDiscussion}
            className="gap-1"
            aria-label={t("Workforce.board.newDiscussion", "New Discussion")}
            data-testid="new-discussion-btn"
          >
            <Plus className="h-4 w-4" />
            <span className="hidden sm:inline text-xs">{t("groups.newShort", "New")}</span>
          </Button>
          <Button
            variant="ghost"
            size="icon"
            onClick={() => {
              if (!showMembers) panelTriggerRef.current = document.activeElement as HTMLElement;
              setShowMembers((v) => !v);
              setShowHistory(false);
              setShowArtifacts(false);
              setShowEvidence(false);
            }}
            className={cn("h-8 w-8", showMembers && "bg-primary/10")}
            aria-label={t("Workforce.board.members", "Members")}
            aria-expanded={showMembers}
            data-testid="members-toggle"
          >
            <UsersIcon />
          </Button>
          <Button
            variant="ghost"
            size="icon"
            onClick={() => {
              if (!showHistory) panelTriggerRef.current = document.activeElement as HTMLElement;
              setShowHistory((v) => !v);
              setShowMembers(false);
              setShowArtifacts(false);
              setShowEvidence(false);
            }}
            className={cn("h-8 w-8", showHistory && "bg-primary/10")}
            aria-label={t("Workforce.board.sessions", "Discussions")}
            aria-expanded={showHistory}
            data-testid="sessions-toggle"
          >
            <ClockIcon />
          </Button>
          {artifactCount > 0 && (
            <Button
              variant="ghost"
              size="sm"
              onClick={() => {
                if (!showArtifacts) panelTriggerRef.current = document.activeElement as HTMLElement;
                setShowArtifacts((v) => !v);
                setShowMembers(false);
                setShowHistory(false);
                setShowEvidence(false);
              }}
              className={cn("h-8 gap-1 px-2", showArtifacts && "bg-primary/10")}
              aria-label={t("Workforce.board.artifacts", "Shared artifacts ({{n}})", { n: artifactCount })}
              aria-expanded={showArtifacts}
              data-testid="artifacts-toggle"
            >
              <FileStack className="h-4 w-4" aria-hidden="true" />
              <span className="text-xs tabular-nums">{artifactCount}</span>
            </Button>
          )}
          {(evidenceShown || showEvidence) && evidenceStringsReady && (
            <Button
              variant="ghost"
              size="sm"
              onClick={() => {
                if (!showEvidence) panelTriggerRef.current = document.activeElement as HTMLElement;
                setShowEvidence((v) => !v);
                setShowMembers(false);
                setShowHistory(false);
                setShowArtifacts(false);
              }}
              className={cn("h-8 gap-1 px-2", showEvidence && "bg-primary/10")}
              aria-label={evidenceCount ? t("Workforce.board.evidence", "Evidence sheets ({{n}})", { n: evidenceCount }) : t("evidence.title", "Evidence sheets")}
              aria-expanded={showEvidence}
              data-testid="evidence-toggle"
            >
              <ListChecks className="h-4 w-4" aria-hidden="true" />
              <span className="text-xs tabular-nums">{evidenceCount || "!"}</span>
            </Button>
          )}
          <ExportMenu
              conversation={selectedConversation ?? null}
              groupName={groupConfig?.name}
            />
            {/* Team settings change the group — authors only. */}
            {canAuthor && (
            <AppLink
              to={`/workforce/${boardId}/settings?version=${version}`}
              className={cn(
                "inline-flex items-center justify-center rounded-md h-8 w-8 transition-colors",
                "hover:bg-muted text-muted-foreground",
                "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              )}
              aria-label={t("Workforce.settings.title", "Settings")}
              data-testid="board-settings-link"
            >
              <SettingsIcon />
            </AppLink>
            )}
            <Button
              variant="ghost"
              size="icon"
              onClick={() => setShowConfig((v) => !v)}
              className={cn("h-8 w-8 max-xl:hidden", showConfig && "bg-primary/10")}
              aria-label={t("Workforce.board.toggleConfig", "Toggle details panel")}
              aria-expanded={showConfig}
            >
              {showConfig ? <PanelRightClose className="h-4 w-4" /> : <PanelRightOpen className="h-4 w-4" />}
            </Button>
          </div>
      </div>

      {/* `relative` so the slide-over panels below overlay the board CONTENT and
          leave the action bar above them clickable. */}
      <div className="relative flex flex-1 min-h-0">
        {/* Main content — transcript + input.
            `min-w-0` is load-bearing: a flex item defaults to `min-width: auto`,
            so one unbreakable line in a transcript entry — a judge's verdict
            printed as a single-line JSON string, a stack trace, a long URL —
            sizes this column to its content instead of to the row. The row then
            pushed the config panel, the composer's Send button and every
            per-message action thousands of pixels off-screen, where `MAIN`'s
            `overflow-hidden` clipped them away with nothing to scroll to. */}
        <div className="flex flex-1 min-w-0 min-h-0 flex-col">
          {shownHeldQuestion && (
            <div
              className="mx-4 mt-2 flex flex-wrap items-center gap-2 rounded-xl border border-primary/30 bg-primary/5 px-3 py-2 text-xs text-foreground"
              role="status"
              data-testid="board-held-question"
            >
              <span className="min-w-0 flex-1" dir="auto">
                {t(
                  "Workforce.board.heldQuestion",
                  "A discussion is already running here, so your question “{{question}}” has not started. Start it once that one has ended, or stop it first.",
                  { question: shownHeldQuestion.text },
                )}
              </span>
              <Button
                size="sm"
                disabled={isStreaming}
                onClick={() => {
                  const q = shownHeldQuestion;
                  setHeldQuestion(null);
                  startTeamQuestion(q);
                }}
                data-testid="board-held-question-start"
              >
                {t("Workforce.board.heldQuestionStart", "Start it")}
              </Button>
              <Button
                size="sm"
                variant="ghost"
                onClick={() => setHeldQuestion(null)}
                data-testid="board-held-question-discard"
              >
                {t("Workforce.board.heldQuestionDiscard", "Discard")}
              </Button>
            </div>
          )}
          {startedByHandoff && (
            <div className="flex justify-center px-4 pt-2 text-xs text-muted-foreground" data-testid="board-handoff-marker">
              <div className="max-w-[min(90%,40rem)] rounded-2xl border border-border bg-muted/40 px-3 py-1">
                <HandoffTargetMarker handoff={startedByHandoff} />
              </div>
            </div>
          )}
          {/* Transcript area — BoardTranscript owns the scroll box so it can
              keep itself pinned to the newest message while streaming. */}
          {displayTranscript.length > 0 || showAnyTaskBoard ? (
            <DiscussionPanel
              className="flex-1 min-h-0"
              surface="workforce-board"
              conversation={selectedConversation ?? null}
              streamState={viewingStream ? streamState : undefined}
              configPhases={groupConfig?.phases}
              rosterDisplayNames={rosterDisplayNames}
              style={groupConfig?.style}
              outcome={
                hasDisplayableDecision(displayDecision) ? (
                  <DecisionRecordCard decision={displayDecision} />
                ) : undefined
              }
              extras={
                <>
                  {/* Reuses the states computed above rather than deciding
                      again. The board normally renders these inside the
                      transcript header, which Overview mode unmounts — so a
                      TASK_FORCE discussion would lose the surface its style
                      recipe puts first. */}
                  {showPersistedTaskBoard && (
                    <PersistedTaskBoard
                      taskList={persistedTaskList!}
                      memberDisplayNames={selectedConversation?.memberDisplayNames}
                    />
                  )}
                  {showLiveTaskBoard && (
                    <TaskBoard
                      taskPlan={streamState.taskPlan}
                      tasksInProgress={streamState.tasksInProgress}
                      tasksCompleted={streamState.tasksCompleted}
                      taskVerifications={streamState.taskVerifications}
                      isStreaming={isStreaming}
                    />
                  )}
                  <DiscussionInsights
                    conversation={selectedConversation}
                    retroRecorded={streamingCurrentView ? streamState.retroRecorded : undefined}
                    artifactUpdates={streamingCurrentView ? streamState.artifactUpdates : undefined}
                    teamHandoffs={streamingCurrentView ? streamState.teamHandoffs : undefined}
                  />
                </>
              }
              transcript={
                <BoardTranscript
                  transcript={displayTranscript}
                  boardId={boardId}
                  synthesizedAnswer={displaySynthesis}
                  isLive={isOngoing}
                  outcome={displayOutcome}
                  outcomeReason={displayOutcomeReason}
                  state={viewingStream ? streamState.state : selectedConversation?.state}
                  // Not on the stream: the state stands in for it there.
                  answeredRounds={viewingStream ? undefined : selectedConversation?.answeredRounds}
                  className="flex-1 min-h-0 ps-4 pe-4 pt-4 pb-4"
                  // Debate verdict / vote tally / agreement, with minority report.
                  decision={displayDecision}
                  memberDisplayNames={selectedConversation?.memberDisplayNames ?? rosterDisplayNames}
                  // A pre-configured plan is recorded as a one-line summary; the
                  // tasks it stands for live in the group's config.
                  preConfiguredTasks={groupConfig?.tasks}
                  // Per-phase convergence checks (I2) — live-stream state only.
                  convergence={viewingStream ? streamState.convergence : undefined}
                  // Task board + artifacts / negotiation ledger / windowing summary,
                  // plus the live retro + artifact-write badges. Same shared
                  // components the Manager transcript and history viewer use. Passed
                  // as a header so it scrolls with the transcript rather than
                  // sitting pinned.
                  header={
                    <>
                      {showPersistedTaskBoard && (
                        <PersistedTaskBoard
                          taskList={persistedTaskList!}
                          memberDisplayNames={selectedConversation?.memberDisplayNames}
                        />
                      )}
                      {showLiveTaskBoard && (
                        <TaskBoard
                          taskPlan={streamState.taskPlan}
                          tasksInProgress={streamState.tasksInProgress}
                          tasksCompleted={streamState.tasksCompleted}
                          taskVerifications={streamState.taskVerifications}
                          isStreaming={isStreaming}
                        />
                      )}
                      {showTaskBoardPlaceholder && (
                        <TaskBoard
                          taskPlan={null}
                          tasksInProgress={new Set<string>()}
                          tasksCompleted={new Set<string>()}
                          taskVerifications={new Map()}
                          isStreaming={true}
                        />
                      )}
                      <DiscussionInsights
                        conversation={selectedConversation}
                        retroRecorded={streamingCurrentView ? streamState.retroRecorded : undefined}
                        artifactUpdates={streamingCurrentView ? streamState.artifactUpdates : undefined}
                        teamHandoffs={streamingCurrentView ? streamState.teamHandoffs : undefined}
                      />
                    </>
                  }
                />
              }
            />
          ) : (
            <div className="flex flex-1 min-h-0 items-center justify-center ps-4 pe-4">
              <div className="text-center max-w-sm">
                {/* A discussion is running but hasn't produced anything we can
                    render yet (e.g. straight after a reload) — don't pretend
                    the board is idle. */}
                {isOngoing ? (
                  <>
                    <p className="flex items-center justify-center gap-2 text-lg font-medium text-foreground mb-1">
                      <span className="inline-block h-2 w-2 rounded-full bg-primary animate-pulse" />
                      {t("Workforce.board.startingTitle", "Discussion in progress")}
                    </p>
                    <p className="text-sm text-muted-foreground">
                      {t(
                        "Workforce.board.startingDescription",
                        "Your agent team is working on it — answers appear here as they come in.",
                      )}
                    </p>
                  </>
                ) : (
                  <>
                <p className="text-lg font-medium text-foreground mb-1" data-testid="board-ready">
                  {t("Workforce.board.emptyTitle", "Ready for discussion")}
                </p>
                <p className="text-sm text-muted-foreground">
                  {t(
                    "Workforce.board.emptyDescription",
                    "Ask a question and your agent team will discuss it.",
                  )}
                </p>
                  </>
                )}
                {conversations && conversations.length > 0 && (
                  <Button
                    variant="ghost"
                    size="sm"
                    className="mt-3 text-primary"
                    data-testid="board-view-past"
                    onClick={() => {
                      setShowEvidence(false);
                      setShowHistory(true);
                    }}
                  >
                    {/* Opens the Sessions panel — label it as such now that the
                        separate history page is no longer linked from here. */}
                    {t("Workforce.board.viewSessions", "View past discussions")}
                  </Button>
                )}
              </div>
            </div>
          )}

          {/* Streaming error banner (inline, when transcript is visible) */}
          {streamState.error && hasStreamTranscript && (
            <div className="mx-4 mb-3 rounded-xl border border-destructive/30 bg-destructive/10 p-3">
              <p className="text-xs text-destructive">{streamState.error}</p>
            </div>
          )}

          {/* The live connection dropped without the server saying the run
              ended. It may still be going, so this is a notice, not an error:
              the board follows the stored discussion from here. */}
          {streamState.interrupted && streamIsForCurrentView && (
            <div
              className="mx-4 mb-3 rounded-xl border border-warning/30 bg-warning/5 p-3"
              role="status"
              data-testid="board-stream-interrupted"
            >
              <p className="text-xs text-muted-foreground">
                {t(
                  "Workforce.board.streamInterrupted",
                  "The live connection was lost. Showing the saved discussion, which keeps updating while it runs.",
                )}
              </p>
            </div>
          )}

      {/* Post-COMPLETED lifecycle actions (followup, close) */}
      {!isStreaming &&
        selectedConversation &&
        (selectedConversation.availableActions?.length ?? 0) > 0 && (
          <DiscussionActions
            availableActions={selectedConversation.availableActions!}
            members={members}
            isPending={actionPending}
            onFollowup={handleFollowupMember}
            onCloseDiscussion={handleCloseConversation}
          />
        )}

      {/* A HUMAN member's turn is up (I6). Contrast with the approval pause
          below, which is routed to the Manager: this one is answerable right
          here, because it is the member's own contribution rather than a
          decision about someone else's. */}
      {selectedConversation?.state === "AWAITING_HUMAN_INPUT" &&
        selectedConversation.pendingHumanInput && (
          <div className="mx-4 mb-2">
            <HumanTurnBanner
              displayName={selectedConversation.pendingHumanInput.displayName}
              renderedPrompt={selectedConversation.pendingHumanInput.renderedPrompt}
              pausedPhaseName={selectedConversation.pausedPhaseName}
              pauseKey={`${selectedConversation.id}:${selectedConversation.pendingHumanInput.requestedAt ?? ""}:${selectedConversation.pendingHumanInput.memberId}`}
              requestedAt={selectedConversation.pendingHumanInput.requestedAt}
              turnTimeout={pendingTurnTimeout(
                selectedConversation.pendingHumanInput,
                selectedConversation.hitlApprovalTimeout,
                groupConfig?.humanMemberConfig?.turnTimeout,
              )}
              viewerIsMember={viewerIsMember}
              isSubmitting={submitHumanInputMutation.isPending}
              options={tieBreakOptions(selectedConversation.pendingHumanInput)}
              task={pendingHumanTask(selectedConversation)}
              onSubmit={(content, choice) =>
                handleSubmitHumanInput(selectedConversation.pendingHumanInput!.memberId, content, choice)
              }
            />
          </div>
        )}

      {/* A discussion paused for approval cannot be advanced from this surface:
          approve/reject lives on the Manager's group page. Without this the board
          showed a greyed-out composer reading "Awaiting approval…" and no route
          to the control that unblocks it, leaving the user stuck with no clue
          where to look. */}
      {selectedConversation?.state === "AWAITING_APPROVAL" && (
        <div
          className="mx-4 mb-2 flex items-center gap-2 rounded-lg border border-warn-500/30 bg-warn-500/5 px-3 py-2 text-xs"
          data-testid="board-awaiting-approval-banner"
        >
          <ShieldAlert className="h-3.5 w-3.5 shrink-0 text-warn-500" />
          <span className="flex-1 text-muted-foreground">
            {t(
              "Workforce.board.awaitingApprovalHint",
              "This discussion is paused for human approval.",
            )}
          </span>
          <AppLink
            // The paused discussion's id rides along: without it the group page
            // opens its NEWEST discussion, which is not necessarily this one.
            to={`/manage/groups/${boardId}?${new URLSearchParams({
              ...(version ? { version: String(version) } : {}),
              conversation: selectedConversation.id,
            }).toString()}`}
            className="font-medium text-warn-500 underline-offset-2 hover:underline"
            data-testid="board-awaiting-approval-review"
          >
            {t("Workforce.board.reviewInManager", "Review it")}
          </AppLink>
        </div>
      )}

      {/* Input bar */}
      <BoardInput
        // Keyed by board: this page stays mounted when the route moves to
        // another board, and a draft (typed or handed back after a refused
        // start) belongs to the board it was written for.
        key={boardId}
        defaultMessage={refusedDraft.boardId === boardId ? refusedDraft.message : ""}
        defaultAttachments={refusedDraft.boardId === boardId ? refusedDraft.attachments : undefined}
        onSend={handleSend}
        disabled={inputMode === "disabled"}
        mode={inputMode === "continue" ? "continue" : "new"}
        disabledMessage={disabledMessage}
      />
        </div>

        {/* Config panel — right sidebar, read-only */}
        {showConfig && groupConfig && (
          <div className="w-72 shrink-0 border-s border-border bg-card overflow-hidden flex flex-col max-xl:hidden">
            <div className="p-3 border-b border-border flex items-center justify-between">
              <h3 className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
                {t("Workforce.board.details", "Details")}
              </h3>
              <button
                type="button"
                onClick={() => setShowConfig(false)}
                className="p-0.5 rounded hover:bg-secondary/50 text-muted-foreground hover:text-foreground transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                aria-label={t("Workforce.board.hideConfig", "Hide details panel")}
                data-testid="board-config-hide"
              >
                <PanelRightClose className="h-3.5 w-3.5" />
              </button>
            </div>
            <GroupConfigPanel
              config={groupConfig}
              className="flex-1 min-h-0"
            />
          </div>
        )}

      {/* Members sheet slide-over */}
      {showMembers && (
        <>
          <div
            className="absolute inset-0 z-30 bg-black/30"
            onClick={() => {
              setShowMembers(false);
              requestAnimationFrame(() => panelTriggerRef.current?.focus());
            }}
            aria-hidden="true"
          />
          {/* A non-modal drawer over the board content — see the note on the
              Escape handler for why it is neither `aria-modal` nor trapped. */}
          <div
            ref={membersRef}
            role="dialog"
            aria-label={t("Workforce.board.membersPanel", "Members panel")}
            data-testid="members-panel"
            className={cn(
              "absolute inset-y-0 end-0 z-40 w-80",
              "bg-card",
              "border-s border-border",
              "shadow-xl",
              "animate-[br-fade-in_200ms_ease-out]",
            )}
          >
            <MembersSheet
              members={members}
              boardId={boardId}
              moderatorId={groupConfig?.moderatorAgentId}
              onClose={() => {
                setShowMembers(false);
                requestAnimationFrame(() => panelTriggerRef.current?.focus());
              }}
            />
          </div>
        </>
      )}

      {/* Session history slide-over */}
      {showHistory && (
        <>
          <div
            className="absolute inset-0 z-30 bg-black/30"
            onClick={() => {
              setShowHistory(false);
              requestAnimationFrame(() => panelTriggerRef.current?.focus());
            }}
            aria-hidden="true"
          />
          <div
            ref={historyRef}
            role="dialog"
            aria-label={t("Workforce.board.sessionsPanel", "Discussions panel")}
            data-testid="sessions-panel"
            className={cn(
              "absolute inset-y-0 end-0 z-40 w-80",
              "bg-card",
              "border-s border-border",
              "shadow-xl",
              "animate-[br-fade-in_200ms_ease-out]",
            )}
          >
            <SessionHistory
              groupId={boardId}
              selectedId={selectedConvId}
              streamingId={isStreaming ? streamState.conversationId : null}
              onSelect={handleSelectConversation}
              onClose={() => {
                setShowHistory(false);
                requestAnimationFrame(() => panelTriggerRef.current?.focus());
              }}
            />
          </div>
        </>
      )}

      {showEvidence && (
        <>
          <div
            className="absolute inset-0 z-30 bg-black/30"
            onClick={() => {
              setShowEvidence(false);
              requestAnimationFrame(() => panelTriggerRef.current?.focus());
            }}
            aria-hidden="true"
          />
          <div
            role="dialog"
            aria-label={t("Workforce.board.evidencePanel", "Evidence sheets panel")}
            data-testid="evidence-panel-drawer"
            className={cn(
              "absolute inset-y-0 end-0 z-40 w-full sm:w-[28rem]",
              "bg-card border-s border-border shadow-xl",
              "animate-[br-fade-in_200ms_ease-out]",
            )}
          >
            <Suspense fallback={<div className="p-4"><Skeleton className="h-6 w-1/2" /></div>}>
              <EvidenceDrawer
                groupId={boardId}
                onClose={() => {
                  setShowEvidence(false);
                  requestAnimationFrame(() => panelTriggerRef.current?.focus());
                }}
              />
            </Suspense>
          </div>
        </>
      )}

      {/* Shared artifacts slide-over (T2.6): a side panel on wide screens, the
          full width on a phone. Non-modal, like the two above. */}
      {showArtifacts && artifactCount > 0 && (
        <>
          <div
            className="absolute inset-0 z-30 bg-black/30"
            onClick={() => {
              setShowArtifacts(false);
              requestAnimationFrame(() => panelTriggerRef.current?.focus());
            }}
            aria-hidden="true"
          />
          <div
            ref={artifactsRef}
            role="dialog"
            aria-label={t("Workforce.board.artifactsPanel", "Shared artifacts panel")}
            data-testid="artifacts-panel-drawer"
            className={cn(
              "absolute inset-y-0 end-0 z-40 w-full sm:w-[28rem]",
              "bg-card",
              "border-s border-border",
              "shadow-xl",
              "animate-[br-fade-in_200ms_ease-out]",
            )}
          >
            <Suspense fallback={<div className="p-4"><Skeleton className="h-6 w-1/2" /></div>}>
              <ArtifactsDrawer
                artifacts={artifacts}
                memberDisplayNames={selectedConversation?.memberDisplayNames ?? rosterDisplayNames}
                onClose={() => {
                  setShowArtifacts(false);
                  requestAnimationFrame(() => panelTriggerRef.current?.focus());
                }}
              />
            </Suspense>
          </div>
        </>
      )}
      </div>

      {/* Stopping cancels the discussion on the server — every member's work in
          progress is abandoned, so it is confirmed like the Manager's cancel. */}
      <AlertDialog
        open={confirmStop !== null}
        onOpenChange={(open) => {
          if (!open && !isStopping) setConfirmStop(null);
        }}
        title={
          confirmStop?.kind === "new"
            ? t("Workforce.board.confirmNewTitle", "Stop the running discussion?")
            : t("hitl.confirmCancelGroupTitle", "Cancel discussion?")
        }
        description={
          confirmStop?.kind === "new"
            ? t(
                "Workforce.board.confirmNewDescription",
                "A discussion is still running. Starting a new one stops it first — any work in progress is abandoned.",
              )
            : t("hitl.confirmCancelGroupDescription", "Cancel this discussion? Any in-progress work is aborted.")
        }
        confirmLabel={
          confirmStop?.kind === "new"
            ? t("Workforce.board.confirmNewButton", "Stop and start new")
            : t("hitl.confirmCancelGroupButton", "Cancel discussion")
        }
        cancelLabel={t("Workforce.board.keepRunning", "Keep running")}
        onConfirm={() => void handleConfirmStop()}
        isPending={isStopping}
      />
    </div>
  );
}

export { WorkforceBoard };
