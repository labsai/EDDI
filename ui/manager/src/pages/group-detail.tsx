import { useState, useEffect, useCallback, useMemo, useRef } from "react";
import { useParams, useSearchParams, useNavigate } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { useQueryClient, useMutation } from "@tanstack/react-query";
import {
  Users, Trash2, MessageSquareQuote, Clock, Settings2,
  PanelRightOpen, PanelRightClose,
  PanelLeftOpen, PanelLeftClose,
  Maximize2, Minimize2, History, X,
  AlertTriangle, Plus, SquareKanban,
} from "lucide-react";
import { toast } from "sonner";
import {
  useGroup,
  useGroupConversations,
  useGroupConversation,
  useDeleteGroupConversation,
  isActiveConversationState,
  useGroupVersionLookup,
} from "@eddi/app-kit/hooks/use-groups";
import {
  persistedHasCaughtUp,
  streamErrorOf,
  useGroupDiscussionStream,
  whenStreamAccepted,
} from "@eddi/app-kit/hooks/use-group-discussion-stream";
import { useCancelGroupDiscussion, useSubmitHumanInput } from "@eddi/app-kit/hooks/use-hitl";
import { useUnsavedChangesGuard } from "@eddi/app-kit/hooks/use-unsaved-changes-guard";
import { ChangeHistoryPanel } from "@/components/changes/change-history-panel";
import { DiscussionTranscript } from "@/components/groups/discussion-transcript";
import { DiscussionPanel } from "@eddi/app-kit/components/groups/overview/discussion-panel";
import { DiscussionInsights, OriginBadge } from "@eddi/conversation/team";
import { TaskBoard, PersistedTaskBoard } from "@eddi/conversation/team";
import { DecisionRecordCard } from "@eddi/conversation/team";
import { DiscussionInput } from "@/components/groups/discussion-input";
import { DiscussionActions } from "@eddi/app-kit/components/groups/discussion-actions";
import { GroupConfigPanel } from "@eddi/app-kit/components/groups/group-config-panel";
import { hasDisplayableDecision } from "@eddi/app-kit/lib/group-config";
import { Badge } from "@eddi/ui";
import { Button } from "@eddi/ui";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { AccessibleDialog } from "@eddi/app-kit/components/ui/accessible-dialog";
import { BackLink } from "@/components/shared/back-link";
import { ErrorState } from "@/components/shared/error-state";
import { cn } from "@eddi/app-kit/lib/utils";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import { styleDisplay } from "@eddi/conversation/team";
import {
  followupGroupMember,
  closeGroupConversation,
  type DiscussionStyle,
  type AgentGroupConfiguration,
  type GroupAttachmentRef,
  type GroupConversation,
  type GroupConversationState,
} from "@eddi/app-kit/lib/api/groups";
import { getGroupApprovalStatus, groupCancelResult, type HitlDecision, type HitlVerdict } from "@eddi/app-kit/lib/api/hitl";
import {
  bindDecisionToPause,
  currentGroupPauseOf,
  isPauseChanged,
  type ShownPause,
} from "@eddi/app-kit/lib/hitl-pause-binding";
import { STYLE_THEME } from "@/components/groups/discussion-style-theme";
import { safeFormatDate } from "@eddi/conversation/team";
import { isUnansweredOutcome } from "@eddi/core/groups";

/** Discussions fetched per page of the history list. */
const CONVERSATION_PAGE = 20;

const DEFAULT_STATE = { label: "Created", color: "text-muted-foreground", dot: "bg-muted-foreground" } as const;

const STATE_CONFIG: Record<string, { label: string; color: string; dot: string }> = {
  COMPLETED: { label: "Completed", color: "text-emerald-500", dot: "bg-emerald-500" },
  IN_PROGRESS: { label: "In Progress", color: "text-warn-500", dot: "bg-warn-500" },
  SYNTHESIZING: { label: "Synthesizing", color: "text-warn-500", dot: "bg-warn-500" },
  FAILED: { label: "Failed", color: "text-destructive", dot: "bg-destructive" },
  // Muted, not destructive: a human declined the recommendation, nothing broke.
  REJECTED: { label: "Rejected", color: "text-muted-foreground", dot: "bg-muted-foreground" },
  CREATED: DEFAULT_STATE,
  AWAITING_APPROVAL: { label: "Awaiting Approval", color: "text-orange-500", dot: "bg-orange-500" },
  AWAITING_HUMAN_INPUT: { label: "Awaiting Human Input", color: "text-primary", dot: "bg-primary" },
  CANCELLED: { label: "Cancelled", color: "text-muted-foreground", dot: "bg-muted-foreground" },
  ERROR: { label: "Error", color: "text-destructive", dot: "bg-destructive" },
};

/**
 * States in which a live stream has stopped producing, so the persisted
 * conversation is the better thing to render and the sidebar needs a refetch.
 *
 * REJECTED is the reason this is a named list rather than three inline
 * comparisons. The stream hook reports the state the backend puts on
 * `group_complete`, and a HITL rejection ends a run as REJECTED — which matched
 * none of the arms, so the page never switched off the live stream: the sidebar
 * went on saying "Awaiting Approval" forever (the conversation-list poll only
 * runs while a discussion is IN_PROGRESS/SYNTHESIZING, and nothing invalidated
 * it), the composer invited a *new* discussion because no conversation was
 * selected, and the Close action — the one action a rejected run offers — was
 * unreachable. Only a manual click on the sidebar item recovered.
 *
 * FAILED and CANCELLED are deliberately absent: their detail lives on
 * `streamState` (the error message, and the config-drift banner below), and
 * switching to the persisted document would drop it. They ARE in the
 * invalidation arm's reach via this list, which is all the sidebar needs.
 */
const STREAM_SETTLED_STATES: GroupConversationState[] = [
  "COMPLETED",
  "REJECTED",
  "AWAITING_APPROVAL",
  "AWAITING_HUMAN_INPUT",
];

/**
 * Map a lifecycle-action failure (followup / continue / close) to a friendly,
 * actionable message. The backend uses distinct HTTP codes: 409 = a concurrent
 * operation is in progress or the conversation left the state that accepts the
 * action (retry), 502 = a member agent could not be reached (unreachable),
 * 504 = a member agent did not respond in time (timeout). Everything else falls
 * back to the generic extracted message.
 */
function friendlyGroupActionError(
  err: unknown,
  t: (key: string, fallback: string) => string,
): string {
  if (isApiError(err)) {
    if (err.status === 409)
      return t(
        "groups.actionConflict",
        "Another operation is still in progress, or this discussion no longer accepts that action. Please retry.",
      );
    if (err.status === 502)
      return t(
        "groups.actionUnreachable",
        "A member agent could not be reached. Please try again.",
      );
    if (err.status === 504)
      return t(
        "groups.actionTimeout",
        "A member agent did not respond in time. Please try again.",
      );
  }
  return getErrorMessage(err);
}

export function GroupDetailPage() {
  const { id: groupId } = useParams<{ id: string }>();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  // Resolved, not defaulted to 1: a version-less link (the wizard, a bookmark)
  // used to open the group's FIRST version — its original name, members and
  // phases — and every save or delete from there 409'd against the current one.
  // `undefined` while the current version is being looked up.
  // A failed lookup is shown with a retry (below), never read as version 1:
  // that loaded a stale document whose next save or delete 409'd.
  const {
    version: resolvedVersion,
    lookupFailed: versionLookupFailed,
    retry: retryVersionLookup,
  } = useGroupVersionLookup(groupId, searchParams.get("version"));
  const version = resolvedVersion ?? 1;
  /**
   * Move the page onto the version a config save created.
   *
   * Every save makes a new version. Staying on the old one — as this page did —
   * refetched the pre-save document (the edit appeared to revert), and the next
   * save or delete 409'd; "Delete group + members" got as far as soft-deleting
   * every member agent before the group delete failed.
   */
  const setVersion = useCallback(
    (next: number) => {
      setSearchParams(
        (prev) => {
          const params = new URLSearchParams(prev);
          params.set("version", String(next));
          return params;
        },
        { replace: true },
      );
    },
    [setSearchParams],
  );
  const { t } = useTranslation();
  const queryClient = useQueryClient();

  /**
   * The selected discussion lives in the URL, as it does on the Workforce
   * board.
   *
   * It used to be local state, which cost three things: a reload landed on
   * whatever discussion happened to be first rather than the one being read,
   * a discussion could not be linked to, and the approvals inbox — whose whole
   * job is to send someone to a specific paused discussion — could only drop
   * them on the group and let them find it.
   */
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
  const [showConfig, setShowConfig] = useState(true);
  const [showDiscussions, setShowDiscussions] = useState(true);
  const [isFullscreen, setIsFullscreen] = useState(false);
  const [historyOpen, setHistoryOpen] = useState(false);
  const [configSheetOpen, setConfigSheetOpen] = useState(false);
  // An inline config editor is open in the panel (reported by the panel). Hiding
  // the panel, going fullscreen or closing the sheet unmounts it and its draft.
  const [configEditing, setConfigEditing] = useState(false);
  // Leaving the page (a link, back, a tab close) unmounts the draft just the
  // same as hiding the panel does.
  useUnsavedChangesGuard(configEditing);
  const [discardAction, setDiscardAction] = useState<(() => void) | null>(null);
  const guardConfigDiscard = useCallback(
    (action: () => void) => {
      if (configEditing) setDiscardAction(() => action);
      else action();
    },
    [configEditing],
  );
  /** How many discussions the history asks for; grows by a page per "Load more". */
  const [convLimit, setConvLimit] = useState(CONVERSATION_PAGE);
  /**
   * What the composer does with a selected, continuable discussion.
   *
   * Defaults to a NEW discussion: the page auto-selects the newest discussion
   * to show something, and an Enter on the composer used to silently continue
   * it — appending a round to a conversation the user never chose. "continue"
   * is only the default once they picked a discussion themselves (history click
   * or a deep link), and the toggle above the composer states which it is.
   */
  const [composerIntent, setComposerIntent] = useState<"new" | "continue">(() =>
    searchParams.get("conversation") ? "continue" : "new",
  );
  const intentGroupRef = useRef(groupId);
  useEffect(() => {
    if (intentGroupRef.current === groupId) return;
    intentGroupRef.current = groupId;
    setComposerIntent("new");
    setConvLimit(CONVERSATION_PAGE);
  }, [groupId]);
  /** A HUMAN member's turn was submitted and the discussion is resuming server-side. */
  const [resuming, setResuming] = useState<{ gcId: string; requestedAt: string | null } | null>(null);
  // Discussion id awaiting a cancel confirmation. The hover "X" sits right next
  // to the Delete trash icon, so a mis-click must not abort a live discussion —
  // route it through a confirmation before the cancel mutation fires.
  const [cancelTarget, setCancelTarget] = useState<string | null>(null);
  /**
   * Discussion awaiting a delete confirmation.
   *
   * Cancel already had one, on the argument that a mis-click next to the trash
   * icon must not abort a live discussion. Delete is the more destructive of
   * the pair — it removes the transcript permanently, at any state including a
   * running one — and had none. The Workforce history page, which deletes the
   * same resource, has always confirmed.
   */
  const [deleteTarget, setDeleteTarget] = useState<string | null>(null);

  const {
    data: groupConfig,
    isLoading: configLoading,
    isError: configError,
    error: configErr,
    refetch: refetchConfig,
  } = useGroup(resolvedVersion ? (groupId ?? "") : "", version);

  const {
    data: conversations,
    isLoading: convsLoading,
  } = useGroupConversations(groupId || "", convLimit);

  const {
    data: selectedConversation,
    isLoading: convLoading,
  } = useGroupConversation(groupId || "", selectedConvId || "");

  // SSE streaming hook, bound to this group.
  //
  // Called with no argument, the hook keys off local state that only exists
  // once THIS instance starts a stream — so navigating away and back left a
  // running discussion streaming into the store with nothing rendering it, and
  // the transcript fell back to the 3-second poll mid-discussion. The Workforce
  // board passes its board id for the same reason.
  const { streamState, startStream, continueStream, approveAndStream, abortStream, resetStream } =
    useGroupDiscussionStream(groupId);

  /**
   * The paused conversation as it stood when the user approved it.
   *
   * Approval clears the selection so the transcript follows the resumed stream,
   * and that disables the persisted-conversation query too. The stream is seeded
   * from none of the stored document, and after a reload the store holds nothing
   * from before the pause. So without this the Overview lost the paused rounds'
   * spend and every member's stance until the stream settled. It is a snapshot,
   * not a query: those figures only change through the live frames the digest
   * already overlays, so polling a transcript-sized document for them would buy
   * nothing.
   */
  const [resumedConversation, setResumedConversation] = useState<GroupConversation | null>(null);

  const deleteConvMutation = useDeleteGroupConversation();
  const cancelDiscussionMutation = useCancelGroupDiscussion();
  const submitHumanInputMutation = useSubmitHumanInput();

  // Track an in-flight HITL decision so we can toast on the ACTUAL outcome
  // (hitl_resume ack / FAILED) rather than optimistically.
  const pendingDecisionRef = useRef<HitlVerdict | null>(null);
  // An approve/reject is in flight, from submit until the resumed stream confirms
  // or fails. Drives the approval card's receipt.
  const [isApproving, setIsApproving] = useState(false);

  /**
   * Set when the user explicitly asked for an empty composer ("New Discussion"),
   * cleared the moment a conversation is deliberately selected again.
   *
   * Without it "New Discussion" was a no-op: the handler cleared the selection,
   * and the auto-select effect below — which lists `selectedConvId` in its
   * dependencies — immediately put the newest conversation back. That is worse
   * than cosmetic. Attachments are accepted only on a NEW discussion (the backend
   * rejects a continuation carrying any), so the upload control is not rendered
   * while a conversation is selected: a group that had ever held one discussion
   * could never accept a file again, with no error to explain it.
   */
  const userClearedRef = useRef(false);
  // It is a choice about ONE group. The page stays mounted when the route moves
  // to another group, and a "New Discussion" pressed on the last one used to
  // leave the next group's newest discussion unselected on arrival.
  // Declared before the auto-select effect so it runs first on a group switch.
  useEffect(() => {
    userClearedRef.current = false;
  }, [groupId]);

  // Auto-select the first conversation on load — but never override the
  // conversation the stream is driving (its settle effect handles selection),
  // and never undo an explicit "New Discussion".
  useEffect(() => {
    if (userClearedRef.current) return;
    if (
      !selectedConvId &&
      !streamState.isStreaming &&
      !streamState.conversationId &&
      conversations &&
      conversations.length > 0
    ) {
      setSelectedConvId(conversations[0]!.id);
    }
  }, [conversations, selectedConvId, streamState.isStreaming, streamState.conversationId, setSelectedConvId]);

  // ─── Context-aware input mode ─────────────────────────────────
  // A group with nobody in it cannot hold a discussion: the composer used to be
  // live, and the question went to a discussion no one would answer.
  const groupHasNoMembers = !!groupConfig && (groupConfig.members ?? []).length === 0;
  const inputMode = useMemo((): "new" | "continue" | "disabled" => {
    if (groupHasNoMembers) return "disabled";
    if (streamState.isStreaming) return "disabled";
    if (!selectedConvId) return "new";
    if (!selectedConversation) return "disabled"; // still loading
    const actions = selectedConversation.availableActions ?? [];
    if (actions.includes("continue")) return composerIntent;
    return "disabled";
  }, [groupHasNoMembers, streamState.isStreaming, selectedConvId, selectedConversation, composerIntent]);

  const disabledMessage = useMemo(() => {
    if (groupHasNoMembers) return t("groups.inputDisabledNoMembers", "Add at least one member to this team to start a discussion");
    if (streamState.isStreaming) return t("groups.inputDisabledInProgress", "Discussion in progress…");
    if (!selectedConvId) return undefined;
    if (!selectedConversation) return t("common.loading", "Loading…");
    const state = selectedConversation.state;
    if (state === "CLOSED") return t("groups.inputDisabledClosed", "This discussion is closed");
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
  }, [groupHasNoMembers, streamState.isStreaming, selectedConvId, selectedConversation, t]);

  const handleInputSubmit = useCallback((question: string, attachments?: GroupAttachmentRef[]) => {
    if (!groupId) return;
    if (inputMode === "continue" && selectedConvId) {
      // SSE streaming continuation. Attachments are deliberately not forwarded:
      // the backend only shares files with member agents when a discussion
      // starts, and rejects a continuation carrying any. DiscussionInput hides
      // the affordance in this mode, so there should be none to drop.
      // The stored document seeds the stream: the continue endpoint replays
      // nothing, so after a reload the live view would otherwise hold only the
      // new round.
      void continueStream(groupId, selectedConvId, question, selectedConversation);
      // Confirmed on the first frame, not on the click — and the composer keeps
      // the draft until then: a request the server refuses (a 409, a 403) used
      // to toast "streaming live" over an already-emptied box.
      return whenStreamAccepted(groupId).then((ok) => {
        if (ok) toast.info(t("groups.continueStreamStarted", "Continuation started — streaming live"));
        else toast.error(streamErrorOf(groupId) ?? t("common.error", "Something went wrong"));
        return ok;
      });
    }
    // New discussion
    pendingDecisionRef.current = null;
    // Same guard as handleNewDiscussion: the clear must survive until the
    // stream owns the selection, or the auto-select effect wins the gap
    // between here and startStream flipping isStreaming.
    userClearedRef.current = true;
    setSelectedConvId(null);
    void startStream(groupId, question, attachments);
    return whenStreamAccepted(groupId).then((ok) => {
      if (ok) toast.info(t("groups.discussionStarted", "Discussion started — streaming live"));
      else toast.error(streamErrorOf(groupId) ?? t("common.error", "Something went wrong"));
      return ok;
    });
  }, [groupId, inputMode, selectedConvId, selectedConversation, continueStream, startStream, setSelectedConvId, t]);

  const handleNewDiscussion = useCallback(() => {
    resetStream();
    pendingDecisionRef.current = null;
    userClearedRef.current = true;
    setComposerIntent("new");
    setSelectedConvId(null);
  }, [resetStream, setSelectedConvId]);

  // Approve/reject a paused group discussion. Resumes over the approve/stream
  // SSE endpoint so the continued discussion renders live in the transcript.
  const handleApproveDiscussion = useCallback(
    async (gcId: string, verdict: HitlVerdict, note?: string, taskApprovals?: Record<string, string>) => {
      if (!groupId) return;
      setIsApproving(true);
      const paused = selectedConversation?.id === gcId ? selectedConversation : null;
      // Bound to the pause the card showed, exactly as the approvals inbox binds a
      // group decision: the STORED pause (its start, and its id when the backend
      // reports one) is compared with the pause now, and a changed pause refuses
      // instead of approving something nobody reviewed.
      const shown: ShownPause = {
        pausedAt: paused?.pausedAt ?? null,
        pauseType: paused?.hitlPauseType ?? "PHASE",
      };
      let decision: HitlDecision = { verdict, note };
      try {
        decision = await bindDecisionToPause(decision, shown, async () =>
          currentGroupPauseOf(await getGroupApprovalStatus(groupId, gcId)),
        );
      } catch (err) {
        setIsApproving(false);
        if (isPauseChanged(err)) {
          toast.error(
            t(
              "hitl.pauseChanged",
              "This request changed since you opened it — nothing was decided. Review it again.",
            ),
          );
          queryClient.invalidateQueries({ queryKey: ["groupConversations", groupId] });
          queryClient.invalidateQueries({ queryKey: ["all-group-pending-approvals"] });
        } else {
          toast.error(friendlyGroupActionError(err, t));
        }
        return;
      }
      // Feedback is driven off the resume outcome (see effect below), not fired
      // optimistically — the resume can fail (409 stale, 400 invalid decision).
      pendingDecisionRef.current = verdict;
      userClearedRef.current = true; // hold the clear until the stream takes over
      setResumedConversation(paused);
      setSelectedConvId(null); // switch the transcript to the live resumed stream
      // Seeded for the same reason as the snapshot above: the approve endpoint
      // replays nothing, so without it the first resumed turn made the live
      // transcript the ONLY transcript, and every earlier phase left the view.
      approveAndStream(groupId, gcId, { decision, taskApprovals }, paused);
    },
    [groupId, approveAndStream, setSelectedConvId, selectedConversation, queryClient, t],
  );

  // Toast the decision outcome once the resumed stream confirms (hitl_resume) or
  // fails (FAILED). approveAndStream never rejects, so we cannot use .catch/.then.
  useEffect(() => {
    const verdict = pendingDecisionRef.current;
    if (!verdict) return;
    // A rejection never produces `hitl_resume`: the backend ends the run on the
    // spot and reports it with `group_complete` carrying state REJECTED. Waiting
    // for the ack alone meant a rejection was never confirmed at all, and the
    // pending decision lingered into whatever the page did next.
    if (streamState.hitlResume || (verdict === "REJECTED" && streamState.state === "REJECTED")) {
      toast.success(
        verdict === "APPROVED" ? t("hitl.approved", "Approved") : t("hitl.rejected", "Rejected"),
      );
      // The conversation left AWAITING_APPROVAL — clear it from the cross-group
      // Approvals inbox now (mirrors the cancel path) rather than waiting for the poll.
      queryClient.invalidateQueries({ queryKey: ["all-group-pending-approvals"] });
      pendingDecisionRef.current = null;
      setIsApproving(false);
    } else if (streamState.state === "FAILED") {
      toast.error(streamState.error || t("common.error", "Something went wrong"));
      pendingDecisionRef.current = null;
      setIsApproving(false);
    }
  }, [streamState.hitlResume, streamState.state, streamState.error, queryClient, t]);

  // Submit a HUMAN member's pending turn (I6). The backend has no streaming
  // variant, and it resumes the discussion asynchronously after recording the
  // turn, so there is no live stream to reattach to: the page follows the
  // persisted conversation (which polls while it runs) and says so with a
  // "resuming" notice until the state moves on.
  const handleSubmitHumanInput = useCallback(
    (gcId: string, memberId: string, content: string, choice?: string) => {
      if (!groupId) return;
      const requestedAt =
        selectedConversation?.id === gcId ? (selectedConversation.pendingHumanInput?.requestedAt ?? null) : null;
      submitHumanInputMutation.mutate(
        { groupId, gcId, memberId, content, choice },
        {
          onSuccess: () => {
            toast.success(t("groups.humanTurnSubmitted", "Your response was recorded"));
            setResuming({ gcId, requestedAt });
          },
          onError: (err) => {
            toast.error(friendlyGroupActionError(err, t));
          },
        },
      );
    },
    [groupId, submitHumanInputMutation, selectedConversation, t],
  );

  const showResuming =
    !!resuming &&
    resuming.gcId === selectedConvId &&
    !streamState.isStreaming &&
    !!selectedConversation &&
    (isActiveConversationState(selectedConversation.state) ||
      (selectedConversation.state === "AWAITING_HUMAN_INPUT" &&
        (selectedConversation.pendingHumanInput?.requestedAt ?? null) === resuming.requestedAt));
  // Once the discussion has moved on (next pause, finished), forget the submit,
  // so a later turn is not mislabelled as "resuming".
  useEffect(() => {
    if (resuming && selectedConversation?.id === resuming.gcId && !showResuming) setResuming(null);
  }, [resuming, selectedConversation, showResuming]);

  const handleCancelDiscussion = useCallback(
    (gcId: string) => {
      if (!groupId) return;
      cancelDiscussionMutation.mutate(
        { groupId, gcId },
        {
          onSuccess: (answer) => {
            // 202 is "stopping", not "cancelled"; a 200 names the state it ended
            // in, which is not CANCELLED when it finished first.
            const result = groupCancelResult(answer);
            if (result === "stopping") {
              toast.info(t("hitl.discussionStopping", "Stopping the discussion — it ends once the current turn is done"));
            } else if (result === "ended") {
              toast.info(t("hitl.discussionAlreadyEnded", "The discussion had already finished"));
            } else {
              toast.success(t("hitl.discussionCancelled", "Discussion cancelled"));
            }
            queryClient.invalidateQueries({ queryKey: ["groupConversations", groupId] });
          },
          onError: (err) => {
            toast.error(getErrorMessage(err));
          },
        },
      );
    },
    [groupId, cancelDiscussionMutation, queryClient, t],
  );

  // ─── Post-COMPLETED lifecycle: continue / follow-up / close ───────
  // These act on a persisted (selected) conversation, not the live stream.
  // Each returns the updated GroupConversation (with recomputed availableActions);
  // we invalidate both the list and the single-conversation query so the action
  // bar and transcript reflect the new state (a new round, a follow-up exchange,
  // or the terminal CLOSED state that hides the bar entirely).
  const invalidateConversations = useCallback(() => {
    if (groupId) {
      queryClient.invalidateQueries({ queryKey: ["groupConversations", groupId] });
    }
  }, [groupId, queryClient]);

  const followupMutation = useMutation({
    mutationFn: ({
      gcId,
      targetAgentId,
      question,
    }: {
      gcId: string;
      targetAgentId: string;
      question: string;
    }) => followupGroupMember(groupId!, gcId, question, targetAgentId),
    onSuccess: () => {
      toast.success(t("groups.followupSent", "Follow-up sent"));
      invalidateConversations();
    },
    onError: (err) => toast.error(friendlyGroupActionError(err, t)),
  });

  const closeMutation = useMutation({
    mutationFn: ({ gcId }: { gcId: string }) =>
      closeGroupConversation(groupId!, gcId),
    onSuccess: () => {
      toast.success(t("groups.discussionClosed", "Discussion closed"));
      invalidateConversations();
    },
    onError: (err) => toast.error(friendlyGroupActionError(err, t)),
  });

  const handleFollowupMember = useCallback(
    (targetAgentId: string, question: string) => {
      if (!groupId || !selectedConvId) return;
      // Settles to whether it landed, so the composer keeps the question on a
      // failure (the mutation's own onError has already toasted it).
      return followupMutation
        .mutateAsync({ gcId: selectedConvId, targetAgentId, question })
        .then(() => true, () => false);
    },
    [groupId, selectedConvId, followupMutation],
  );

  const handleCloseConversation = useCallback(() => {
    if (!groupId || !selectedConvId) return;
    closeMutation.mutate({ gcId: selectedConvId });
  }, [groupId, selectedConvId, closeMutation]);

  const actionPending =
    followupMutation.isPending ||
    closeMutation.isPending;

  // Invalidate conversation list when stream starts (so the new entry appears in
  // sidebar) AND whenever it reaches a state the sidebar renders differently.
  useEffect(() => {
    if (
      streamState.conversationId &&
      groupId &&
      (streamState.state === "IN_PROGRESS" || STREAM_SETTLED_STATES.includes(streamState.state))
    ) {
      queryClient.invalidateQueries({ queryKey: ["groupConversations", groupId] });
    }
    // When the stream settles (completed, rejected) or pauses (awaiting approval
    // / a member's turn), switch the transcript to the persisted conversation so
    // it shows the full pause metadata (pausedAt, timeout policy/countdown,
    // per-task awaiting list, or — for a human turn — the rendered prompt) and
    // the lifecycle actions that state offers.
    //
    // A connection that dropped without a terminal event is handed over the
    // same way: the discussion may still be running, and the persisted
    // conversation polls while it is, whereas the stream is frozen for good.
    if (
      (STREAM_SETTLED_STATES.includes(streamState.state) || streamState.interrupted) &&
      streamState.conversationId
    ) {
      userClearedRef.current = false; // the stream owns the selection now
      setSelectedConvId(streamState.conversationId);
      if (streamState.interrupted && groupId) {
        queryClient.invalidateQueries({ queryKey: ["groupConversations", groupId] });
      }
    }
  }, [streamState.state, streamState.interrupted, streamState.conversationId, groupId, queryClient, setSelectedConvId]);

  async function handleDeleteConversation(convId: string) {
    if (!groupId) return;
    // A discussion that is still running is stopped first. Deleting alone left
    // this tab's stream open and the run going — it then streamed into a
    // conversation that no longer existed.
    const streamingThis = streamState.isStreaming && streamState.conversationId === convId;
    const live =
      streamingThis || isActiveConversationState(conversations?.find((c) => c.id === convId)?.state);
    if (live) {
      if (streamingThis) abortStream();
      try {
        // Not waited for beyond the answer: a 202 means the run is only stopping
        // (it ends once its current turn is done), and the delete goes ahead regardless —
        // the run's next write finds the document gone and stops there.
        await cancelDiscussionMutation.mutateAsync({ groupId, gcId: convId });
      } catch {
        // It may have ended in the meantime — the delete below is what matters.
      }
    }
    deleteConvMutation.mutate(
      { groupId, conversationId: convId },
      {
        onSuccess: () => {
          toast.success(t("groups.discussionDeleted", "Discussion deleted"));
          if (selectedConvId === convId) {
            // Hold the clear: the conversation list still contains the deleted
            // discussion until its refetch lands, and the auto-select effect would
            // otherwise put it straight back on screen.
            userClearedRef.current = true;
            setSelectedConvId(null);
          }
          // The retained stream of the deleted discussion: its terminal state would keep the page rendering
          // the deleted transcript once the selection is cleared.
          if (streamState.conversationId === convId) resetStream();
        },
        onError: (err) => toast.error(getErrorMessage(err)),
      }
    );
  }

  // Escape leaves fullscreen — unless something else owns that Escape: a dialog
  // (its own close), or the history dropdown (which consumes it).
  useEffect(() => {
    if (!isFullscreen) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== "Escape" || e.defaultPrevented) return;
      if (document.querySelector('[role="dialog"], [role="alertdialog"]')) return;
      setIsFullscreen(false);
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [isFullscreen]);

  function handleSelectConversation(convId: string) {
    if (streamState.isStreaming) abortStream();
    pendingDecisionRef.current = null; // abandon any un-acked prior decision
    userClearedRef.current = false; // a deliberate pick re-arms the auto-select
    setComposerIntent("continue"); // …and means "carry on with this one"
    setSelectedConvId(convId);
    setHistoryOpen(false);
  }

  if (versionLookupFailed) {
    return (
      <div className="space-y-4">
        <BackLink to="/manage/groups" label={t("groups.backToGroups", "Back to agent teams")} />
        <ErrorState
          message={t("groups.versionLookupFailed", "Could not find this team's current version.")}
          onRetry={retryVersionLookup}
          retryLabel={t("common.retry")}
        />
      </div>
    );
  }

  if (configLoading || resolvedVersion === undefined) {
    return (
      <div className="space-y-4">
        <Skeleton className="h-8 w-1/3" />
        <Skeleton className="h-[70vh] w-full" />
      </div>
    );
  }

  if (configError || !groupConfig) {
    return (
      <div className="space-y-4">
        <BackLink to="/manage/groups" label={t("groups.backToGroups", "Back to agent teams")} />
        <ErrorState error={configErr} message={t("common.error")} onRetry={() => refetchConfig()} retryLabel={t("common.retry")} />
      </div>
    );
  }

  const styleInfo = styleDisplay(groupConfig.style, t);
  const styleTheme = STYLE_THEME[groupConfig.style as DiscussionStyle] ?? STYLE_THEME.ROUND_TABLE;

  // Normalize: ensure members is always an array so downstream components
  // (GroupConfigPanel, badge, etc.) never crash on null/undefined.
  const safeConfig: AgentGroupConfiguration = groupConfig.members
    ? groupConfig
    : { ...groupConfig, members: [] };
  // For a live stream's planned tasks, which name their assignee by agent id
  // before any conversation document exists to map it.
  const rosterDisplayNames = Object.fromEntries(safeConfig.members.map((m) => [m.agentId, m.displayName]));

  // Determine whether to show streaming or static transcript
  const isStreamActive = streamState.isStreaming || (streamState.state !== "CREATED" && !selectedConvId);
  // What the overview and insights build on: the selected document, or, while
  // an approved discussion resumes with nothing selected, the snapshot taken at
  // approval. Matched on the stream's id, so "New Discussion" or a fresh start
  // (both of which move the stream off it) cannot surface a stale snapshot.
  const panelConversation =
    selectedConversation ??
    (resumedConversation && resumedConversation.id === streamState.conversationId ? resumedConversation : null);
  // The task board for the overview's `extras` band. Live plan while
  // streaming, the stored list otherwise; null when there is neither.
  const persistedTaskBoard =
    isStreamActive && streamState.taskPlan ? (
      <TaskBoard
        taskPlan={streamState.taskPlan}
        tasksInProgress={streamState.tasksInProgress}
        tasksCompleted={streamState.tasksCompleted}
        taskVerifications={streamState.taskVerifications}
        isStreaming={streamState.isStreaming}
      />
    ) : (selectedConversation?.taskList?.tasks?.length ?? 0) > 0 ? (
      <PersistedTaskBoard
        taskList={selectedConversation!.taskList!}
        memberDisplayNames={selectedConversation?.memberDisplayNames}
      />
    ) : null;

  // The live stream's decision while it is running, the persisted one
  // afterwards — same precedence the transcript already applies internally.
  const displayDecision = isStreamActive
    ? (streamState.decision ?? selectedConversation?.decision ?? null)
    : (selectedConversation?.decision ?? null);

  // On a live pause/complete the settle effect switches to the persisted
  // conversation, whose detail may not be cached yet. Keep showing the live
  // streamState (banner from hitlPause) instead of a loading skeleton until the
  // persisted conversation has loaded — avoids a flash at the decision moment.
  //
  // The same holds after a dropped connection: the page hands over to the
  // stored conversation at once, but that copy can be behind what the stream
  // already showed. Until it has caught up (it polls while the run goes on),
  // keep the live rows rather than let them vanish — the rule the Workforce
  // board applies too.
  const showStreamFallback =
    !isStreamActive &&
    streamState.state !== "CREATED" &&
    selectedConvId === streamState.conversationId &&
    (convLoading ||
      (streamState.interrupted && !persistedHasCaughtUp(selectedConversation, streamState)));

  const conversationCount = conversations?.length ?? 0;

  // ─── Discussion history list (reused in sidebar + popover) ─────
  const discussionListContent = (
    <>
      {convsLoading ? (
        <div className="p-3 space-y-2">
          <Skeleton className="h-12 w-full" />
          <Skeleton className="h-12 w-full" />
        </div>
      ) : conversationCount > 0 ? (
        <div className="p-1 space-y-0.5">
          {conversations!.map((conv) => (
            <div
              key={conv.id}
              role="button"
              tabIndex={0}
              onClick={() => handleSelectConversation(conv.id)}
              onKeyDown={(e) => {
                if ((e.key === "Enter" || e.key === " ") && e.target === e.currentTarget) {
                  e.preventDefault();
                  handleSelectConversation(conv.id);
                }
              }}
              className={cn(
                "w-full text-start rounded-lg px-3 py-2 transition-all group/item cursor-pointer",
                streamState.isStreaming && conv.id === streamState.conversationId
                  ? "bg-primary/10 border border-primary/30"
                  : selectedConvId === conv.id && !isStreamActive
                    ? "bg-primary/10 border border-primary/30"
                    : "hover:bg-secondary/50 border border-transparent"
              )}
              aria-current={
                (streamState.isStreaming && conv.id === streamState.conversationId) ||
                (selectedConvId === conv.id && !isStreamActive)
                  ? true
                  : undefined
              }
              data-testid={`discussion-item-${conv.id}`}
            >
              <p className="text-xs font-medium text-foreground line-clamp-2">
                {conv.originalQuestion}
              </p>
              <div className="flex items-center gap-1.5 mt-1">
                <OriginBadge origin={conv.origin} />
                {(() => {
                  // A COMPLETED discussion whose latest round did not answer is
                  // not shown as a green "Completed".
                  const unanswered = conv.state === "COMPLETED" && isUnansweredOutcome(conv.outcome);
                  const cfg = unanswered
                    ? conv.outcome === "FAILED"
                      ? { ...STATE_CONFIG.FAILED!, label: t("groups.stateRoundFailed", "Round failed") }
                      : { ...STATE_CONFIG.REJECTED!, label: t("groups.stateNoAnswer", "No answer") }
                    : (STATE_CONFIG[conv.state] ?? DEFAULT_STATE);
                  const stateText = unanswered ? cfg.label : t(`groups.state.${conv.state}`, cfg.label);
                  const isLive = streamState.isStreaming && conv.id === streamState.conversationId;
                  return (
                    <span
                      className={cn("text-[10px] font-medium flex items-center gap-1", cfg.color)}
                      aria-live={isLive ? "polite" : undefined}
                      aria-label={isLive ? t("groups.liveDiscussion", "Live") : stateText}
                      data-testid={isLive ? "discussion-live-badge" : `discussion-state-${conv.id}`}
                    >
                      <span
                        className={cn("h-1.5 w-1.5 rounded-full shrink-0", isLive ? "bg-current animate-pulse" : cfg.dot)}
                        data-testid={`state-dot-${conv.id}`}
                      />
                      {isLive ? t("groups.liveDiscussion", "Live") : stateText}
                    </span>
                  );
                })()}
                <span className="text-[10px] text-muted-foreground">
                  {safeFormatDate(conv.created, "date")}
                </span>
                {/* `focus-visible:opacity-100` and the group's own focus-within
                    are not optional decoration: opacity-0 alone left these
                    controls invisible to a keyboard user and to touch, while
                    still being clickable. */}
                <Button
                  variant="ghost"
                  size="iconSm"
                  onClick={(e) => {
                    e.stopPropagation();
                    setDeleteTarget(conv.id);
                  }}
                  className="reveal-on-touch ms-auto opacity-0 group-hover/item:opacity-100 group-focus-within/item:opacity-100 focus-visible:opacity-100 max-md:opacity-100 text-muted-foreground hover:text-destructive"
                  title={t("common.delete", "Delete")}
                  aria-label={t("common.delete", "Delete")}
                  data-testid={`delete-discussion-${conv.id}`}
                >
                  <Trash2 />
                </Button>
                {(conv.state === "AWAITING_APPROVAL" ||
                  conv.state === "AWAITING_HUMAN_INPUT" ||
                  conv.state === "IN_PROGRESS" ||
                  conv.state === "SYNTHESIZING") && (
                  <Button
                    variant="ghost"
                    size="iconSm"
                    onClick={(e) => {
                      e.stopPropagation();
                      setCancelTarget(conv.id);
                    }}
                    className="reveal-on-touch opacity-0 group-hover/item:opacity-100 group-focus-within/item:opacity-100 focus-visible:opacity-100 max-md:opacity-100 text-muted-foreground hover:text-destructive"
                    title={t("hitl.cancelDiscussion", "Cancel discussion")}
                    aria-label={t("hitl.cancelDiscussion", "Cancel discussion")}
                    disabled={cancelDiscussionMutation.isPending}
                    data-testid={`cancel-discussion-${conv.id}`}
                  >
                    <X />
                  </Button>
                )}
              </div>
            </div>
          ))}
        </div>
      ) : (
        <div className="flex flex-col items-center justify-center py-8 px-4 text-center">
          <MessageSquareQuote className="h-8 w-8 text-muted-foreground/20 mb-2" />
          <p className="text-xs text-muted-foreground">
            {t("groups.noDiscussions", "No discussions yet")}
          </p>
          <p className="text-[10px] text-muted-foreground/50 mt-1">
            {t("groups.askBelow", "Ask a question below to start")}
          </p>
        </div>
      )}
      {/* The list is fetched a page at a time; a full page means there may be
          older discussions that were not asked for yet. */}
      {conversationCount >= convLimit && (
        <div className="p-2">
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="w-full text-xs"
            onClick={() => setConvLimit((n) => n + CONVERSATION_PAGE)}
            data-testid="load-more-discussions"
          >
            {t("groups.loadMoreDiscussions", "Load older discussions")}
          </Button>
        </div>
      )}
    </>
  );

  return (
    <div className={cn(
      "flex flex-col",
      isFullscreen
        ? "fixed inset-0 z-50 bg-background p-4"
        : "h-full min-h-0"
    )}>
      {/* Header */}
      {/* Wraps rather than squeezes: on a phone the five action buttons used to
          crush the group's name to a single visible letter. The title keeps a
          minimum width and the actions drop to their own row instead. */}
      <div className="flex flex-wrap items-center gap-x-3 gap-y-2 pb-3 border-b border-border shrink-0">
        {!isFullscreen && <BackLink to="/manage/groups" label="" />}
        <Users className="h-6 w-6 text-primary shrink-0" />
        <div className="flex-1 min-w-[10rem]">
          <h1 className="text-xl font-bold text-foreground truncate">{groupConfig.name}</h1>
          {groupConfig.description && (
            <p className="text-xs text-muted-foreground truncate">{groupConfig.description}</p>
          )}
        </div>
        <div className="ms-auto flex flex-wrap items-center gap-2">
          {styleInfo && (
            <Badge variant="outline" className={cn("hidden sm:inline-flex", styleTheme.flowText)} title={styleInfo.flow}>
              {styleInfo.icon} {styleInfo.label}
            </Badge>
          )}
          <Badge variant="secondary">
            <Users className="me-1 h-3 w-3" />
            {safeConfig.members.length}
          </Badge>

          {/* History dropdown — visible on mobile, and on all sizes when fullscreen */}
          <HistoryDropdown
            historyOpen={historyOpen}
            setHistoryOpen={setHistoryOpen}
            conversationCount={conversationCount}
            isFullscreen={isFullscreen}
            onNewDiscussion={handleNewDiscussion}
          >
            {discussionListContent}
          </HistoryDropdown>

          {/* Discussions panel re-open — only shows when panel is hidden */}
          {!isFullscreen && !showDiscussions && (
            <Button
              variant="outline"
              size="sm"
              onClick={() => setShowDiscussions(true)}
              title={t("groups.showDiscussions", "Show discussions panel")}
              aria-label={t("groups.showDiscussions", "Show discussions panel")}
              className="max-lg:hidden"
            >
              <PanelLeftOpen className="h-4 w-4" />
            </Button>
          )}

          {/* Config panel re-open — only shows when panel is hidden */}
          {!isFullscreen && !showConfig && (
            <Button
              variant="outline"
              size="sm"
              onClick={() => setShowConfig(true)}
              title={t("groups.showConfig", "Show config panel")}
              aria-label={t("groups.showConfig", "Show config panel")}
              className="max-xl:hidden"
            >
              <PanelRightOpen className="h-4 w-4" />
            </Button>
          )}

          {/* Below xl the side panel is hidden outright, and its re-open button
              with it — so a tablet or phone had no route to the group's
              configuration from this page at all. This opens the same panel as
              a sheet. */}
          {!isFullscreen && (
            <Button
              variant="outline"
              size="sm"
              onClick={() => setConfigSheetOpen(true)}
              title={t("groups.showConfig", "Show config panel")}
              aria-label={t("groups.showConfig", "Show config panel")}
              className="xl:hidden"
              data-testid="open-config-sheet"
            >
              <Settings2 className="h-4 w-4" />
            </Button>
          )}

          {/* Standing-team workspace (I13) — persistent backlog + cadences. */}
          {!isFullscreen && (
            <Button
              variant="outline"
              size="sm"
              onClick={() => navigate(`/manage/groups/${groupId}/workspace?version=${version}`)}
              title={t("groupWorkspace.title", "Backlog & schedule")}
              data-testid="open-workspace-btn"
            >
              <SquareKanban className="h-4 w-4" />
              <span className="hidden sm:inline">{t("groupWorkspace.navLabel", "Backlog & schedule")}</span>
            </Button>
          )}

          {/* Fullscreen toggle */}
          <Button
            variant="outline"
            size="sm"
            onClick={() =>
              isFullscreen ? setIsFullscreen(false) : guardConfigDiscard(() => setIsFullscreen(true))
            }
            title={isFullscreen
              ? t("groups.exitFullscreen", "Exit fullscreen")
              : t("groups.enterFullscreen", "Fullscreen")}
            aria-label={isFullscreen
              ? t("groups.exitFullscreen", "Exit fullscreen")
              : t("groups.enterFullscreen", "Fullscreen")}
            aria-pressed={isFullscreen}
            data-testid="group-fullscreen-toggle"
          >
            {isFullscreen ? (
              <Minimize2 className="h-4 w-4" />
            ) : (
              <Maximize2 className="h-4 w-4" />
            )}
          </Button>
        </div>
      </div>

      {/* Three-panel layout */}
      <div className="flex flex-1 min-h-0 mt-2 gap-2">
        {/* LEFT: Discussion history — hidden on small screens and in fullscreen */}
        {!isFullscreen && showDiscussions && (
          <div className="w-64 shrink-0 flex flex-col rounded-xl border border-border bg-card overflow-hidden max-lg:hidden">
            <div className="p-3 border-b border-border flex items-center justify-between">
              <h3 className="text-xs font-semibold uppercase tracking-wider text-muted-foreground flex items-center gap-1.5">
                <Clock className="h-3 w-3" />
                {t("groups.discussions", "Discussions")}
              </h3>
              <div className="flex items-center gap-1">
                <button
                  type="button"
                  onClick={handleNewDiscussion}
                  className="flex items-center gap-0.5 rounded px-1.5 py-0.5 text-[10px] font-medium text-primary hover:bg-primary/10 transition-colors"
                  title={t("groups.newDiscussion", "New Discussion")}
                  aria-label={t("groups.newDiscussion", "New Discussion")}
                  data-testid="new-discussion-btn"
                >
                  <Plus className="h-3 w-3" />
                  {t("groups.newShort", "New")}
                </button>
                <button
                  type="button"
                  onClick={() => setShowDiscussions(false)}
                  className="p-0.5 rounded hover:bg-secondary/50 text-muted-foreground hover:text-foreground transition-colors"
                  title={t("groups.hideDiscussions", "Hide discussions panel")}
                  aria-label={t("groups.hideDiscussions", "Hide discussions panel")}
                >
                  <PanelLeftClose className="h-3.5 w-3.5" />
                </button>
              </div>
            </div>
            <div className="flex-1 overflow-y-auto">
              {discussionListContent}
            </div>
          </div>
        )}

        {/* CENTER: Transcript + Input */}
        <div className="flex-1 min-w-0 rounded-xl border border-border bg-card overflow-hidden flex flex-col">
          {/* Config-drift recovery guidance — the resume was aborted but the
              discussion is still awaiting approval; the pause is recoverable. */}
          {streamState.state === "FAILED" && streamState.errorKind === "config_drift" && (
            <div
              className="flex items-start gap-2 border-b border-warn-500/30 bg-warn-500/5 px-4 py-2.5"
              data-testid="group-drift-banner"
            >
              <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warn-500" aria-hidden="true" />
              <div className="text-xs">
                <p className="font-medium text-warn-600 dark:text-warn-400">
                  {t("groups.driftTitle", "Team configuration changed while paused")}
                </p>
                <p className="mt-0.5 text-muted-foreground">
                  {t("groups.driftRecovery", "The resume was aborted because the team's phases changed. The discussion is still awaiting approval — fix the configuration (Edit, in the Configuration panel) and approve again, or cancel it.")}
                </p>
              </div>
            </div>
          )}
          {/* The live connection dropped without the server saying the run ended.
              It may still be going, so this is a notice, not an error: the page
              follows the saved discussion from here (the Workforce board says
              the same). */}
          {streamState.interrupted && (!selectedConvId || selectedConvId === streamState.conversationId) && (
            <div
              className="border-b border-warning/30 bg-warning/5 px-4 py-2.5"
              role="status"
              data-testid="group-stream-interrupted"
            >
              <p className="text-xs text-muted-foreground">
                {t(
                  "groups.streamInterrupted",
                  "The live connection was lost. Showing the saved discussion, which keeps updating while it runs.",
                )}
              </p>
            </div>
          )}
          {showResuming && (
            <div
              className="border-b border-primary/30 bg-primary/5 px-4 py-2.5"
              role="status"
              data-testid="group-human-turn-resuming"
            >
              <p className="text-xs text-muted-foreground">
                {t(
                  "groups.humanTurnResuming",
                  "Your response was recorded. The discussion is resuming — this page follows it and updates every few seconds.",
                )}
              </p>
            </div>
          )}
          {/* The transcript is passed through untouched — DiscussionPanel only
              adds the transcript / overview / split switch around it, so
              approvals, human turns and the composer keep working unchanged. */}
          <DiscussionPanel
            className="flex-1 min-h-0 overflow-hidden"
            surface="group-detail"
            // The PERSISTED document, even while streaming — unlike the
            // transcript below. The digest overlays live frames onto it per
            // key, and `continueStream` seeds neither its cost nor its stance
            // map from the stored document, so nulling this made a
            // continuation drop the previous round's spend and positions.
            conversation={panelConversation}
            streamState={isStreamActive || showStreamFallback ? streamState : undefined}
            configPhases={safeConfig.phases}
            rosterDisplayNames={rosterDisplayNames}
            style={groupConfig.style as DiscussionStyle}
            outcome={
              hasDisplayableDecision(displayDecision) ? (
                <DecisionRecordCard decision={displayDecision} />
              ) : undefined
            }
            extras={
              <>
                {/* The task board lives inside DiscussionTranscript, which is
                    unmounted in Overview mode — so without this a TASK_FORCE
                    discussion loses the very surface the style recipe puts
                    first. */}
                {persistedTaskBoard}
                <DiscussionInsights
                  conversation={panelConversation}
                  retroRecorded={isStreamActive ? streamState.retroRecorded : undefined}
                  artifactUpdates={isStreamActive ? streamState.artifactUpdates : undefined}
                  teamHandoffs={isStreamActive ? streamState.teamHandoffs : undefined}
                />
              </>
            }
            transcript={
              <DiscussionTranscript
                conversation={isStreamActive ? null : (selectedConversation ?? null)}
                streamState={isStreamActive || showStreamFallback ? streamState : undefined}
                isLoading={convLoading && !!selectedConvId && !showStreamFallback}
                discussionStyle={groupConfig.style as DiscussionStyle}
                preConfiguredTasks={groupConfig.tasks}
                rosterDisplayNames={rosterDisplayNames}
                onApprove={handleApproveDiscussion}
                onCancelDiscussion={handleCancelDiscussion}
                isDeciding={cancelDiscussionMutation.isPending || isApproving}
                onSubmitHumanInput={handleSubmitHumanInput}
                isSubmittingHumanInput={submitHumanInputMutation.isPending}
                humanTurnTimeout={groupConfig.humanMemberConfig?.turnTimeout}
              />
            }
          />
          {/* Post-COMPLETED lifecycle action bar — driven entirely by the
              backend's availableActions (never hardcoded). Hidden while a live
              stream is active and absent once the conversation is CLOSED (empty
              availableActions). Distinct from the DiscussionInput below, which
              always starts a brand-new discussion. */}
          {!isStreamActive &&
            selectedConversation &&
            (selectedConversation.availableActions?.length ?? 0) > 0 && (
              <DiscussionActions
                availableActions={selectedConversation.availableActions!}
                members={safeConfig.members}
                isPending={actionPending}
                onFollowup={handleFollowupMember}
                onCloseDiscussion={handleCloseConversation}
              />
            )}
          {/* What the composer will do with a selected discussion that could be
              continued — stated, not implied by which one happens to be open. */}
          {!isStreamActive &&
            selectedConversation &&
            (selectedConversation.availableActions ?? []).includes("continue") && (
              <div
                role="group"
                aria-label={t("groups.composerMode", "What to do with your message")}
                className="flex items-center gap-1 border-t border-border bg-card/60 px-3 pt-2"
                data-testid="composer-mode-toggle"
              >
                {(["new", "continue"] as const).map((intent) => (
                  <button
                    key={intent}
                    type="button"
                    aria-pressed={inputMode === intent}
                    onClick={() => setComposerIntent(intent)}
                    className={cn(
                      "rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-colors",
                      inputMode === intent
                        ? "border-primary/40 bg-primary/10 text-primary"
                        : "border-transparent text-muted-foreground hover:bg-secondary/50 hover:text-foreground",
                    )}
                    data-testid={`composer-mode-${intent}`}
                  >
                    {intent === "new"
                      ? t("groups.composerModeNew", "New discussion")
                      : t("groups.composerModeContinue", "Continue this discussion")}
                  </button>
                ))}
              </div>
            )}
          {/* Input always at the bottom of the transcript panel */}
          <DiscussionInput
            onSubmit={handleInputSubmit}
            isLoading={streamState.isStreaming}
            mode={inputMode === "continue" ? "continue" : "new"}
            disabled={inputMode === "disabled"}
            disabledMessage={disabledMessage}
          />
        </div>

        {/* RIGHT: Config panel — hidden on small screens and in fullscreen */}
        {/* Not while the sheet is open: below `xl` this block is CSS-hidden
            rather than unmounted, so the two would be live at once — duplicate
            test ids in the DOM and two panels with independent editing state. */}
        {showConfig && !isFullscreen && !configSheetOpen && (
          <div className="w-72 shrink-0 rounded-xl border border-border bg-card overflow-hidden flex flex-col max-xl:hidden">
            <div className="p-3 border-b border-border flex items-center justify-between">
              <h3 className="text-xs font-semibold uppercase tracking-wider text-muted-foreground flex items-center gap-1.5">
                <Settings2 className="h-3 w-3" />
                {t("groups.configuration", "Configuration")}
              </h3>
              <button
                type="button"
                onClick={() => guardConfigDiscard(() => setShowConfig(false))}
                className="p-0.5 rounded hover:bg-secondary/50 text-muted-foreground hover:text-foreground transition-colors"
                title={t("groups.hideConfig", "Hide config panel")}
                aria-label={t("groups.hideConfig", "Hide config panel")}
              >
                <PanelRightClose className="h-3.5 w-3.5" />
              </button>
            </div>
            <GroupConfigPanel
              key={groupId}
              config={safeConfig}
              groupId={groupId}
              groupVersion={version}
              onVersionChange={setVersion}
              onEditingChange={setConfigEditing}
              className="flex-1 min-h-0"
            />
            <ChangeHistoryPanel
              key={`history-${groupId}`}
              collection={{ store: "groupstore", plural: "groups" }}
              resourceId={groupId ?? ""}
              currentVersion={version}
              latestVersion={version}
              className="max-h-[50%] shrink-0 overflow-y-auto rounded-none border-x-0 border-b-0 shadow-none"
            />
          </div>
        )}
      </div>

      {/* The same configuration panel, as a sheet, for viewports where the
          sidebar is hidden. One `GroupConfigPanel`, two placements. */}
      <AccessibleDialog
        open={configSheetOpen}
        onClose={() => guardConfigDiscard(() => setConfigSheetOpen(false))}
        title={t("groups.configuration", "Configuration")}
        testId="config-sheet-dialog"
      >
        <div className="max-h-[70vh] overflow-y-auto" data-testid="config-sheet">
          <GroupConfigPanel
            key={`sheet-${groupId}`}
            config={safeConfig}
            groupId={groupId}
            groupVersion={version}
            onVersionChange={setVersion}
            onEditingChange={setConfigEditing}
          />
          <ChangeHistoryPanel
            key={`history-${groupId}`}
            collection={{ store: "groupstore", plural: "groups" }}
            resourceId={groupId ?? ""}
            currentVersion={version}
            latestVersion={version}
            className="rounded-none border-x-0 border-b-0 shadow-none"
          />
        </div>
      </AccessibleDialog>

      {/* Delete confirmation — permanent, and offered on a running discussion
          too, so it is the one of the pair that most needs asking. */}
      <AlertDialog
        open={deleteTarget !== null}
        onOpenChange={(open) => {
          if (!open) setDeleteTarget(null);
        }}
        title={t("groups.confirmDeleteDiscussionTitle", "Delete this discussion?")}
        description={
          deleteTarget &&
          ((streamState.isStreaming && streamState.conversationId === deleteTarget) ||
            isActiveConversationState(conversations?.find((c) => c.id === deleteTarget)?.state))
            ? t(
                "groups.confirmDeleteLiveDiscussionDescription",
                "This discussion is still running. It is stopped, and the transcript and everything in it are removed permanently. This cannot be undone.",
              )
            : t(
                "groups.confirmDeleteDiscussionDescription",
                "The transcript and everything in it are removed permanently. This cannot be undone.",
              )
        }
        confirmLabel={t("common.delete", "Delete")}
        cancelLabel={t("common.cancel")}
        variant="destructive"
        onConfirm={() => {
          if (deleteTarget) handleDeleteConversation(deleteTarget);
          setDeleteTarget(null);
        }}
      />

      {/* An inline config editor is open and the panel is about to go away. */}
      <AlertDialog
        open={discardAction !== null}
        onOpenChange={(open) => {
          if (!open) setDiscardAction(null);
        }}
        title={t("groups.discardEditsTitle", "Discard unsaved edits?")}
        description={t(
          "groups.discardEditsDescription",
          "A section of the configuration is still being edited. Closing the panel discards what you changed there.",
        )}
        confirmLabel={t("groups.discardEditsConfirm", "Discard")}
        cancelLabel={t("groups.keepEditing", "Keep editing")}
        variant="destructive"
        onConfirm={() => {
          const action = discardAction;
          setDiscardAction(null);
          setConfigEditing(false);
          action?.();
        }}
      />

      {/* Cancel confirmation — the hover "X" must not abort a discussion on a
          single (mis-)click next to the Delete icon. */}
      <AlertDialog
        open={cancelTarget !== null}
        onOpenChange={(open) => {
          if (!open) setCancelTarget(null);
        }}
        title={t("hitl.confirmCancelGroupTitle", "Cancel discussion?")}
        description={t("hitl.confirmCancelGroupDescription", "Cancel this discussion? Any in-progress work is aborted.")}
        confirmLabel={t("hitl.confirmCancelGroupButton", "Cancel discussion")}
        cancelLabel={t("hitl.confirmDismiss", "Go back")}
        variant="destructive"
        isPending={cancelDiscussionMutation.isPending}
        onConfirm={() => {
          if (cancelTarget) handleCancelDiscussion(cancelTarget);
          setCancelTarget(null);
        }}
      />
    </div>
  );
}

/** Mobile-friendly dropdown for discussion history (replaces Popover) */
function HistoryDropdown({
  historyOpen,
  setHistoryOpen,
  conversationCount,
  isFullscreen,
  onNewDiscussion,
  children,
}: {
  historyOpen: boolean;
  setHistoryOpen: (v: boolean) => void;
  conversationCount: number;
  isFullscreen?: boolean;
  onNewDiscussion?: () => void;
  children: React.ReactNode;
}) {
  const { t } = useTranslation();
  const dropdownRef = useRef<HTMLDivElement>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);

  // Click-outside and Escape to close. Escape returns focus to the trigger and
  // is consumed, so it does not also leave fullscreen.
  useEffect(() => {
    if (!historyOpen) return;
    function handleClick(e: MouseEvent) {
      if (dropdownRef.current && !dropdownRef.current.contains(e.target as Node)) {
        setHistoryOpen(false);
      }
    }
    function handleKey(e: KeyboardEvent) {
      if (e.key !== "Escape" || e.defaultPrevented) return;
      e.preventDefault();
      setHistoryOpen(false);
      triggerRef.current?.focus();
    }
    document.addEventListener("mousedown", handleClick);
    document.addEventListener("keydown", handleKey);
    return () => {
      document.removeEventListener("mousedown", handleClick);
      document.removeEventListener("keydown", handleKey);
    };
  }, [historyOpen, setHistoryOpen]);

  return (
    <div ref={dropdownRef} className={cn("relative", !isFullscreen && "lg:hidden")}>
      <Button
        ref={triggerRef}
        variant="outline"
        size="sm"
        className="relative"
        onClick={() => setHistoryOpen(!historyOpen)}
        aria-label={t("groups.discussions", "Discussions")}
        aria-expanded={historyOpen}
        title={t("groups.discussions", "Discussions")}
        data-testid="history-dropdown-trigger"
      >
        <History className="h-4 w-4" />
        {conversationCount > 0 && (
          <span className="absolute -top-1 -end-1 flex h-4 w-4 items-center justify-center rounded-full bg-primary text-[9px] font-bold text-primary-foreground">
            {conversationCount}
          </span>
        )}
      </Button>
      {historyOpen && (
        <div className="absolute end-0 top-full mt-1 z-50 w-72 rounded-xl border border-border bg-card shadow-lg max-h-80 overflow-y-auto animate-in fade-in-0 zoom-in-95 duration-150">
          <div className="p-3 border-b border-border flex items-center justify-between">
            <h3 className="text-xs font-semibold uppercase tracking-wider text-muted-foreground flex items-center gap-1.5">
              <Clock className="h-3 w-3" />
              {t("groups.discussions", "Discussions")}
            </h3>
            {onNewDiscussion && (
              <button
                type="button"
                onClick={() => {
                  onNewDiscussion();
                  setHistoryOpen(false);
                }}
                className="flex items-center gap-0.5 rounded px-1.5 py-0.5 text-[10px] font-medium text-primary hover:bg-primary/10 transition-colors"
                title={t("groups.newDiscussion", "New Discussion")}
                aria-label={t("groups.newDiscussion", "New Discussion")}
                data-testid="new-discussion-btn-mobile"
              >
                <Plus className="h-3 w-3" />
                {t("groups.newShort", "New")}
              </button>
            )}
          </div>
          {children}
        </div>
      )}
    </div>
  );
}
