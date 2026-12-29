import { conflictDetails, type ConflictDetails } from "@eddi/app-kit/lib/conflict-details";
import { DeleteAgentDialog } from "@/components/agents/delete-agent-dialog";
import { CatalogListingToggle } from "@eddi/app-kit/components/shared/catalog-listing-toggle";
import { AgentPresentationSection } from "@/components/editors/agent-presentation-section";
import { ConversationReviewSection } from "@/components/editors/conversation-review-section";
import { RatingConfigSection } from "@/components/editors/rating-config-section";
import { HealthConfigSection } from "@/components/editors/health-config-section";
import { HitlOversightSection } from "@/components/editors/hitl-oversight-section";
import { TurnBehaviourSection } from "@/components/editors/turn-behaviour-section";
import { AgentFeedbackStrip } from "@/components/feedback/agent-feedback-strip";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import { RequestAccessPanel } from "@/components/workspaces/request-access-panel";
import { isForbidden } from "@/lib/access";
import { AgentTestsSection } from "@/components/agent-tests/agent-tests-section";
import { useChangeNote } from "@/hooks/use-change-note";
import { changeNoteProblemText } from "@eddi/app-kit/lib/change-note-state";
import { ChangeNoteField } from "@eddi/app-kit/components/shared/change-note-field";
import { ChangeHistoryPanel } from "@/components/changes/change-history-panel";
import { AgentHealthPanel } from "@/components/health/agent-health-panel";
import { useState, useEffect, useCallback, useLayoutEffect, useMemo, useId, useRef } from "react";
import { useTranslation } from "react-i18next";
import { useBrand } from "@eddi/app-kit/hooks/use-brand";
import { deployedEnvironments, isLiveAtRequestedVersion, preferredChatEnvironment } from "@eddi/app-kit/lib/deployment-environments";
import type { Environment } from "@eddi/app-kit/lib/constants";
import { useQueryClient } from "@tanstack/react-query";
import { useParams, Link, useNavigate } from "react-router-dom";
import {
  ArrowLeft,
  Bot,
  Workflow,
  Rocket,
  Clock,
  AlertTriangle,
  Plus,
  Trash2,
  RefreshCw,
  AlertCircle,
  ExternalLink,
  Settings,
  Download,
  Copy,
  Server,
  MessageSquare,
  Handshake,
  Link2,
  X,
  ChevronDown,
  ChevronRight,
  ArrowUpCircle,
  Sparkles,
  Info,
  CircleDashed,
  Save,
  Undo2,
  GitCompareArrows,
} from "lucide-react";
import { cn, formatRelativeTime } from "@eddi/app-kit/lib/utils";
import { accessForDetail } from "@/lib/access";
import { OwningAgentContext } from "@/hooks/use-owning-agent";
import { useSpaces } from "@/hooks/use-spaces";
import { useIsAdminOrUnknown } from "@eddi/app-kit/hooks/use-auth";
import { toast } from "sonner";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { Button } from "@eddi/ui";
import {
  useAgent,
  useDeploymentStatus,
  useDeploymentStatuses,
  useUndeployAgent,
  useDeleteAgent,
  useDuplicateAgent,
  useGenerateAgentSigningKey,
  useRevokeAgentSigningKey,
  useSupersedeAgentSigningKey,
  useSetAgentMinimumSignatureAlgorithm,
  useAgentVersions,
  useUpdateAgent,
  useUpdateAgentDescriptor,
} from "@eddi/app-kit/hooks/use-agents";
import { EditableTitle } from "@/components/shared/editable-title";
import { showSavedNotLiveToast } from "@/lib/save-not-live-toast";
import { allowNextNavigation, useUnsavedChangesGuard } from "@eddi/app-kit/hooks/use-unsaved-changes-guard";
import {
  agentJson,
  applyChangedFields,
  rebaseAgentDraft,
  withHitlField,
  type HitlConflict,
  changedAgentFields,
  isAgentDraftDirty,
  type AgentEdit,
} from "@/lib/agent-draft";
import { parseVersionFromLocation } from "@eddi/app-kit/lib/api/location-version";
import { agentKeys, chatKeys } from "@eddi/app-kit/lib/query-keys";
import { MAX_CONTINUATIONS } from "@/lib/continuation";
import { AccessibleDialog } from "@eddi/app-kit/components/ui/accessible-dialog";
import { UnsavedChangesDialog } from "@eddi/app-kit/components/ui/unsaved-changes-dialog";
import { ResourceDiffViewer } from "@/components/agents/resource-diff-viewer";
import { ExportAgentDialog } from "@/components/agents/export-agent-dialog";
import { CompatibilityGenerationBadge } from "@/components/agents/compatibility-generation-badge";
import { DeploymentImpactPanel } from "@/components/agents/deployment-impact-panel";
import { useWorkflowDescriptors } from "@/hooks/use-workflows";
import { openConversationsRefusal, parseResourceUri, type EnvironmentStatus, type Agent, type SignatureAlgorithm } from "@eddi/app-kit/lib/api/agents";
import { useDeployWithGrants, isGrantFailure } from "@eddi/app-kit/hooks/use-deploy-with-grants";
import { deployFailureMessage, fixGrantAndRedeploy, reportDeployOutcome, showDeployWarning } from "@eddi/app-kit/lib/deploy-outcome";
import { useLatestVersions } from "@/hooks/use-latest-versions";
import { useChatDrawerStore } from "@/hooks/use-chat-drawer";
import { useChatStore, useStartConversation } from "@eddi/app-kit/hooks/use-chat";
import {
  SecurityIdentitySection,
  CapabilitiesSection,
  UserMemorySection,
  MemoryPolicySection,
  SessionManagementSection,
  LimitsSection,
  ContinuationSection,
  HitlConfigSection,
  ChannelsSection,
} from "@/components/editors/agent-config-sections";
import { afterCommit, commitFocusedField } from "@/lib/commit-focused-field";

/* ─── Status icons (labels resolved via i18n in component) ─── */
const statusIcons = {
  READY: { icon: Rocket, color: "text-emerald-500", bg: "bg-emerald-500/10" },
  IN_PROGRESS: { icon: Clock, color: "text-warn-500", bg: "bg-warn-500/10" },
  ERROR: { icon: AlertTriangle, color: "text-destructive", bg: "bg-destructive/10" },
  NOT_FOUND: { icon: CircleDashed, color: "text-muted-foreground", bg: "bg-muted" },
};

const envLabels: Record<string, string> = {
  production: "agentDetail.envProduction",
  test: "agentDetail.envTest",
};

/** A keyboard save typed in a dialog belongs to the dialog, not to the agent behind it. */
const PAGE_DIALOG_SELECTOR = '[role="dialog"], [role="alertdialog"]';

/* ─── Main page ─── */
export function AgentDetailPage() {
  const { id } = useParams<{ id: string }>();
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();

  const [version, setVersion] = useState<number | undefined>(undefined);
  const [showAddWorkflow, setShowAddWorkflow] = useState(false);
  /**
   * The agent document as edited on this page, or `null` while nothing has been
   * touched. Every section edits it; nothing reaches the backend until Save,
   * which writes it as ONE new version.
   */
  const [draft, setDraft] = useState<Agent | null>(null);
  const [showDiscardDialog, setShowDiscardDialog] = useState(false);
  const [showReviewDialog, setShowReviewDialog] = useState(false);
  /**
   * Set when a save hit a 409: the document the draft was built on. Once the
   * page has moved onto the newer version, the draft's own edits are re-applied
   * on top of it (see the effect below), so another client's change is kept.
   */
  const [rebaseFrom, setRebaseFrom] = useState<Agent | null>(null);
  /** `hitlConfig` fields somebody else changed too: saving waits for a choice. */
  const [conflicts, setConflicts] = useState<HitlConflict[]>([]);
  /** Bumped when a saved value is taken, so the sections drop what they held. */
  const [resolveCount, setResolveCount] = useState(0);
  const [showDeleteDialog, setShowDeleteDialog] = useState(false);
  /** What the server said still depends on the agent, when it refused the delete (409). */
  const [deleteConflict, setDeleteConflict] = useState<ConflictDetails | null>(null);
  /** The delete was refused because the agent has active conversations; the dialog asks before ending them. */
  const [deleteOpenConversations, setDeleteOpenConversations] = useState<{ count: number | null } | null>(null);
  const [showExportDialog, setShowExportDialog] = useState(false);
  // Undeploy confirmation — tracks which environment is being undeployed plus
  // the two destructive query options (default OFF).
  const [undeployTarget, setUndeployTarget] = useState<{ environment: string } | null>(null);
  const [undeployEndConversations, setUndeployEndConversations] = useState(false);
  const [undeployPreviousVersions, setUndeployPreviousVersions] = useState(false);

  // Reset version when navigating to a different agent (React reuses
  // the component, so useState values persist across route param changes).
  /** The agent on screen now, for async completions started on another one. */
  const currentIdRef = useRef(id);
  useEffect(() => {
    currentIdRef.current = id;
    setVersion(undefined);
    setDraft(null);
    setRebaseFrom(null);
    setConflicts([]);
    setShowReviewDialog(false);
    setShowDiscardDialog(false);
    // A refusal belongs to the agent it was given for: carried over, the dialog's
    // "End conversations and delete" would send endAllActiveConversations for an
    // agent the server never refused.
    setShowDeleteDialog(false);
    setDeleteConflict(null);
    setDeleteOpenConversations(null);
  }, [id]);

  const { data: versions, error: versionsQueryError, refetch: refetchVersions } = useAgentVersions(id!);
  // Fatal only while there is no list at all: a failed background refetch keeps
  // the one already on screen.
  const versionsError = versions ? null : versionsQueryError;
  // Delete (and sharing) need OWN. An EDIT grantee was offered Delete here and
  // met a 403 — the agents list already hid it for them via the same level.
  // Only consulted when no descriptor for this id came back — see accessForDetail.
  // `enforcement`, not `enabled`: a failed /workspaces must not read as "off".
  const workspacesEnforced = useSpaces().enforcement;
  const access = accessForDetail(versions, id, workspacesEnforced);
  // A viewer gets the configuration to read, not to change or deploy. Also true
  // while the descriptors are loading (`access` offers nothing until then).
  const readOnly = !access.canEdit;

  /** The version unsaved edits were made on: the page stays on it while they are open. */
  const [heldVersion, setHeldVersion] = useState<number | undefined>(undefined);

  // Follow the latest version once the list is in. Until then the version is
  // 0, "not known yet": every query keyed on it waits, so the page neither
  // shows nor deploys another version in the meantime. Falling back to v1
  // here put v1 on screen, deployable and editable, until the list arrived, and
  // an edit made then was saved over the latest version as a v1-based draft.
  const resolvedVersion = version ?? heldVersion ?? (versions ? (versions[0]?.version ?? 1) : 0);

  const {
    data: agent,
    isError,
    error: loadError,
    refetch,
    isPlaceholderData,
  } = useAgent(id!, resolvedVersion);
  /**
   * The document on screen is the PREVIOUS version's, kept while the selected
   * one loads. Every write addresses `resolvedVersion`, so nothing may be edited
   * or saved from it — a section save would otherwise write that document into
   * the version being loaded.
   */
  const configPending = isPlaceholderData;
  const {
    data: deployment,
    isPlaceholderData: deploymentIsPlaceholder,
    isPending: deploymentIsPending,
    isError: deploymentFailed,
  } = useDeploymentStatus(id!, resolvedVersion);
  const {
    data: envStatuses,
    isPlaceholderData: envStatusesArePlaceholder,
    isPending: envStatusesArePending,
    isError: envStatusesFailed,
  } = useDeploymentStatuses(id!, resolvedVersion);
  // Until the status of THIS version has arrived, what is on screen belongs to
  // the one just left (placeholder), or to nothing at all yet (the first fetch),
  // or the lookup failed: the deploy/undeploy button must not act on any of
  // those. An unknown status is not "not deployed" - Deploy would be offered for
  // a version that is already live.
  const statusPending =
    deploymentIsPlaceholder ||
    envStatusesArePlaceholder ||
    deploymentIsPending ||
    envStatusesArePending ||
    (deploymentFailed && !deployment) ||
    (envStatusesFailed && !envStatuses);
  // Chat where the agent is ACTUALLY live. Production wins when it is live (the
  // environment a reader assumes), otherwise the first live one — which is what
  // makes a test-only agent reachable at all.
  const liveEnvironments = deployedEnvironments(envStatuses);
  const chatEnvironment: Environment = preferredChatEnvironment(liveEnvironments);
  /**
   * Whether a chat is reachable AT ALL, and therefore whether the chat controls
   * appear. Derived from every environment, not from production: `isDeployed`
   * below is production-only (it drives the production deploy/undeploy toggle),
   * and reusing it here hid the Chat button from a test-only agent — the exact
   * bug this page's sibling card had.
   */
  const isChatReachable = liveEnvironments.length > 0;

  const { deploy: deployWithGrants, isRunning: isDeploying } = useDeployWithGrants();
  const undeployMutation = useUndeployAgent();
  const deleteMutation = useDeleteAgent();
  const duplicateMutation = useDuplicateAgent();
  const updateAgentMutation = useUpdateAgent();
  const changeNote = useChangeNote(id);
  const generateSigningKeyMutation = useGenerateAgentSigningKey();
  const revokeSigningKeyMutation = useRevokeAgentSigningKey();
  const supersedeSigningKeyMutation = useSupersedeAgentSigningKey();
  const setMinimumAlgorithmMutation = useSetAgentMinimumSignatureAlgorithm();
  // Both endpoints are eddi-admin only: whoever can mint or retire a key decides
  // what signs as the agent.
  const mayGenerateSigningKey = useIsAdminOrUnknown();
  const startConversationMutation = useStartConversation();

  const status = deployment?.status ?? "NOT_FOUND";
  // Production may be live at ANOTHER version than the one on screen (a save
  // creates a new version nobody has deployed). Say so, rather than describing
  // only the viewed version as "Not deployed" while v5 serves.
  const productionEntry = envStatuses?.find((e) => e.environment === "production");
  const liveElsewhereVersion =
    status === "NOT_FOUND" && productionEntry?.status === "READY" ? productionEntry.deployedVersion : undefined;
  const config = statusIcons[status];
  const StatusIcon = config.icon;
  const statusLabels: Record<string, string> = {
    READY: t("status.deployed", "Deployed"),
    IN_PROGRESS: t("status.deploying", "Deploying..."),
    ERROR: t("status.error", "Error"),
    NOT_FOUND: t("status.notDeployed", "Not deployed"),
  };
  const statusLabel =
    liveElsewhereVersion !== undefined
      ? t("agentDetail.liveElsewhere", "Live: v{{live}} · Viewing v{{viewing}} (not deployed)", {
          live: liveElsewhereVersion,
          viewing: resolvedVersion,
        })
      : (statusLabels[status] ?? status);
  const isDeployed = status === "READY";
  const isBusy = isDeploying || undeployMutation.isPending || status === "IN_PROGRESS" || statusPending;
  /** Why production is in ERROR, when the backend said (detailed status, EDIT holders only). */
  const deploymentFailure = status === "ERROR" ? deployment?.failure : undefined;

  // Derive agent display name from the version descriptor (the full agent
  // config returned by useAgent does NOT include name/description).
  const agentDisplayName = versions?.[0]?.name || id!;

  // Version staleness detection for workflow references
  const workflowUris = useMemo(
    () => (agent?.workflows ?? []).filter((u) => u.includes("://")),
    [agent?.workflows]
  );
  const { data: latestVersions } = useLatestVersions(workflowUris);
  // Workflow rows show names, not raw ids.
  const { data: workflowDescriptors } = useWorkflowDescriptors(100, 0, "");
  const workflowNames = useMemo(() => {
    const names = new Map<string, string>();
    for (const d of workflowDescriptors ?? []) {
      if (!d.name) continue;
      try {
        names.set(parseResourceUri(d.resource).id, d.name);
      } catch {
        // an unparseable descriptor cannot name a row
      }
    }
    return names;
  }, [workflowDescriptors]);
  const renameMutation = useUpdateAgentDescriptor();

  // ── Draft ──
  /** Whether the HITL section holds a value (email recipients, Slack name, approval context) that cannot be saved (see `HitlConfigSection`). */
  const [hitlNotifyInvalid, setHitlNotifyInvalid] = useState(false);
  /** Whether the approval-timeout box holds text that cannot be saved (see `HitlConfigSection`). */
  const [hitlTimeoutInvalid, setHitlTimeoutInvalid] = useState(false);
  /** Whether a tool approval rule holds a value that cannot be saved (see `ToolApprovalsEditor`). */
  const [hitlToolApprovalsInvalid, setHitlToolApprovalsInvalid] = useState(false);
  /** Whether the Conversation outcomes section holds a value the backend would refuse (see `HealthConfigSection`). */
  const [healthInvalid, setHealthInvalid] = useState(false);
  /** Whether it holds text typed but not added, which is not in `draft` either. */
  const [healthPending, setHealthPending] = useState(false);
  const editable = draft ?? agent;
  // An unsavable value typed into the HITL section (a Slack name with '|', bad email
  // recipients) is not in `draft`, but it is an unsaved edit all the same: it must
  // show as one, enable Discard and trip the leave-page guard.
  const isDirty = isAgentDraftDirty(draft, agent) || hitlNotifyInvalid || healthPending;
  const changedFields = useMemo(() => changedAgentFields(draft, agent), [draft, agent]);
  const isSaving = updateAgentMutation.isPending;
  // While there are unsaved edits, a refetch bringing a version somebody else
  // saved must not move the page onto it: the draft is the whole old document,
  // and saving it there would undo their change without a 409. Held, the save
  // is refused, and the edits are then re-applied on the newer version (which
  // is why `rebaseFrom` releases the hold).
  useEffect(() => {
    setHeldVersion(isDirty && version === undefined && !rebaseFrom ? resolvedVersion : undefined);
  }, [isDirty, version, rebaseFrom, resolvedVersion]);
  // A draft that no longer changes anything (undone by hand) is dropped: kept,
  // it would turn into an edit of whichever version the page showed next.
  useEffect(() => {
    if (draft && agent && !configPending && !isSaving && !rebaseFrom && !isAgentDraftDirty(draft, agent)) setDraft(null);
  }, [draft, agent, configPending, isSaving, rebaseFrom]);
  /**
   * A key generate or revoke in flight. It writes a new version the page then
   * follows, so an edit made meanwhile would build a draft on the version
   * before it and hide the key change until that draft is saved or discarded.
   */
  const keyChangePending =
    generateSigningKeyMutation.isPending ||
    revokeSigningKeyMutation.isPending ||
    supersedeSigningKeyMutation.isPending ||
    setMinimumAlgorithmMutation.isPending;
  /**
   * Each section's own `disabled`. A viewer's sections are disabled one by one,
   * not through the fieldset: a disabled fieldset also disables the headers
   * that expand a section, and a viewer must still be able to open one to read it.
   */
  const sectionsDisabled = isSaving || keyChangePending || readOnly;
  /** Whether any of these top-level fields holds an unsaved edit. */
  const touched = (...fields: string[]) => fields.some((f) => changedFields.has(f));

  const editAgent = useCallback<AgentEdit>(
    (next) => {
      // No draft for a viewer: the backend refuses their save (EDIT), so there
      // is nothing to hold an edit for.
      if (!agent || !editable || configPending || keyChangePending || readOnly) return;
      // Applied onto the latest draft, not taken wholesale: an edit built from
      // a slightly older render must not undo the one before it.
      setDraft((prev) => applyChangedFields(prev ?? agent, editable, next));
    },
    [agent, editable, configPending, keyChangePending, readOnly],
  );

  /** Whether the max-cost box holds an amount that cannot be saved (see `LimitsSection`). */
  const [ceilingInvalid, setCeilingInvalid] = useState(false);
  /** Whether the max-continuations box holds a count that cannot be saved (see `ContinuationSection`). */
  const [continuationInvalid, setContinuationInvalid] = useState(false);
  /** Bumped by a discard so sections holding state outside the draft start over. */
  const [discardCount, setDiscardCount] = useState(0);
  /** Whether the Ratings section holds a value the backend would refuse (see `RatingConfigSection`). */
  const [ratingInvalid, setRatingInvalid] = useState(false);
  /** Whether the Review and oversight section holds a value the backend would refuse (see `HitlOversightSection`). */
  const [oversightInvalid, setOversightInvalid] = useState(false);
  /** Whether the User Memory section holds a value the backend would refuse (see `UserMemorySection`). */
  const [memoryInvalid, setMemoryInvalid] = useState(false);

  /** Writes the draft as one new version. Resolves whether it landed. */
  const saveDraft = useCallback(async (): Promise<boolean> => {
    if (!isDirty) return true;
    // Every save path comes through here — the buttons, the shortcut and the
    // leave-page guard — so this is the one place that can refuse them all.
    if (configPending) {
      // The version being loaded is the one the save would address, while the
      // draft still sits on the previous one: wait until its edits are carried over.
      toast.error(t("agentDetail.saveWaitForVersion", "The latest version is still loading — save again in a moment."));
      return false;
    }
    if (ceilingInvalid) {
      toast.error(t("agentDetail.maxCostInvalid", "Enter an amount of 0 or more, or leave empty for unlimited."));
      return false;
    }
    if (continuationInvalid) {
      toast.error(
        t("agentDetail.maxContinuationsInvalid", "Enter a whole number from 0 to {{max}}, or leave empty for off.", {
          max: MAX_CONTINUATIONS,
        }),
      );
      return false;
    }
    if (hitlNotifyInvalid) {
      toast.error(
        t(
          "agentDetail.hitlNotifyFixBeforeSave",
          "Fix the highlighted Human-in-the-Loop settings (approval email recipients, Slack integration name, approval context), or switch them off, before saving.",
        ),
      );
      return false;
    }
    if (hitlTimeoutInvalid) {
      toast.error(
        t(
          "agentDetail.hitlTimeoutFixBeforeSave",
          "Enter the approval timeout as an ISO-8601 duration (for example PT15M), or choose a policy without a timeout, before saving.",
        ),
      );
      return false;
    }
    if (hitlToolApprovalsInvalid) {
      toast.error(
        t(
          "agentDetail.toolApprovalsFixBeforeSave",
          "Fix the tool approval field marked in red (for example the timeout, as an ISO-8601 duration such as PT15M) before saving.",
        ),
      );
      return false;
    }
    if (ratingInvalid) {
      toast.error(t("agentDetail.rating.invalid", "Fix the highlighted fields in Ratings before saving."));
      return false;
    }
    if (healthInvalid) {
      toast.error(t("agentDetail.outcomes.invalid", "Fix the highlighted fields in Conversation outcomes before saving."));
      return false;
    }
    if (oversightInvalid) {
      toast.error(t("agentDetail.oversight.invalid", "Fix the highlighted fields in Review and oversight before saving."));
      return false;
    }
    if (memoryInvalid) {
      toast.error(t("agentDetail.memory.invalid", "Fix the highlighted fields in User Memory before saving."));
      return false;
    }
    // Only an unsavable or not yet added value was pending, and it was refused above.
    if (!draft) return true;
    if (conflicts.length > 0) {
      toast.error(
        t(
          "agentDetail.mergeConflict.resolveFirst",
          "Choose which value to keep for the settings you and someone else both changed, before saving.",
        ),
      );
      return false;
    }
    if (!changeNote.check()) {
      toast.error(changeNoteProblemText(t, changeNote));
      return false;
    }
    const sent = draft;
    try {
      const result = await updateAgentMutation.mutateAsync({
        id: id!,
        version: resolvedVersion,
        agent: sent,
        change: changeNote.change(),
      });
      changeNote.clear();
      const created = parseVersionFromLocation(result?.location);
      // Edits made while the request was in flight stay in the draft.
      setDraft((current) => (current === sent ? null : current));
      // Follow the version the save created. The mutation has already seeded
      // its cache with what was sent, so the page does not flash the old one.
      if (created !== null) setVersion(created);
      // Every save writes a new agent version that is not what is serving: say
      // which one, and offer the deploy that closes the gap.
      showSavedNotLiveToast({ t, queryClient, agentId: id!, newAgentVersion: created });
      return true;
    } catch (err) {
      if (isApiError(err) && err.status === 409) {
        // Someone saved a newer version meanwhile. Keep the edits, follow the
        // latest version again (a save pins the one it created), and refetch;
        // the rebase effect then moves the edits onto that version.
        if (agent) setRebaseFrom(agent);
        setVersion(undefined);
        void queryClient.invalidateQueries({ queryKey: agentKeys.all });
        toast.error(
          t(
            "agentDetail.saveConflict",
            "This agent was changed elsewhere since you opened it. Your edits are kept: review them and save again.",
          ),
        );
      } else {
        toast.error(getErrorMessage(err));
      }
      return false;
    }
  }, [
    draft,
    isDirty,
    configPending,
    agent,
    changeNote,
    updateAgentMutation,
    id,
    resolvedVersion,
    queryClient,
    t,
    ceilingInvalid,
    continuationInvalid,
    hitlNotifyInvalid,
    hitlTimeoutInvalid,
    hitlToolApprovalsInvalid,
    ratingInvalid,
    healthInvalid,
    oversightInvalid,
    memoryInvalid,
    conflicts,
  ]);

  useEffect(() => {
    if (!rebaseFrom || !agent || agent === rebaseFrom) return;
    // Only what the user changed is carried over; everything else comes from the
    // newer version.
    if (draft) {
      const rebased = rebaseAgentDraft(agent, rebaseFrom, draft);
      setDraft(rebased.draft);
      // A choice still open from an earlier refusal stays open, against the newest value.
      setConflicts((open) => {
        const newer = (agent.hitlConfig ?? {}) as Record<string, unknown>;
        const earlier = open
          .filter((c) => !rebased.conflicts.some((r) => r.field === c.field))
          .map((c) => ({ ...c, mine: (draft.hitlConfig as Record<string, unknown> | undefined)?.[c.field], theirs: newer[c.field] }));
        return [...earlier, ...rebased.conflicts];
      });
    }
    setRebaseFrom(null);
  }, [agent, rebaseFrom, draft]);

  function resolveConflict(conflict: HitlConflict, useSaved: boolean) {
    if (useSaved) {
      setDraft((current) => (current ? withHitlField(current, conflict.field, conflict.theirs) : current));
      setResolveCount((n) => n + 1);
    }
    setConflicts((open) => open.filter((c) => c.field !== conflict.field));
  }

  function confirmDiscard() {
    setDraft(null);
    changeNote.clear();
    setConflicts([]);
    // Section-local state (a retained unsavable draft) is not in `draft`: remount.
    setDiscardCount((n) => n + 1);
    setShowDiscardDialog(false);
    setShowReviewDialog(false);
  }

  // Tab close / reload, and leaving by any in-app navigation — the app's one
  // blocker asks, and offers Save & leave because this page can save on demand.
  useUnsavedChangesGuard(isDirty, { onSave: saveDraft });

  // Ctrl/Cmd+S saves while there is something to save — after the focused
  // field has committed what is typed in it (commitFocusedField): a draft held
  // until blur, a tool-approval pattern for one, was otherwise left out of the
  // save. The draft may only become dirty with that commit, so the shortcut is
  // always listened for and decides from the render that follows.
  //
  // Only for this page's own fields: focus in an open dialog (inline in the
  // page or portalled out of it) or in the chat drawer's composer (outside it) is
  // not the agent editor, and a Ctrl+S there must neither move that field's
  // focus nor save the agent behind it. With nothing focused (the body), the
  // page saves unless a dialog is open.
  const pageRootRef = useRef<HTMLDivElement>(null);
  const latestSave = useRef({ isDirty, isSaving, saveDraft });
  useLayoutEffect(() => {
    latestSave.current = { isDirty, isSaving, saveDraft };
  });
  useEffect(() => {
    function onKeyDown(e: KeyboardEvent) {
      if ((e.ctrlKey || e.metaKey) && !e.altKey && e.key.toLowerCase() === "s") {
        const root = pageRootRef.current;
        if (!root) return;
        const target = e.target instanceof Element ? e.target : document.activeElement;
        const onBody = !target || target === document.body || target === document.documentElement;
        if (onBody) {
          if (document.querySelector(PAGE_DIALOG_SELECTOR)) return;
        } else if (!root.contains(target) || target.closest(PAGE_DIALOG_SELECTOR)) {
          return;
        }
        e.preventDefault();
        commitFocusedField(root);
        afterCommit(() => {
          const latest = latestSave.current;
          if (latest.isDirty && !latest.isSaving) void latest.saveDraft();
        });
      }
    }
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, []);

  /**
   * Grant-aware, waited deploy: a restricted vault key this agent is not
   * granted is settled in the grant dialog first, and a refusal toasts the
   * backend's reason (with Fix for a grant refusal) instead of "started".
   */
  function handleDeploy(environment: string = "production") {
    const options = { agentId: id!, version: resolvedVersion, agentName: agentDisplayName, environment };
    deployWithGrants(options)
      .then((outcome) =>
        reportDeployOutcome(outcome, options, t, t("agentDetail.deployed", "Agent deployed"), () => {
          void queryClient.invalidateQueries({ queryKey: ["agents"] });
        }),
      )
      .catch((err) => toast.error(getErrorMessage(err)));
  }

  function handleFixDeployment() {
    if (!isGrantFailure(deploymentFailure)) return;
    void fixGrantAndRedeploy(
      { agentId: id!, version: resolvedVersion, agentName: agentDisplayName, environment: "production", failure: deploymentFailure },
      t,
      () => void queryClient.invalidateQueries({ queryKey: ["agents"] }),
    );
  }

  function openUndeployDialog(environment: string) {
    setUndeployTarget({ environment });
  }

  function closeUndeployDialog() {
    setUndeployTarget(null);
    setUndeployEndConversations(false);
    setUndeployPreviousVersions(false);
  }

  function confirmUndeploy() {
    if (!undeployTarget) return;
    undeployMutation.mutate(
      {
        environment: undeployTarget.environment,
        agentId: id!,
        version: resolvedVersion,
        endAllActiveConversations: undeployEndConversations,
        undeployAllPreviousVersions: undeployPreviousVersions,
      },
      {
        onSuccess: () => {
          toast.success(t("agents.undeploySuccess", "Agent undeployed"));
          closeUndeployDialog();
        },
        onError: (err) => toast.error(getErrorMessage(err)),
      }
    );
  }

  function closeDeleteDialog(open: boolean) {
    setShowDeleteDialog(open);
    if (!open) {
      setDeleteConflict(null);
      setDeleteOpenConversations(null);
    }
  }

  /**
   * `endAllActiveConversations` is only ever true from the dialog's "End
   * conversations and delete", shown after the server refused for exactly that.
   */
  function handleDelete(endAllActiveConversations = false) {
    const agentId = id!;
    deleteMutation.mutate(
      endAllActiveConversations
        ? { id: agentId, version: resolvedVersion, endAllActiveConversations: true }
        : { id: agentId, version: resolvedVersion },
      {
        onSuccess: ({ conversationsLeftOpen }) => {
          toast.success(t("agents.deleted", "{{name}} deleted", { name: agentDisplayName }));
          if (conversationsLeftOpen) {
            toast.warning(
              t(
                "agents.deletedConversationsLeftOpen",
                "The agent was deleted, but some of its conversations could not be ended. End them with the API: list them with GET /conversationstore/conversations/active/{{id}} and send that list to POST /conversationstore/conversations/end. Leave out entries in state AWAITING_HUMAN to keep them waiting for approval.",
                { id: agentId },
              ),
              // It names the calls to make: it stays until it is closed.
              { duration: Infinity, closeButton: true },
            );
          }
          // Finished after the page moved to another agent: that one's dialog and
          // route are not this delete's to close.
          if (currentIdRef.current !== agentId) return;
          closeDeleteDialog(false);
          // Gone: unsaved edits are moot, and `isDirty` has not re-rendered yet.
          allowNextNavigation();
          navigate("/manage/agents");
        },
        onError: (err) => {
          // A refusal for the agent the page has since left must not land on the
          // agent now on screen (its "End conversations and delete" would act on it).
          if (currentIdRef.current !== agentId) return;
          // A 409 is the server saying something still uses the agent: keep the
          // dialog open and show what, instead of a bare toast.
          const open = openConversationsRefusal(err);
          if (open) {
            setDeleteOpenConversations(open);
            return;
          }
          setDeleteOpenConversations(null);
          const conflict = conflictDetails(err);
          if (conflict) setDeleteConflict(conflict);
          else toast.error(getErrorMessage(err));
        },
      }
    );
  }

  /** Generates a signing key; the backend saves it as a new version, which the page then follows. */
  async function handleGenerateSigningKey(algorithm: SignatureAlgorithm) {
    const agentId = id!;
    try {
      const result = await generateSigningKeyMutation.mutateAsync({ id: agentId, version: resolvedVersion, algorithm });
      const created = parseVersionFromLocation(result?.location);
      // The version belongs to the agent the key was made for: if the page has
      // moved to another agent meanwhile, following it would select a version
      // that agent may not have.
      if (created !== null && currentIdRef.current === agentId) setVersion(created);
      toast.success(
        t("agentDetail.signingKeyGenerated", "Signing key v{{version}} generated and saved as a new agent version.", {
          version: result?.version,
        }),
      );
    } catch (err) {
      toast.error(getErrorMessage(err));
    }
  }

  /** Revokes a signing key; the backend saves that as a new version, which the page then follows. */
  async function handleRevokeSigningKey(keyVersion: number) {
    const agentId = id!;
    try {
      const result = await revokeSigningKeyMutation.mutateAsync({ id: agentId, keyVersion, version: resolvedVersion });
      const created = parseVersionFromLocation(result?.location);
      // As for generation: only follow the new version on the agent it belongs to.
      if (created !== null && currentIdRef.current === agentId) setVersion(created);
      toast.success(t("agentDetail.signingKeyRevoked", "Signing key v{{version}} revoked.", { version: keyVersion }));
    } catch (err) {
      toast.error(getErrorMessage(err));
    }
  }

  /** Supersedes a signing key; the backend saves that as a new version, which the page then follows. */
  async function handleSupersedeSigningKey(keyVersion: number) {
    const agentId = id!;
    try {
      const result = await supersedeSigningKeyMutation.mutateAsync({ id: agentId, keyVersion, version: resolvedVersion });
      const created = parseVersionFromLocation(result?.location);
      // As for generation: only follow the new version on the agent it belongs to.
      if (created !== null && currentIdRef.current === agentId) setVersion(created);
      toast.success(t("agentDetail.signingKeySuperseded", "Signing key v{{version}} superseded.", { version: keyVersion }));
    } catch (err) {
      toast.error(getErrorMessage(err));
    }
  }

  /** Sets the minimum signature algorithm; the backend saves that as a new version, which the page then follows. */
  async function handleSetMinimumAlgorithm(algorithm: SignatureAlgorithm | "none") {
    const agentId = id!;
    try {
      const result = await setMinimumAlgorithmMutation.mutateAsync({ id: agentId, algorithm, version: resolvedVersion });
      const created = parseVersionFromLocation(result?.location);
      if (created !== null && currentIdRef.current === agentId) setVersion(created);
      toast.success(
        algorithm === "none"
          ? t("agentDetail.minimumAlgorithmRemoved", "Minimum signature algorithm removed.")
          : t("agentDetail.minimumAlgorithmSet", "Minimum signature algorithm set to {{algorithm}}.", { algorithm }),
      );
    } catch (err) {
      toast.error(getErrorMessage(err));
    }
  }

  async function handleDuplicate() {
    try {
      const result = await duplicateMutation.mutateAsync({
        id: id!,
        version: resolvedVersion,
        deepCopy: true,
      });
      toast.success(t("agentDetail.duplicateSuccess"));
      const { id: newId } = parseResourceUri(result.location);
      navigate(`/manage/agentview/${newId}`);
    } catch (err) {
      toast.error(getErrorMessage(err));
    }
  }

  function handleRemoveWorkflow(packageUri: string) {
    if (!editable?.workflows || configPending) return;
    editAgent({ ...editable, workflows: editable.workflows.filter((p) => p !== packageUri) });
  }

  function handleAddWorkflow(packageUri: string) {
    if (!editable || configPending) return;
    const current = editable.workflows ?? [];
    if (current.includes(packageUri)) return;
    editAgent({ ...editable, workflows: [...current, packageUri] });
    setShowAddWorkflow(false);
  }

  function handleUpdateWorkflowVersion(oldUri: string, newVersion: number) {
    if (!editable?.workflows || configPending) return;
    const updated = editable.workflows.map((u) =>
      u === oldUri ? u.replace(/([?&]version=)\d+/, `$1${newVersion}`) : u,
    );
    editAgent({ ...editable, workflows: updated });
  }

  const handleVersionChange = useCallback(
    (v: number) => {
      // Choosing the latest version means "follow the latest", not "pin this
      // number": pinned, the page stayed on it after the next inline save
      // created a newer one, and every section went on editing the old one.
      setVersion(v === versions?.[0]?.version ? undefined : v);
    },
    [versions],
  );

  // Not `isLoading`: while the version is not known the document query is
  // disabled, and a disabled query does not report itself as loading.
  if (!agent && !isError && !versionsError) {
    return (
      <div className="flex items-center justify-center py-20" data-testid="agent-detail-loading">
        <RefreshCw className="h-8 w-8 animate-spin text-primary" />
      </div>
    );
  }

  if (isForbidden(loadError) || isForbidden(versionsError)) {
    return (
      <div className="space-y-4">
        <BackLink />
        <RequestAccessPanel resourceId={id!} isAgent />
      </div>
    );
  }

  // Without the version list there is no version to show: the page says so
  // rather than guessing one.
  if (isError || versionsError || !agent) {
    return (
      <div className="space-y-4">
        <BackLink />
        <div
          className="flex flex-col items-center justify-center rounded-xl border border-destructive/30 bg-destructive/5 py-16"
          data-testid="agent-detail-error"
        >
          <AlertCircle className="h-12 w-12 text-destructive" />
          <p className="mt-4 text-lg font-medium text-destructive">{t("common.error")}</p>
          <button
            onClick={() => {
              if (versionsError) void refetchVersions();
              if (isError) void refetch();
            }}
            className="mt-4 rounded-lg bg-destructive/10 px-4 py-2 text-sm font-medium text-destructive hover:bg-destructive/20"
          >
            {t("common.retry")}
          </button>
        </div>
      </div>
    );
  }

  const latestVersion = versions?.[0]?.version ?? resolvedVersion;
  const isNotLatest = resolvedVersion < latestVersion;
  /** What the sections show and edit: the draft, or the stored document. */
  const doc = editable ?? agent;
  const modifiedSectionCount = [
    touched("workflows"),
    touched("listed"),
    touched("a2aEnabled", "description", "a2aSkills"),
    touched("security", "identity"),
    touched("capabilities"),
    touched("enableMemoryTools", "userMemoryConfig"),
    touched("memoryPolicy"),
    touched("sessionManagement"),
    touched("maxCostPerConversationUsd"),
    touched("turnDeadlineMs", "turnDeadlineReserveMs", "streamingClientDisconnect"),
    touched("maxContinuations", "continuationInput"),
    touched("conversationReview"),
    touched("ratingConfig"),
    touched("healthConfig"),
    touched("appearance", "conversationControls", "titleGeneration"),
    touched("hitlConfig"),
    touched("channels"),
  ].filter(Boolean).length;
  // Deploying acts on the SAVED version; with edits pending that is rarely
  // what was meant, so it waits until they are saved or discarded.
  const deployBlockedTitle = isDirty
    ? t("agentDetail.saveBeforeDeploy", "Save or discard your changes before deploying")
    : undefined;

  return (
    <div ref={pageRootRef} className="space-y-6">
      {/* Header */}
      <div className="flex flex-col gap-4 lg:flex-row lg:items-start lg:justify-between">
        <div className="min-w-0 flex-1 space-y-2">
          <BackLink />
          <div className="flex items-center gap-3">
            <Bot className="h-8 w-8 shrink-0 text-primary" />
            <div className="min-w-0">
              <EditableTitle
                name={versions?.find((v) => v.version === resolvedVersion)?.name}
                description={versions?.find((v) => v.version === resolvedVersion)?.description}
                fallback={t("agentDetail.title", "Agent Detail")}
                canEdit={access.canEdit}
                onSave={async ({ name, description }) => {
                  // The list reads the newest version's descriptor, the header
                  // the viewed one: keep both in step.
                  const latest = versions?.[0]?.version ?? resolvedVersion;
                  await renameMutation.mutateAsync({ id: id!, version: latest, name, description });
                  if (latest !== resolvedVersion) {
                    await renameMutation.mutateAsync({ id: id!, version: resolvedVersion, name, description });
                  }
                }}
                data-testid="agent-title"
              />
              <p className="font-mono text-sm text-muted-foreground" data-testid="agent-id">
                {id}
              </p>
            </div>
          </div>
          {/* Version row — which version, and which compatible line it is on */}
          {versions && versions.length > 0 && (
            <div className="flex flex-wrap items-center gap-2" data-testid="agent-version-row">
              <VersionSelect
                versions={versions}
                current={resolvedVersion}
                onChange={handleVersionChange}
                disabled={isDirty || isSaving}
              />
              <CompatibilityGenerationBadge generation={agent.compatibilityGeneration} />
            </div>
          )}
        </div>

        {/* Actions — edit state, then primary (deploy/chat), then secondary (tools) */}
        {/* Not squeezed to one button a line by a long description, and never
            more than half the row, so the buttons wrap within it. */}
        <div className="flex flex-col gap-2 items-end lg:max-w-[50%] lg:shrink-0">
          {/* Edits — same controls as the workflow and resource editors */}
          {!readOnly && (
            <div className="flex flex-wrap items-center justify-end gap-2" data-testid="agent-save-controls">
              {isDirty && (
                <button
                  type="button"
                  onClick={() => setShowReviewDialog(true)}
                  className="inline-flex items-center gap-1 rounded-full bg-warn-100 px-2 py-0.5 text-xs font-medium text-warn-800 hover:bg-warn-200 transition-colors dark:bg-warn-900/30 dark:text-warn-400 dark:hover:bg-warn-900/50"
                  title={t("agentDetail.reviewChanges", "Review changes")}
                  data-testid="dirty-indicator"
                >
                  <AlertCircle className="h-3 w-3" aria-hidden="true" />
                  {t("editor.dirty", "Unsaved changes")}
                </button>
              )}
              <button
                type="button"
                onClick={() => setShowDiscardDialog(true)}
                disabled={!isDirty || isSaving}
                className="inline-flex items-center gap-1.5 rounded-lg border border-input px-3 py-2 text-sm font-medium text-foreground shadow-sm transition-all hover:bg-secondary active:scale-[0.98] disabled:opacity-50"
                data-testid="discard-btn"
              >
                <Undo2 className="h-4 w-4" aria-hidden="true" />
                {t("editor.discard", "Discard")}
              </button>
              <button
                type="button"
                onClick={() => void saveDraft()}
                disabled={!isDirty || isSaving}
                className="inline-flex items-center gap-1.5 rounded-lg bg-primary px-3 py-2 text-sm font-medium text-primary-foreground shadow-sm transition-all hover:bg-primary/90 active:scale-[0.98] disabled:opacity-50"
                data-testid="save-btn"
              >
                <Save className="h-4 w-4" aria-hidden="true" />
                {isSaving ? t("editor.saving", "Saving...") : t("editor.save", "Save")}
              </button>
            </div>
          )}

          {/* Primary actions: status + deploy + chat */}
          <div className="flex flex-wrap items-center gap-2">
            {/* Status badge */}
            <div
              className={cn(
                "inline-flex items-center gap-1.5 rounded-full px-3 py-1.5 text-sm font-medium",
                config.bg,
                config.color
              )}
              data-testid="deployment-status"
            >
              <StatusIcon className="h-4 w-4" />
              {statusLabel}
            </div>

            {/* Deploy/Undeploy — EDIT, like saving; a viewer keeps the status pill */}
            {!readOnly && (
              <button
                onClick={isDeployed ? () => openUndeployDialog("production") : () => handleDeploy()}
                disabled={isBusy || isDirty}
                title={deployBlockedTitle}
                className={cn(
                  "rounded-lg px-4 py-2 text-sm font-medium transition-colors",
                  isDeployed
                    ? "bg-destructive/10 text-destructive hover:bg-destructive/20"
                    : "bg-primary text-primary-foreground hover:bg-primary/90",
                  (isBusy || isDirty) && "cursor-not-allowed opacity-50"
                )}
                data-testid="deploy-btn"
              >
                {isBusy
                  ? t("common.loading")
                  : isDeployed
                    ? liveEnvironments.length > 1
                      ? t("agents.undeployFromProduction", "Undeploy from production")
                      : t("agents.undeploy")
                    : t("agents.deploy")}
              </button>
            )}

            {/* Deploy & Chat */}
            {!isChatReachable && !isBusy && !readOnly && (
              <button
                onClick={async () => {
                  const drawerStore = useChatDrawerStore.getState();
                  const chatStore = useChatStore.getState();
                  // Named, not defaulted: this branch deploys to production, and
                  // the drawer's "New conversation" must start there too.
                  drawerStore.open(id!, agentDisplayName, "production");
                  drawerStore.setStep("deploying");
                  try {
                    const deployOptions = {
                      agentId: id!,
                      version: resolvedVersion,
                      agentName: agentDisplayName,
                      environment: "production",
                    };
                    const outcome = await deployWithGrants(deployOptions);
                    if (outcome.kind === "cancelled") {
                      drawerStore.setStep(
                        "error",
                        t("grantRequired.cancelled", "Not deployed — the vault key was not granted."),
                      );
                      return;
                    }
                    if (outcome.kind === "failed") {
                      // The reason, not a bare "Deploy failed" — and a toast
                      // with Fix when it is a grant refusal.
                      drawerStore.setStep("error", deployFailureMessage(outcome, t));
                      reportDeployOutcome(outcome, deployOptions, t);
                      return;
                    }
                    showDeployWarning(outcome);
                    // Invalidate immediately after deployment is confirmed so
                    // caches are fresh even if the conversation start fails.
                    queryClient.invalidateQueries({ queryKey: ["agents"] });
                    queryClient.invalidateQueries({ queryKey: chatKeys.deployedAgents });
                    drawerStore.setStep("starting");
                    chatStore.clearMessages();
                    chatStore.setSelectedAgent(id!, agentDisplayName);
                    // Same environment this branch just deployed to. It only
                    // runs when nothing is live, so the two cannot disagree —
                    // but naming it keeps them from drifting apart later.
                    await startConversationMutation.mutateAsync({ agentId: id!, environment: "production" });
                    drawerStore.setStep("ready");
                  } catch (err) {
                    drawerStore.setStep("error", getErrorMessage(err));
                  }
                }}
                disabled={startConversationMutation.isPending || isDirty}
                title={deployBlockedTitle}
                className="inline-flex items-center gap-1.5 rounded-lg bg-emerald-500/10 px-4 py-2 text-sm font-medium text-emerald-600 hover:bg-emerald-500/20 transition-colors dark:text-emerald-400 disabled:opacity-50 disabled:cursor-not-allowed"
                data-testid="deploy-chat-btn"
              >
                <Rocket className="h-4 w-4" aria-hidden="true" />
                {t("agents.deployAndChat", "Deploy & Chat")}
              </button>
            )}

            {/* Chat — split button: inline drawer + external chat UI */}
            <div className="inline-flex">
              <button
                onClick={async () => {
                  const drawerStore = useChatDrawerStore.getState();
                  const chatStore = useChatStore.getState();
                  // The environment the conversation is started in, so the
                  // drawer's "New conversation" lands there as well. Left to
                  // the default it restarted a test-only agent in production,
                  // where it is not deployed.
                  drawerStore.open(id!, agentDisplayName, chatEnvironment);
                  if (isChatReachable) {
                    drawerStore.setStep("starting");
                    chatStore.clearMessages();
                    chatStore.setSelectedAgent(id!, agentDisplayName);
                    try {
                      await startConversationMutation.mutateAsync({ agentId: id!, environment: chatEnvironment });
                      drawerStore.setStep("ready");
                    } catch (err) {
                      drawerStore.setStep("error", getErrorMessage(err));
                    }
                  }
                }}
                disabled={startConversationMutation.isPending}
                className={cn(
                  "inline-flex items-center gap-1.5 bg-emerald-500/10 px-4 py-2 text-sm font-medium text-emerald-600 hover:bg-emerald-500/20 transition-colors dark:text-emerald-400 disabled:opacity-50 disabled:cursor-not-allowed",
                  isChatReachable ? "rounded-s-lg" : "rounded-lg"
                )}
                data-testid="chat-btn"
                aria-label={t("agents.chat", "Chat")}
              >
                <MessageSquare className="h-4 w-4" aria-hidden="true" />
                {t("agents.chat", "Chat")}
              </button>
              {isChatReachable && (
                <a
                  href={`/chat/${chatEnvironment}/${id}`}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="inline-flex items-center rounded-e-lg border-s border-emerald-500/20 bg-emerald-500/10 px-2.5 py-2 text-emerald-600 hover:bg-emerald-500/20 transition-colors dark:text-emerald-400"
                  title={t("agents.openExternalChat", "Open in new tab")}
                  aria-label={t("agents.openExternalChat", "Open in new tab")}
                  data-testid="external-chat-btn"
                >
                  <ExternalLink className="h-3.5 w-3.5" aria-hidden="true" />
                </a>
              )}
            </div>
          </div>

          {/* Secondary actions: studio, duplicate, export, delete */}
          <div className="flex flex-wrap items-center gap-1.5">
            <Link
              to={`/manage/studio/${id}`}
              className="inline-flex items-center gap-1.5 rounded-lg bg-primary/10 px-3 py-1.5 text-xs font-medium text-primary hover:bg-primary/20 transition-colors"
              data-testid="open-studio-btn"
            >
              <Sparkles className="h-3.5 w-3.5" />
              {t("agentDetail.openStudio", "Open in Studio")}
            </Link>
            <button
              onClick={handleDuplicate}
              disabled={duplicateMutation.isPending}
              className="inline-flex items-center gap-1.5 rounded-lg border border-input px-3 py-1.5 text-xs font-medium text-foreground hover:bg-secondary transition-colors disabled:opacity-50"
              data-testid="duplicate-agent-btn"
            >
              <Copy className="h-3.5 w-3.5" />
              {duplicateMutation.isPending ? t("agentDetail.duplicating") : t("agentDetail.duplicate")}
            </button>
            <button
              onClick={() => setShowExportDialog(true)}
              className="inline-flex items-center gap-1.5 rounded-lg border border-input px-3 py-1.5 text-xs font-medium text-foreground hover:bg-secondary transition-colors"
              data-testid="export-agent-btn"
            >
              <Download className="h-3.5 w-3.5" />
              {t("agents.export", "Export")}
            </button>
            {access.canOwn && (
              <button
                onClick={() => setShowDeleteDialog(true)}
                className="inline-flex items-center gap-1.5 rounded-lg bg-destructive/10 px-3 py-1.5 text-xs font-medium text-destructive hover:bg-destructive/20 transition-colors"
                data-testid="delete-agent-btn"
                aria-label={t("agents.deleteAgent", "Delete agent")}
              >
                <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
              </button>
            )}
          </div>
        </div>
      </div>

      {/* Non-latest version warning */}
      {isNotLatest && (
        <div className="flex items-center gap-3 rounded-lg border border-warning/30 bg-warning/5 px-4 py-3" data-testid="non-latest-warning">
          <Info className="h-5 w-5 text-warning shrink-0" />
          <p className="flex-1 text-sm text-foreground">
            {t("agentDetail.viewingOldVersion", "You are viewing version {{current}}. Latest is version {{latest}}.", { current: resolvedVersion, latest: latestVersion })}
          </p>
          {/* Disabled like the version picker: switching remounts the sections and
              would drop pending edits, an unsavable HITL value outside the draft included. */}
          <Button
            variant="warning"
            size="sm"
            onClick={() => handleVersionChange(latestVersion)}
            disabled={isDirty || isSaving}
            className="shrink-0"
            data-testid="switch-to-latest"
          >
            {t("agentDetail.switchToLatest", "Switch to latest")}
          </Button>
        </div>
      )}

      {/* A deployment in ERROR says why — the detailed status carries the
          backend's reason for a caller who may edit the agent. A grant refusal
          gets the Fix that reopens the grant dialog. */}
      {deploymentFailure && (
        <div
          className="flex flex-wrap items-start gap-3 rounded-md border border-destructive/40 bg-destructive/10 p-3 text-sm text-destructive"
          role="alert"
          data-testid="deployment-failure"
        >
          <span className="flex-1">
            <strong className="font-medium">{t("agentDetail.deployFailedTitle", "Deployment failed.")}</strong>{" "}
            {deploymentFailure.message}
          </span>
          {isGrantFailure(deploymentFailure) && access.canEdit && (
            <Button
              size="sm"
              variant="outline"
              onClick={handleFixDeployment}
              disabled={isBusy}
              data-testid="deployment-failure-fix"
            >
              {t("grantRequired.fix", "Fix")}
            </Button>
          )}
        </div>
      )}

      {/* Feedback over the last 30 days, when the agent asks for ratings or has some */}
      <AgentFeedbackStrip agentId={id!} ratingsEnabled={agent.ratingConfig?.enabled === true} />

      {/* Environment Status Badges */}
      {envStatuses && envStatuses.length > 0 && (
        <EnvironmentBadges
          agentId={id!}
          version={resolvedVersion}
          statuses={envStatuses}
          onDeploy={(env) => handleDeploy(env)}
          onUndeploy={(env) => openUndeployDialog(env)}
          isBusy={isBusy}
          blockedTitle={deployBlockedTitle}
          readOnly={readOnly}
        />
      )}

      {/* ══════ Config sections — ordered by importance ══════ */}

      {/* Workflows — promoted to top */}
      <section className="rounded-xl border bg-card shadow-sm">
        <div className="flex items-center justify-between border-b border-border p-5">
          <div className="flex items-center gap-2">
            <Workflow className="h-5 w-5 text-primary" />
            <h2 className="text-lg font-semibold text-foreground">
              {t("agentDetail.packages", "Workflows")}
            </h2>
            <span className="rounded-full bg-primary/10 px-2 py-0.5 text-xs font-medium text-primary">
              {doc.workflows?.length ?? 0}
            </span>
            {touched("workflows") && <ModifiedPill />}
          </div>
          {!readOnly && (
            <button
              onClick={() => setShowAddWorkflow(!showAddWorkflow)}
              className="inline-flex items-center gap-1.5 rounded-lg bg-primary/10 px-3 py-1.5 text-sm font-medium text-primary hover:bg-primary/20 transition-colors"
              data-testid="add-workflow-btn"
            >
              <Plus className="h-4 w-4" />
              {t("agentDetail.addWorkflow", "Add Workflow")}
            </button>
          )}
        </div>

        {/* Workflow list — clickable cards */}
        <div className="divide-y divide-border">
          {(!doc.workflows || doc.workflows.length === 0) && (
            <div className="flex flex-col items-center justify-center py-12 text-muted-foreground">
              <Workflow className="h-10 w-10 opacity-50" />
              <p className="mt-3 text-sm">{t("agentDetail.noWorkflows", "No workflows added yet")}</p>
            </div>
          )}

          {doc.workflows?.map((wfUri) => {
            const { id: wfId, version: wfVersion } = parseResourceUri(wfUri);
            const latestVer = latestVersions?.[wfId];
            const isStale = latestVer !== undefined && latestVer > wfVersion;
            // The version THIS agent references, not whatever is newest: opened at
            // the latest, a save could not change an agent pinned to an older one.
            const workflowLink = `/manage/workflowview/${wfId}?version=${wfVersion}&agentId=${id}&agentVer=${resolvedVersion}`;
            const workflowName = workflowNames.get(wfId);
            return (
              <div
                key={wfUri}
                className={cn(
                  "group flex items-center gap-3 px-5 py-4 transition-colors",
                  isStale
                    ? "bg-warn-50/50 dark:bg-warn-900/10 hover:bg-warn-50 dark:hover:bg-warn-900/20"
                    : "hover:bg-secondary/50"
                )}
              >
                <div className="flex h-9 w-9 items-center justify-center rounded-lg bg-primary/10 shrink-0">
                  <Workflow className="h-4 w-4 text-primary" />
                </div>
                <Link
                  to={workflowLink}
                  className="flex-1 min-w-0"
                >
                  <p className="text-sm font-semibold text-foreground group-hover:text-primary transition-colors truncate">
                    {workflowName ?? wfId}
                  </p>
                  {workflowName && (
                    <p className="font-mono text-[10px] text-muted-foreground truncate">{wfId}</p>
                  )}
                  <div className="flex items-center gap-2 mt-0.5">
                    <span className="inline-flex items-center rounded-md bg-muted px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground">
                      v{wfVersion}
                    </span>
                    {isStale && (
                      <span className="text-[10px] text-warn-600 dark:text-warn-400 font-medium">
                        {t("agentDetail.outdated", "outdated")}
                      </span>
                    )}
                  </div>
                </Link>
                <div className="flex items-center gap-1.5 shrink-0">
                  {isStale && !readOnly && (
                    <button
                      onClick={(e) => { e.preventDefault(); handleUpdateWorkflowVersion(wfUri, latestVer!); }}
                      disabled={isSaving}
                      className="inline-flex items-center gap-1 rounded-md bg-warn-100 px-2 py-1 text-[10px] font-semibold text-warn-800 hover:bg-warn-200 dark:bg-warn-900/30 dark:text-warn-400 dark:hover:bg-warn-900/50 transition-colors disabled:opacity-50"
                      title={t("agentDetail.updateToLatest", "Update to latest version")}
                      data-testid={`update-workflow-${wfId}`}
                    >
                      <ArrowUpCircle className="h-3 w-3" />
                      v{latestVer}
                    </button>
                  )}
                  <Link
                    to={workflowLink}
                    className="inline-flex items-center gap-1 rounded-md bg-primary/10 px-2.5 py-1 text-xs font-medium text-primary hover:bg-primary/20 transition-colors"
                  >
                    {t("agentDetail.openWorkflow", "Open")}
                    <ExternalLink className="h-3 w-3" />
                  </Link>
                  {!readOnly && (
                    <button
                      onClick={() => handleRemoveWorkflow(wfUri)}
                      disabled={isSaving}
                      className="rounded-md p-1.5 text-muted-foreground hover:bg-destructive/10 hover:text-destructive transition-colors disabled:opacity-50"
                      title={t("agentDetail.removeWorkflow", "Remove workflow from agent")}
                      aria-label={t("agentDetail.removeWorkflow", "Remove workflow from agent")}
                      data-testid={`remove-workflow-${wfId}`}
                    >
                      <Trash2 className="h-4 w-4" aria-hidden="true" />
                    </button>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      </section>

      {/* Add package panel */}
      {showAddWorkflow && (
        <AddWorkflowPanel
          currentWorkflows={doc.workflows ?? []}
          onAdd={handleAddWorkflow}
          onClose={() => setShowAddWorkflow(false)}
        />
      )}

      {conflicts.length > 0 && <MergeConflicts conflicts={conflicts} onResolve={resolveConflict} disabled={isSaving} />}

      {/* The editable sections. Disabled while the previous version's document
          is standing in for the one being loaded (see `configPending`); a
          viewer's are disabled section by section (see `sectionsDisabled`). */}
      <fieldset
        disabled={configPending || isSaving || keyChangePending}
        aria-busy={configPending || isSaving || keyChangePending}
        className="contents"
        data-testid="agent-config-sections"
      >
      {/* End-user catalog listing (opt-in, IRestCatalog) */}
      <CatalogListingToggle
        kind="agent"
        listed={doc.listed}
        onChange={(listed) => editAgent({ ...doc, listed })}
        disabled={sectionsDisabled}
      />

      {/* A2A Protocol (collapsible, hidden by default) */}
      <A2ASection
        agent={doc}
        agentId={id!}
        agentName={versions?.find((v) => v.version === resolvedVersion)?.name}
        version={resolvedVersion}
        onChange={editAgent}
        disabled={sectionsDisabled}
        modified={touched("a2aEnabled", "description", "a2aSkills")}
      />

      {/* Security & Identity */}
      {/* Keyed by agent: a revoke dialog left open must not carry over to another agent. */}
      <SecurityIdentitySection
        key={`security-${id}`}
        agent={doc}
        onChange={editAgent}
        disabled={sectionsDisabled}
        modified={touched("security", "identity")}
        signingKeyAction={
          mayGenerateSigningKey
            ? {
                onGenerate: (algorithm) => void handleGenerateSigningKey(algorithm),
                onRevoke: (keyVersion) => void handleRevokeSigningKey(keyVersion),
                onSupersede: (keyVersion) => void handleSupersedeSigningKey(keyVersion),
                onSetMinimumAlgorithm: (algorithm) => void handleSetMinimumAlgorithm(algorithm),
                pending: keyChangePending,
                // The key lands as a new version of the CURRENT one: unsaved edits
                // would then conflict with it, and an older version is refused.
                disabledReason: isDirty
                  ? t("agentDetail.generateSigningKeySaveFirst", "Save or discard your changes first: the key is saved as a new agent version.")
                  : isNotLatest
                    ? t("agentDetail.generateSigningKeyLatestOnly", "Open the latest version to generate a key.")
                    : undefined,
              }
            : undefined
        }
      />

      {/* Capabilities */}
      <CapabilitiesSection agent={doc} onChange={editAgent} disabled={sectionsDisabled} modified={touched("capabilities")} />

      {/* User Memory */}
      <OwningAgentContext.Provider value={id}>
        <UserMemorySection key={`memory-${id}-${discardCount}`} agent={doc} onChange={editAgent} disabled={sectionsDisabled} modified={touched("enableMemoryTools", "userMemoryConfig")} onValidityChange={setMemoryInvalid} />
      </OwningAgentContext.Provider>

      {/* Memory Policy */}
      <MemoryPolicySection agent={doc} onChange={editAgent} disabled={sectionsDisabled} modified={touched("memoryPolicy")} />

      {/* Session Management */}
      <SessionManagementSection agent={doc} onChange={editAgent} disabled={sectionsDisabled} modified={touched("sessionManagement")} />

      {/* Usage, and opt-in review of conversations by the agent's maintainers */}
      <ConversationReviewSection
        agent={doc}
        agentId={id!}
        onChange={editAgent}
        disabled={sectionsDisabled}
        modified={touched("conversationReview")}
      />

      {/* Conversation ratings */}
      <RatingConfigSection
        agent={doc}
        onChange={editAgent}
        disabled={sectionsDisabled}
        modified={touched("ratingConfig")}
        onValidityChange={setRatingInvalid}
      />

      {/* How Agent Health judges the conversations */}
      <HealthConfigSection
        key={`outcomes-${id}-${discardCount}`}
        agent={doc}
        agentId={id!}
        onChange={editAgent}
        disabled={sectionsDisabled}
        modified={touched("healthConfig")}
        onValidityChange={setHealthInvalid}
        onPendingChange={setHealthPending}
      />

      {/* Appearance, chat controls and conversation titles */}
      <AgentPresentationSection
        agent={doc}
        onChange={editAgent}
        disabled={sectionsDisabled}
        modified={touched("appearance", "conversationControls", "titleGeneration")}
      />

      {/* Spend limits */}
      <LimitsSection key={`limits-${id}-${resolvedVersion}`} agent={doc} onChange={editAgent} disabled={sectionsDisabled} modified={touched("maxCostPerConversationUsd")} onValidityChange={setCeilingInvalid} />

      {/* Turn deadline and what a disconnect does */}
      <TurnBehaviourSection
        agent={doc}
        onChange={editAgent}
        disabled={sectionsDisabled}
        modified={touched("turnDeadlineMs", "turnDeadlineReserveMs", "streamingClientDisconnect")}
      />

      {/* Self-continuation */}
      <ContinuationSection
        key={`continuation-${id}-${resolvedVersion}`}
        agent={doc}
        onChange={editAgent}
        disabled={sectionsDisabled}
        modified={touched("maxContinuations", "continuationInput")}
        onValidityChange={setContinuationInvalid}
      />

      {/* Human-in-the-Loop */}
      <HitlConfigSection
        key={`hitl-${id}-${resolvedVersion}-${discardCount}-${resolveCount}`}
        agent={doc}
        onChange={editAgent}
        disabled={sectionsDisabled}
        modified={touched("hitlConfig")}
        onValidityChange={setHitlNotifyInvalid}
        onTimeoutValidityChange={setHitlTimeoutInvalid}
        onToolApprovalsValidityChange={setHitlToolApprovalsInvalid}
      />

      {/* What reviewers can change, spot checks and earned autonomy */}
      <HitlOversightSection
        key={`oversight-${id}-${discardCount}-${resolveCount}`}
        agent={doc}
        onChange={editAgent}
        disabled={sectionsDisabled}
        modified={touched("hitlConfig")}
        onValidityChange={setOversightInvalid}
      />

      {/* Channel Connectors */}
      <ChannelsSection agent={doc} onChange={editAgent} disabled={sectionsDisabled} modified={touched("channels")} />

      {/* Raw config (collapsible) */}
      <RawConfigSection agent={doc} />
      </fieldset>

      <ChangeHistoryPanel
        key={`history-${id}`}
        collection={{ store: "agentstore", plural: "agents" }}
        resourceId={id!}
        currentVersion={resolvedVersion}
        latestVersion={latestVersion}
        onOpenVersion={handleVersionChange}
        openDisabled={isDirty || isSaving}
      />

      <AgentHealthPanel key={`health-${id}`} agentId={id!} latestVersion={latestVersion} canEdit={access.canEdit} />

      {/* Golden conversations: runs the SAVED version, so it sits outside the
          draft fieldset — nothing here edits the agent document. */}
      <AgentTestsSection key={id} agentId={id!} agentVersion={resolvedVersion} />

      {/* Floating save bar — the header's controls scroll away on a page this
          long, and the edit is usually made far below them. */}
      {isDirty && (
        <div
          className="sticky bottom-4 z-20 flex flex-wrap items-center justify-between gap-3 rounded-xl border border-warn-500/30 bg-card/95 px-4 py-3 shadow-lg backdrop-blur"
          role="region"
          aria-label={t("editor.dirty", "Unsaved changes")}
          data-testid="unsaved-bar"
        >
          <p className="flex items-center gap-2 text-sm text-foreground">
            <span className="h-2 w-2 shrink-0 rounded-full bg-warn-500" aria-hidden="true" />
            {t("agentDetail.unsavedSections", "Sections with unsaved changes: {{count}}", {
              count: modifiedSectionCount,
            })}
          </p>
          <div className="flex flex-wrap items-center gap-2">
            <button
              type="button"
              onClick={() => setShowReviewDialog(true)}
              className="inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-sm font-medium text-muted-foreground hover:bg-secondary hover:text-foreground transition-colors"
              data-testid="review-changes-btn"
            >
              <GitCompareArrows className="h-4 w-4" aria-hidden="true" />
              {t("agentDetail.reviewChanges", "Review changes")}
            </button>
            <button
              type="button"
              onClick={() => setShowDiscardDialog(true)}
              disabled={isSaving}
              className="inline-flex items-center gap-1.5 rounded-lg border border-input px-3 py-1.5 text-sm font-medium text-foreground hover:bg-secondary transition-colors disabled:opacity-50"
              data-testid="unsaved-bar-discard"
            >
              <Undo2 className="h-4 w-4" aria-hidden="true" />
              {t("editor.discard", "Discard")}
            </button>
            <button
              type="button"
              onClick={() => void saveDraft()}
              disabled={isSaving}
              className="inline-flex items-center gap-1.5 rounded-lg bg-primary px-3 py-1.5 text-sm font-medium text-primary-foreground hover:bg-primary/90 transition-colors disabled:opacity-50"
              data-testid="unsaved-bar-save"
            >
              <Save className="h-4 w-4" aria-hidden="true" />
              {isSaving ? t("editor.saving", "Saving...") : t("editor.save", "Save")}
            </button>
          </div>
          {!readOnly && !showReviewDialog && (
            <ChangeNoteField note={changeNote} disabled={isSaving} className="basis-full" />
          )}
        </div>
      )}

      {/* Review changes — the draft against the saved version */}
      <AccessibleDialog
        open={showReviewDialog}
        onClose={() => setShowReviewDialog(false)}
        title={t("agentDetail.reviewChangesTitle", "Unsaved changes to version {{version}}", { version: resolvedVersion })}
        maxWidth="max-w-4xl"
        testId="review-changes-dialog"
      >
        <div className="space-y-4 p-5">
          {hitlNotifyInvalid && (
            <p className="rounded-md border border-warn-300 bg-warn-50 px-3 py-2 text-xs text-warn-800" data-testid="review-pending-hitl-note">
              {t(
                "agentDetail.reviewPendingHitl",
                "A Human-in-the-Loop value that cannot be saved is pending (see the highlighted field). It is not part of the document below.",
              )}
            </p>
          )}
          <ResourceDiffViewer
            targetContent={agentJson(agent)}
            sourceContent={agentJson(draft ?? agent)}
            labels={{
              target: t("agentDetail.savedVersion", "Saved v{{version}}", { version: resolvedVersion }),
              source: t("agentDetail.yourChanges", "Your changes"),
            }}
          />
          {!readOnly && <ChangeNoteField note={changeNote} disabled={isSaving} />}
          <div className="flex flex-wrap justify-end gap-2 border-t border-border pt-4">
            <button
              type="button"
              onClick={() => setShowReviewDialog(false)}
              className="rounded-lg px-4 py-2 text-sm font-medium text-muted-foreground hover:text-foreground transition-colors"
            >
              {t("editor.keepEditing", "Keep editing")}
            </button>
            <button
              type="button"
              onClick={() => setShowDiscardDialog(true)}
              disabled={isSaving}
              className="rounded-lg bg-destructive/10 px-4 py-2 text-sm font-medium text-destructive hover:bg-destructive/20 transition-colors disabled:opacity-50"
            >
              {t("editor.discardChanges", "Discard changes")}
            </button>
            <button
              type="button"
              onClick={async () => {
                if (await saveDraft()) setShowReviewDialog(false);
              }}
              disabled={isSaving || !isDirty}
              className="inline-flex items-center gap-1.5 rounded-lg bg-primary px-4 py-2 text-sm font-medium text-primary-foreground hover:bg-primary/90 transition-colors disabled:opacity-50"
              data-testid="review-save-btn"
            >
              <Save className="h-4 w-4" aria-hidden="true" />
              {isSaving ? t("editor.saving", "Saving...") : t("editor.save", "Save")}
            </button>
          </div>
        </div>
      </AccessibleDialog>

      {/* Discard confirmation */}
      <UnsavedChangesDialog
        open={showDiscardDialog}
        title={t("editor.discardTitle", "Discard Changes?")}
        message={t("agentDetail.discardMessage", "Every unsaved change on this page goes back to what version {{version}} holds.", {
          version: resolvedVersion,
        })}
        confirmLabel={t("editor.discard", "Discard")}
        cancelLabel={t("editor.keepEditing", "Keep editing")}
        onConfirm={confirmDiscard}
        onCancel={() => setShowDiscardDialog(false)}
      />

      {/* Undeploy confirmation dialog */}
      <AlertDialog
        open={undeployTarget !== null}
        onOpenChange={(open) => {
          if (!open) closeUndeployDialog();
        }}
        title={t("agents.confirmUndeploy", "Undeploy agent?")}
        description={t(
          "agents.confirmUndeployDescription",
          "Version {{version}} will be undeployed from {{environment}}.",
          {
            version: resolvedVersion,
            environment: undeployTarget
              ? t(envLabels[undeployTarget.environment] ?? undeployTarget.environment, undeployTarget.environment)
              : "",
          }
        )}
        confirmLabel={t("agents.undeploy")}
        cancelLabel={t("common.cancel")}
        onConfirm={confirmUndeploy}
        variant="destructive"
        isPending={undeployMutation.isPending}
      >
        <div className="space-y-3">
          <label className="flex cursor-pointer items-start gap-2 rounded-lg border border-border/60 bg-muted/30 p-3 text-sm">
            <input
              type="checkbox"
              className="mt-0.5 h-4 w-4 accent-destructive"
              checked={undeployEndConversations}
              onChange={(e) => setUndeployEndConversations(e.target.checked)}
              data-testid="undeploy-end-conversations-checkbox"
            />
            <span className="text-muted-foreground">
              <span className="block font-medium text-foreground">
                {t("agents.undeployEndConversationsLabel", "End all active conversations")}
              </span>
              <span className="mt-0.5 block text-xs text-destructive">
                {t(
                  "agents.undeployEndConversationsHint",
                  "Immediately terminates every in-progress conversation on this deployment. This cannot be undone."
                )}
              </span>
              <span className="mt-0.5 block text-xs" data-testid="undeploy-compatible-hint">
                {t(
                  "agents.undeployCompatibleHint",
                  "Conversations that a compatible deployed version can continue are not ended: they move to it on their next turn.",
                )}
              </span>
            </span>
          </label>
          <label className="flex cursor-pointer items-start gap-2 rounded-lg border border-border/60 bg-muted/30 p-3 text-sm">
            <input
              type="checkbox"
              className="mt-0.5 h-4 w-4 accent-destructive"
              checked={undeployPreviousVersions}
              onChange={(e) => setUndeployPreviousVersions(e.target.checked)}
              data-testid="undeploy-previous-versions-checkbox"
            />
            <span className="text-muted-foreground">
              <span className="block font-medium text-foreground">
                {t("agents.undeployPreviousVersionsLabel", "Undeploy this and all previous versions")}
              </span>
              <span className="mt-0.5 block text-xs">
                {t(
                  "agents.undeployPreviousVersionsHint",
                  "Also removes every earlier version of this agent from the environment."
                )}
              </span>
            </span>
          </label>
        </div>
      </AlertDialog>

      {/* Delete confirmation dialog */}
      <DeleteAgentDialog
        open={showDeleteDialog}
        onOpenChange={closeDeleteDialog}
        agentName={agentDisplayName}
        conflict={deleteConflict}
        openConversations={deleteOpenConversations}
        isPending={deleteMutation.isPending}
        onConfirm={() => handleDelete()}
        onConfirmEndingConversations={() => handleDelete(true)}
        onReload={() => {
          // A refused delete is usually a stale version: read the current one
          // instead of sending the same request again.
          closeDeleteDialog(false);
          // An open draft was built on the version on screen. Carry its edits
          // onto the newer one (as after a save conflict) — kept as it is, the
          // next Save would write the old version's other blocks over the newer
          // version's changes.
          if (agent && isDirty) setRebaseFrom(agent);
          setVersion(undefined);
          void refetchVersions();
        }}
      />

      {/* Export dialog */}
      <ExportAgentDialog
        open={showExportDialog}
        onClose={() => setShowExportDialog(false)}
        agentId={id!}
        agentVersion={resolvedVersion}
      />
    </div>
  );
}

/* ─── Sub-components ─── */

/** Settings both this editor and somebody else changed: one choice each, before saving. */
function MergeConflicts({
  conflicts,
  onResolve,
  disabled,
}: {
  conflicts: HitlConflict[];
  onResolve: (conflict: HitlConflict, useSaved: boolean) => void;
  disabled: boolean;
}) {
  const { t } = useTranslation();
  const show = (value: unknown) =>
    value === undefined || value === null ? t("agentDetail.mergeConflict.notSet", "Not set") : JSON.stringify(value, null, 2);
  const button =
    "rounded-lg border border-input bg-background px-3 py-1.5 text-xs font-medium text-foreground hover:bg-secondary disabled:opacity-50";
  return (
    <div role="alert" className="space-y-3 rounded-xl border border-warn-500/40 bg-card p-4" data-testid="merge-conflicts">
      <p className="text-sm font-semibold text-foreground">{t("agentDetail.mergeConflict.title", "Choose which values to keep")}</p>
      <p className="text-xs text-muted-foreground">
        {t(
          "agentDetail.mergeConflict.hint",
          "Someone else changed the same Human-in-the-Loop settings while you were editing. The form shows your values; choose for each before saving.",
        )}
      </p>
      {conflicts.map((conflict) => (
        <div key={conflict.field} className="space-y-2 border-t border-border pt-3" data-testid={`merge-conflict-${conflict.field}`}>
          <code dir="ltr" className="text-xs font-semibold text-foreground">
            hitlConfig.{conflict.field}
          </code>
          <div className="grid gap-2 sm:grid-cols-2">
            {[
              [t("agentDetail.mergeConflict.yours", "Yours"), conflict.mine],
              [t("agentDetail.mergeConflict.theirs", "Saved version"), conflict.theirs],
            ].map(([label, value], i) => (
              <div key={i} className="min-w-0">
                <p className="text-[10px] text-muted-foreground">{label as string}</p>
                <pre dir="ltr" className="max-h-40 overflow-auto whitespace-pre-wrap break-all rounded-md bg-muted p-2 text-[11px]">
                  {show(value)}
                </pre>
              </div>
            ))}
          </div>
          <div className="flex flex-wrap gap-2">
            <button type="button" className={button} disabled={disabled} onClick={() => onResolve(conflict, false)} data-testid={`merge-keep-mine-${conflict.field}`}>
              {t("agentDetail.mergeConflict.keepMine", "Keep mine")}
            </button>
            <button type="button" className={button} disabled={disabled} onClick={() => onResolve(conflict, true)} data-testid={`merge-use-saved-${conflict.field}`}>
              {t("agentDetail.mergeConflict.useTheirs", "Use the saved one")}
            </button>
          </div>
        </div>
      ))}
    </div>
  );
}

/** The "Modified" marker the config sections show — see `EditorSection`. */
function ModifiedPill() {
  const { t } = useTranslation();
  return (
    <span
      className="inline-flex items-center gap-1 rounded-full bg-warn-100 px-2 py-0.5 text-[10px] font-medium text-warn-800 dark:bg-warn-900/30 dark:text-warn-400"
      data-testid="section-modified"
    >
      <span className="h-1.5 w-1.5 rounded-full bg-warn-500" aria-hidden="true" />
      {t("editor.modified", "Modified")}
    </span>
  );
}

function BackLink() {
  const { t } = useTranslation();
  return (
    <Link
      to="/manage/agents"
      className="inline-flex items-center gap-1 text-sm text-muted-foreground hover:text-foreground transition-colors"
    >
      <ArrowLeft className="h-4 w-4 rtl:rotate-180" />
      {t("agentDetail.backToAgents", "Back to Agents")}
    </Link>
  );
}

/* ─── Version selector ─── */
function VersionSelect({
  versions,
  current,
  onChange,
  disabled = false,
}: {
  versions: { version: number; lastModifiedOn: number }[];
  current: number;
  onChange: (v: number) => void;
  /** While there are unsaved edits — switching would silently drop them. */
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  if (versions.length <= 1) {
    return (
      <span
        className="inline-flex items-center gap-1.5 rounded-md bg-muted px-2.5 py-1 text-xs font-medium text-muted-foreground"
        data-testid="version-badge"
      >
        v{current}
      </span>
    );
  }

  return (
    <select
      value={current}
      onChange={(e) => onChange(Number(e.target.value))}
      disabled={disabled}
      aria-label={t("editor.versionPicker", "Select version")}
      className="rounded-md border border-input bg-background px-2.5 py-1 text-xs font-medium text-foreground shadow-sm transition-colors hover:bg-secondary focus:outline-none focus:ring-2 focus:ring-ring focus:ring-offset-1 disabled:cursor-not-allowed disabled:opacity-50"
      data-testid="version-picker"
    >
      {versions.map((v) => (
        <option key={v.version} value={v.version}>
          v{v.version}
          {v.lastModifiedOn
            ? ` — ${formatRelativeTime(v.lastModifiedOn)}`
            : ""}
        </option>
      ))}
    </select>
  );
}

// formatRelativeTime imported from @/lib/utils

/* ─── Environment Status Badges ─── */
function EnvironmentBadges({
  agentId,
  version,
  statuses,
  onDeploy,
  onUndeploy,
  isBusy,
  blockedTitle,
  readOnly = false,
}: {
  agentId: string;
  version: number;
  statuses: EnvironmentStatus[];
  onDeploy: (env: string) => void;
  onUndeploy: (env: string) => void;
  isBusy: boolean;
  /** Set while deploying is held back (unsaved edits); the reason, as a tooltip. */
  blockedTitle?: string;
  /** The caller may not deploy (below EDIT): statuses only, no deploy/undeploy buttons. */
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const envStatusLabels: Record<string, string> = {
    READY: t("status.deployed", "Deployed"),
    IN_PROGRESS: t("status.deploying", "Deploying..."),
    ERROR: t("status.error", "Error"),
    NOT_FOUND: t("status.notDeployed", "Not deployed"),
  };

  return (
    <section className="overflow-hidden rounded-xl border bg-card shadow-sm" data-testid="env-badges">
      <div className="flex items-center gap-2 border-b border-border px-5 py-3">
        <Server className="h-5 w-5 text-primary" />
        <h2 className="text-sm font-semibold text-foreground">
          {t("agentDetail.environments", "Environments")}
        </h2>
      </div>
      <div className="grid grid-cols-1 gap-0 divide-y divide-border sm:grid-cols-2 sm:divide-x sm:divide-y-0">
        {statuses.map((entry) => {
          const { environment, status, deployedVersion } = entry;
          const conf = statusIcons[status];
          const Icon = conf.icon;
          // The button acts on the version this page shows. An environment
          // live at an OLDER version is shown as deployed (with its version),
          // but its action is Deploy: undeploying the page's version would hit
          // a version that is not running — the backend still answers 202 and
          // disables every schedule of the agent, while the old version keeps
          // serving.
          const isUp = isLiveAtRequestedVersion(entry);
          return (
            <div key={environment} className="flex items-center justify-between gap-3 px-5 py-3">
              <div className="flex items-center gap-2">
                <div className={cn("rounded-full p-1.5", conf.bg)}>
                  <Icon className={cn("h-3.5 w-3.5", conf.color)} />
                </div>
                <div>
                  <p className="text-sm font-medium text-foreground">
                    {t(envLabels[environment] ?? environment)}
                  </p>
                  <p className={cn("text-xs", conf.color)}>
                    {envStatusLabels[status] ?? status}
                    {deployedVersion !== undefined && (
                      <span
                        className="ms-1 tabular-nums opacity-75"
                        data-testid={`env-badge-version-${environment}`}
                        title={t("agents.liveInVersion", "Live in {{environment}} at version {{version}}", {
                          environment: t(envLabels[environment] ?? environment),
                          version: deployedVersion,
                        })}
                      >
                        v{deployedVersion}
                      </span>
                    )}
                  </p>
                </div>
              </div>
              {!readOnly && (
                <button
                  onClick={() => (isUp ? onUndeploy(environment) : onDeploy(environment))}
                  disabled={isBusy || !!blockedTitle}
                  title={blockedTitle}
                  data-testid={`env-toggle-${environment}`}
                  className={cn(
                    "rounded-md px-2.5 py-1 text-xs font-medium transition-colors",
                    isUp
                      ? "bg-destructive/10 text-destructive hover:bg-destructive/20"
                      : "bg-primary/10 text-primary hover:bg-primary/20",
                    (isBusy || blockedTitle) && "cursor-not-allowed opacity-50"
                  )}
                >
                  {isUp ? t("agents.undeploy") : t("agents.deploy")}
                </button>
              )}
            </div>
          );
        })}
      </div>
      {/* What deploying this version does to conversations on the agent's
          other deployed versions. Each panel hides itself when there are none. */}
      <div className="divide-y divide-border border-t border-border empty:hidden">
        {statuses.map(({ environment }) => (
          <DeploymentImpactPanel
            key={environment}
            agentId={agentId}
            version={version}
            environment={environment}
            environmentLabel={t(envLabels[environment] ?? environment)}
          />
        ))}
      </div>
    </section>
  );
}

/* ─── Add Workflow Panel ─── */
function AddWorkflowPanel({
  currentWorkflows,
  onAdd,
  onClose,
}: {
  currentWorkflows: string[];
  onAdd: (uri: string) => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const [filter, setFilter] = useState("");
  const { data: packages, isLoading } = useWorkflowDescriptors(100, 0, filter);

  const available = (packages ?? []).filter(
    (wf) => !currentWorkflows.includes(wf.resource)
  );

  return (
    <section className="rounded-xl border bg-card shadow-sm">
      <div className="flex items-center justify-between border-b border-border p-5">
        <h3 className="text-lg font-semibold text-foreground">
          {t("agentDetail.selectWorkflow", "Select Workflow to Add")}
        </h3>
        <button
          onClick={onClose}
          className="text-sm text-muted-foreground hover:text-foreground"
        >
          {t("common.cancel")}
        </button>
      </div>
      <div className="p-5">
        <input
          type="text"
          value={filter}
          onChange={(e) => setFilter(e.target.value)}
          placeholder={t("common.search")}
          className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring"
        />
      </div>
      <div className="max-h-64 divide-y divide-border overflow-y-auto">
        {isLoading && (
          <div className="flex items-center justify-center py-8">
            <RefreshCw className="h-5 w-5 animate-spin text-primary" />
          </div>
        )}
        {!isLoading && available.length === 0 && (
          <p className="py-8 text-center text-sm text-muted-foreground">
            {t("common.noResults")}
          </p>
        )}
        {available.map((wf) => (
          <button
            key={wf.resource}
            onClick={() => onAdd(wf.resource)}
            className="flex w-full items-center justify-between px-5 py-3 text-start hover:bg-secondary/50 transition-colors"
          >
            <div>
              <p className="text-sm font-medium text-foreground">
                {wf.name || parseResourceUri(wf.resource).id}
              </p>
              <p className="text-xs text-muted-foreground line-clamp-1">
                {wf.description || t("agents.noDescription", "No description")}
              </p>
            </div>
            <Plus className="h-4 w-4 text-primary" />
          </button>
        ))}
      </div>
    </section>
  );
}

/* ─── JSON syntax highlighting helper ─── */
function syntaxHighlightJson(json: string): React.ReactNode {
  // Tokenize JSON string into colored spans
  const regex = /("(?:[^"\\]|\\.)*")\s*:|"(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|\btrue\b|\bfalse\b|\bnull\b/g;
  const parts: React.ReactNode[] = [];
  let lastIndex = 0;
  let match: RegExpExecArray | null;
  let matchIndex = 0;

  while ((match = regex.exec(json)) !== null) {
    // Push text before match
    if (match.index > lastIndex) {
      parts.push(json.slice(lastIndex, match.index));
    }

    const text = match[0];
    matchIndex++;

    if (text.endsWith(":")) {
      // JSON key
      const key = text.slice(0, -1);
      parts.push(
        <span key={`k${matchIndex}`} className="text-primary">{key}</span>,
        ":"
      );
    } else if (text.startsWith('"')) {
      // String value
      parts.push(
        <span key={`s${matchIndex}`} className="text-emerald-600 dark:text-emerald-400">{text}</span>
      );
    } else if (text === "true" || text === "false") {
      parts.push(
        <span key={`b${matchIndex}`} className="text-purple-600 dark:text-purple-400">{text}</span>
      );
    } else if (text === "null") {
      parts.push(
        <span key={`n${matchIndex}`} className="text-muted-foreground italic">{text}</span>
      );
    } else {
      // Number
      parts.push(
        <span key={`d${matchIndex}`} className="text-sky-600 dark:text-sky-400">{text}</span>
      );
    }

    lastIndex = match.index + text.length;
  }

  // Push remaining text
  if (lastIndex < json.length) {
    parts.push(json.slice(lastIndex));
  }

  return parts;
}

/* ─── Raw Config Section ─── */
function RawConfigSection({ agent }: { agent: Agent }) {
  const { t } = useTranslation();
  const [expanded, setExpanded] = useState(false);

  return (
    <section className="rounded-xl border bg-card shadow-sm">
      <button
        onClick={() => setExpanded(!expanded)}
        className="flex w-full items-center justify-between p-5 text-start"
        aria-expanded={expanded}
        aria-controls="raw-config-content"
      >
        <div className="flex items-center gap-2">
          <Settings className="h-5 w-5 text-muted-foreground" aria-hidden="true" />
          <h2 className="text-lg font-semibold text-foreground">
            {t("agentDetail.rawConfig", "Raw Configuration")}
          </h2>
        </div>
        {expanded ? (
          <ChevronDown className="h-4 w-4 text-muted-foreground" />
        ) : (
          <ChevronRight className="h-4 w-4 text-muted-foreground rtl:rotate-180" />
        )}
      </button>
      {expanded && (
        <div className="border-t border-border p-5" id="raw-config-content">
          <pre className="overflow-x-auto rounded-lg bg-secondary p-4 text-sm font-mono leading-relaxed">
            {syntaxHighlightJson(JSON.stringify(agent, null, 2))}
          </pre>
        </div>
      )}
    </section>
  );
}

/* ─── A2A Protocol Section ─── */
function A2ASection({
  agent,
  agentId,
  agentName,
  version,
  onChange,
  disabled,
  modified,
}: {
  /** The page's draft of the agent document. */
  agent: Agent;
  agentId: string;
  /** The agent's name from its descriptor — the document does not carry it. */
  agentName?: string;
  /** The agent version being edited. */
  version: number;
  /** Records an edit in the draft — nothing is saved until the page's Save. */
  onChange: AgentEdit;
  disabled: boolean;
  modified: boolean;
}) {
  const { t } = useTranslation();
  const [skillInput, setSkillInput] = useState("");
  const [showCard, setShowCard] = useState(false);
  const [copied, setCopied] = useState<string | null>(null);
  // The card's defaults name the deployment's product, as AgentCardService does.
  const { productName } = useBrand();

  const isEnabled = agent.a2aEnabled ?? false;

  function handleToggleA2A() {
    onChange({ ...agent, a2aEnabled: !isEnabled });
  }

  function handleAddSkill() {
    const trimmed = skillInput.trim();
    if (!trimmed) return;
    const current = agent.a2aSkills ?? [];
    if (current.includes(trimmed)) return;
    onChange({ ...agent, a2aSkills: [...current, trimmed] });
    setSkillInput("");
  }

  function handleRemoveSkill(idx: number) {
    const updated = (agent.a2aSkills ?? []).filter((_, i) => i !== idx);
    onChange({ ...agent, a2aSkills: updated });
  }

  function copyToClipboard(text: string, label: string) {
    // `navigator.clipboard` is absent outside a secure context (plain-http
    // deployments), and a denied write rejects — both used to fail silently.
    // Wrapped so the synchronous TypeError lands in the same catch.
    Promise.resolve()
      .then(() => navigator.clipboard.writeText(text))
      .then(() => {
        setCopied(label);
        setTimeout(() => setCopied(null), 2000);
      })
      .catch(() => {
        toast.error(t("common.copyFailed", "Failed to copy to clipboard"));
      });
  }

  const baseUrl = window.location.origin;
  const cardUrl = `${baseUrl}/a2a/agents/${agentId}/agent.json`;
  const rpcUrl = `${baseUrl}/a2a/agents/${agentId}`;

  // Build a preview of the Agent Card (mirrors AgentCardService.java)
  const agentCard = {
    name: agentName || `${productName} Agent ${agentId}`,
    description: agent.description || `${productName} conversational AI agent`,
    url: rpcUrl,
    provider: productName,
    // The agent version being edited — the card the server serves carries the
    // platform's own version, which this page does not know.
    version: String(version),
    capabilities: { streaming: false, pushNotifications: false, stateTransitionHistory: true },
    skills: (agent.a2aSkills && agent.a2aSkills.length > 0)
      ? agent.a2aSkills.map((s) => ({
          id: s.toLowerCase().replace(/ /g, "-"),
          name: s,
          description: `Skill: ${s}`,
        }))
      : [{ id: "chat", name: "Conversational AI", description: `General conversational AI agent powered by ${productName}` }],
  };

  const [isOpen, setIsOpen] = useState(false);
  const panelId = useId();
  const descriptionId = useId();
  const skillsId = useId();
  const skillInputId = useId();

  return (
    <section className="rounded-xl border bg-card shadow-sm" data-testid="a2a-section">
      <h2 className="text-lg font-semibold text-foreground">
        <button
          type="button"
          onClick={() => setIsOpen(!isOpen)}
          aria-expanded={isOpen}
          aria-controls={panelId}
          className={cn(
            "flex w-full items-center gap-2 p-5 text-start",
            isOpen && "border-b border-border"
          )}
        >
          {isOpen ? (
            <ChevronDown className="h-4 w-4 text-muted-foreground" aria-hidden="true" />
          ) : (
            <ChevronRight className="h-4 w-4 text-muted-foreground rtl:rotate-180" aria-hidden="true" />
          )}
          <Handshake className="h-5 w-5 text-primary" aria-hidden="true" />
          {t("agentDetail.a2aSection", "Agent-to-Agent (A2A)")}
          {modified && <ModifiedPill />}
          {isEnabled && (
            <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/10 px-2 py-0.5 text-xs font-medium text-emerald-600 dark:text-emerald-400">
              <Link2 className="h-3 w-3" aria-hidden="true" />
              {t("agentDetail.a2aEnabled", "Enabled")}
            </span>
          )}
        </button>
      </h2>

      {isOpen && <div id={panelId} className="p-5">
        {!isEnabled ? (
          /* ── Disabled state: CTA ── */
          <div className="flex flex-col items-center justify-center py-8 text-center">
            <Handshake className="h-10 w-10 text-muted-foreground/50" />
            <p className="mt-3 text-sm text-muted-foreground max-w-md">
              {t(
                "agentDetail.a2aEnabledDesc",
                "Make this agent discoverable by other agents via the A2A protocol. Other {{productName}} instances can find and call this agent as a tool."
              )}
            </p>
            <button
              onClick={handleToggleA2A}
              disabled={disabled}
              className="mt-4 inline-flex items-center gap-2 rounded-lg bg-primary px-4 py-2 text-sm font-medium text-primary-foreground shadow-sm transition-all hover:bg-primary/90 hover:shadow-md disabled:opacity-50"
              data-testid="enable-a2a-btn"
            >
              <Link2 className="h-4 w-4" />
              {t("agentDetail.a2aEnable", "Enable A2A")}
            </button>
          </div>
        ) : (
          /* ── Enabled state: full editor ── */
          <div className="space-y-5">
            {/* Description */}
            <div>
              <label htmlFor={descriptionId} className="mb-1.5 block text-sm font-medium text-foreground">
                {t("agentDetail.a2aDescription", "Agent Description")}
              </label>
              <input
                id={descriptionId}
                type="text"
                value={agent.description ?? ""}
                onChange={(e) => onChange({ ...agent, description: e.target.value })}
                disabled={disabled}
                placeholder={t("agentDetail.a2aDescPlaceholder", "What does this agent do?")}
                className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
                data-testid="a2a-description"
              />
              <p className="mt-1 text-xs text-muted-foreground">
                {t("agentDetail.a2aDescHint", "Shown in the Agent Card — helps other agents understand what this agent does")}
              </p>
            </div>

            {/* Skills */}
            <div>
              <label htmlFor={skillInputId} id={skillsId} className="mb-1.5 block text-sm font-medium text-foreground">
                {t("agentDetail.a2aSkills", "A2A Skills")}
              </label>
              <div className="flex flex-wrap gap-1.5 mb-2">
                {(agent.a2aSkills ?? []).map((skill, i) => (
                  <span
                    key={i}
                    className="inline-flex items-center gap-1 rounded-md bg-primary/10 px-2 py-0.5 text-xs font-medium text-primary"
                  >
                    {skill}
                    <button
                      type="button"
                      onClick={() => handleRemoveSkill(i)}
                      disabled={disabled}
                      className="rounded p-0.5 hover:bg-primary/20 transition-colors disabled:opacity-50"
                      aria-label={t("common.removeItem", { item: skill, defaultValue: "Remove {{item}}" })}
                    >
                      <X className="h-3 w-3" />
                    </button>
                  </span>
                ))}
                {(agent.a2aSkills ?? []).length === 0 && (
                  <span className="text-xs text-muted-foreground italic">
                    {t("agentDetail.a2aNoSkills", "No skills — a default 'chat' skill will be used")}
                  </span>
                )}
              </div>
              <div className="flex gap-1.5">
                <input
                  id={skillInputId}
                  type="text"
                  value={skillInput}
                  onChange={(e) => setSkillInput(e.target.value)}
                  disabled={disabled}
                  onKeyDown={(e) => {
                    if (isImeComposing(e)) return;
                    if (e.key === "Enter") {
                      e.preventDefault();
                      handleAddSkill();
                    }
                  }}
                  placeholder={t("agentDetail.a2aSkillPlaceholder", "e.g. translation, code-review")}
                  className="h-8 flex-1 rounded-md border border-input bg-background px-2 text-xs text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                  data-testid="a2a-skill-input"
                />
                <button
                  type="button"
                  onClick={handleAddSkill}
                  disabled={disabled}
                  className="inline-flex h-8 items-center gap-1 rounded-md border border-input px-2 text-xs font-medium text-foreground transition-colors hover:bg-secondary disabled:opacity-50"
                  aria-label={t("agentDetail.a2aAddSkill", "Add skill")}
                  data-testid="a2a-add-skill"
                >
                  <Plus className="h-3 w-3" aria-hidden="true" />
                </button>
              </div>
            </div>

            {/* Endpoints */}
            <div>
              <p id={`${panelId}-endpoints`} className="mb-1.5 block text-sm font-medium text-foreground">
                {t("agentDetail.a2aEndpoints", "Endpoints")}
              </p>
              <div className="space-y-1.5" role="group" aria-labelledby={`${panelId}-endpoints`}>
                {[
                  { method: "GET", url: cardUrl, label: "card" },
                  { method: "POST", url: rpcUrl, label: "rpc" },
                ].map(({ method, url, label }) => (
                  <div key={label} className="flex items-center gap-2 rounded-lg bg-secondary/50 px-3 py-2">
                    <span className={cn(
                      "rounded px-1.5 py-0.5 text-[10px] font-bold uppercase tracking-wider",
                      method === "GET" ? "bg-sky-500/10 text-sky-600 dark:text-sky-400" : "bg-emerald-500/10 text-emerald-600 dark:text-emerald-400"
                    )}>
                      {method}
                    </span>
                    <code className="flex-1 truncate font-mono text-xs text-foreground" dir="ltr">
                      {url}
                    </code>
                    <button
                      type="button"
                      onClick={() => copyToClipboard(url, label)}
                      className="rounded p-1 text-muted-foreground hover:text-foreground transition-colors"
                      aria-label={t("agentDetail.copyUrl", "Copy URL")}
                      data-testid={`copy-url-${label}`}
                    >
                      {copied === label ? (
                        <span className="text-[10px] font-medium text-emerald-500">✓</span>
                      ) : (
                        <Copy className="h-3.5 w-3.5" />
                      )}
                    </button>
                  </div>
                ))}
              </div>
            </div>

            {/* Agent Card Preview (collapsible) */}
            <div>
              <button
                type="button"
                onClick={() => setShowCard(!showCard)}
                aria-expanded={showCard}
                className="flex items-center gap-1 text-xs font-medium text-muted-foreground hover:text-foreground transition-colors"
                data-testid="a2a-card-toggle"
              >
                {showCard ? <ChevronDown className="h-3 w-3" /> : <ChevronRight className="h-3 w-3 rtl:rotate-180" />}
                {t("agentDetail.agentCardPreview", "Agent Card Preview")}
              </button>
              {showCard && (
                <pre className="mt-2 max-h-48 overflow-auto rounded-lg bg-secondary p-3 text-xs text-foreground font-mono">
                  {JSON.stringify(agentCard, null, 2)}
                </pre>
              )}
            </div>
          </div>
        )}
      </div>}
    </section>
  );
}
