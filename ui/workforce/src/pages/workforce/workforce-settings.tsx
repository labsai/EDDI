import { AppLink } from "@eddi/app-kit/components/shared/app-link";
import { CatalogListingToggle } from "@eddi/app-kit/components/shared/catalog-listing-toggle";
import { useState, useEffect, useCallback, useMemo } from "react";
import { useParams, useSearchParams, useNavigate } from "react-router-dom";
import { useTranslation } from "react-i18next";
import {
  ArrowLeft,
  Plus,
  X,
  Settings,
  Trash2,
  Bookmark,
  Shield,
  Zap,
  ListTodo,
  ChevronRight,
  Clock,
  Info,
  AlertTriangle,
  MessagesSquare,
} from "lucide-react";
import { toast } from "sonner";
import { describeGroupDeleteError } from "@eddi/app-kit/lib/group-delete-errors";
import { offerEndMemberConversations } from "@eddi/app-kit/hooks/use-end-member-conversations";
import { cn } from "@eddi/app-kit/lib/utils";
import {
  useGroup,
  useUpdateGroup,
  useDeleteGroup,
  useDeleteGroupWithMembers,
  useAvailableStyles,
  useGroupVersionLookup,
} from "@eddi/app-kit/hooks/use-groups";
import { allowNextNavigation, useUnsavedChangesGuard } from "@eddi/app-kit/hooks/use-unsaved-changes-guard";
import { styleDisplay } from "@eddi/conversation/team";
import {
  MAX_DISCUSSION_ROUNDS,
  MAX_GROUP_MEMBERS,
  DEFAULT_MAX_DELEGATION_DEPTH,
  DEFAULT_DELEGATION_TIMEOUT_SECONDS,
  MAX_REWORKS,
  normalizeLifecyclePolicy,
  type DiscussionStyle,
  type GroupMember,
  type ProtocolConfig,
  type TaskDefinition,
  type DynamicAgentConfig,
  type GroupTaskConfig,
  type LifecyclePolicy,
  type CostPolicy,
  type MemberFailurePolicy,
  type MemberUnavailablePolicy,
  type AgentGroupConfiguration,
} from "@eddi/app-kit/lib/api/groups";
import type { GroupHitlConfig, HitlTimeoutPolicy, HitlGranularity, HitlRejectionPolicy } from "@eddi/app-kit/lib/api/hitl";
import {
  DEFAULT_GROUP_TASK_CONFIG,
  effectiveDelegationTimeout,
  isValidCostCeiling,
  moderatorlessPhaseNames,
  uncoveredRolePhases,
  normalizeGroupTaskConfig,
} from "@eddi/app-kit/lib/group-config";
import { DEFAULT_AGENT_TIMEOUT_SECONDS } from "@eddi/app-kit/lib/group-templates";
import { AdvisorAvatar } from "@eddi/app-kit/components/workforce/advisor-avatar";
import { AgentPicker } from "@eddi/app-kit/components/shared/agent-picker";
import { GroupTargetPicker } from "@eddi/app-kit/components/groups/group-target-picker";
import { withGroupTargets } from "@eddi/app-kit/lib/group-targets";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { PermanentDeleteOption } from "@eddi/app-kit/components/shared/permanent-delete-option";
import { Button } from "@eddi/ui";
import { Badge } from "@eddi/ui";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { useTemplates } from "@/hooks/use-templates";

// ─── Section Header ──────────────────────────────────────────────

function SectionHeader({
  icon,
  title,
  description,
  id,
  expanded,
}: {
  icon: React.ReactNode;
  title: string;
  description: string;
  id?: string;
  expanded?: boolean;
}) {
  return (
    <div className="mb-5">
      <div className="flex items-center gap-2.5 mb-1">
        <div className="flex h-8 w-8 items-center justify-center rounded-lg bg-primary/10 text-primary">
          {icon}
        </div>
        <h2 id={id} className="text-base font-semibold text-foreground flex-1">{title}</h2>
        {expanded !== undefined && (
          <ChevronRight
            className={cn(
              "h-4 w-4 text-muted-foreground transition-transform duration-200",
              expanded ? "rotate-90" : "rtl:rotate-180"
            )}
          />
        )}
      </div>
      <p className="text-sm text-muted-foreground ps-[42px]">{description}</p>
    </div>
  );
}

// ─── Default Config Values (module-level for stable references) ──

const DEFAULT_PROTOCOL: ProtocolConfig = {
  agentTimeoutSeconds: DEFAULT_AGENT_TIMEOUT_SECONDS, onAgentFailure: "SKIP", maxRetries: 2,
  onMemberUnavailable: "SKIP", maxTurns: 0,
  maxCostPerDiscussion: null, onCostExceeded: "SYNTHESIZE_NOW",
};
const DEFAULT_HITL: GroupHitlConfig = {
  approvalTimeout: null, timeoutPolicy: "WAIT_INDEFINITELY",
  granularity: "PHASE", onTaskRejection: "FAIL",
};
const DEFAULT_DYNAMIC: DynamicAgentConfig = {
  enabled: false, allowCreation: false, allowRecruitment: false,
  allowDelegation: true, maxCreatedAgentsPerDiscussion: 5,
  maxRecruitedAgentsPerDiscussion: 10, maxDelegationsPerTask: 3,
  maxDelegationDepth: DEFAULT_MAX_DELEGATION_DEPTH,
  delegationTimeoutSeconds: DEFAULT_DELEGATION_TIMEOUT_SECONDS,
  allowedDelegationTargets: [],
  allowedProviders: [], allowedModels: {}, inheritParentModel: true,
  lifecyclePolicy: "EPHEMERAL",
};

/**
 * "a, b ,, c" → ["a", "b", "c"]. Empty entries are dropped rather than stored:
 * a blank agent id in `allowedDelegationTargets` would match nothing and read as
 * a real restriction.
 */
function parseDelegationTargets(raw: string): string[] {
  return raw
    .split(",")
    .map((s) => s.trim())
    .filter(Boolean);
}

// ─── Form Field ──────────────────────────────────────────────────

function FormField({
  label,
  htmlFor,
  children,
}: {
  label: string;
  htmlFor: string;
  children: React.ReactNode;
}) {
  return (
    <div className="space-y-1.5">
      <label
        htmlFor={htmlFor}
        className="block text-sm font-medium text-foreground"
      >
        {label}
      </label>
      {children}
    </div>
  );
}

// ─── Add Member Form ─────────────────────────────────────────────

function AddMemberForm({
  onAdd,
  onCancel,
}: {
  onAdd: (member: GroupMember) => void;
  onCancel: () => void;
}) {
  const { t } = useTranslation();
  const [agentId, setAgentId] = useState("");
  const [displayName, setDisplayName] = useState("");
  const [role, setRole] = useState("");

  const handleSubmit = useCallback(() => {
    if (!agentId.trim()) return;
    onAdd({
      agentId: agentId.trim(),
      displayName: displayName.trim() || agentId.trim(),
      role: role.trim() || null,
      speakingOrder: null,
      memberType: "AGENT",
    });
    setAgentId("");
    setDisplayName("");
    setRole("");
  }, [agentId, displayName, role, onAdd]);

  return (
    <form
      onSubmit={(e) => {
        e.preventDefault();
        handleSubmit();
      }}
      className="rounded-xl border border-primary/20 bg-primary/5 p-4 space-y-3 animate-in fade-in-0 slide-in-from-top-2 duration-200"
      data-testid="settings-add-member-form"
    >
      <p className="text-sm font-medium text-foreground">
        {t("Workforce.settings.addMemberTitle", "Add member")}
      </p>

      <div className="space-y-1.5">
        <label htmlFor="add-member-agent" className="block text-xs font-medium text-muted-foreground">
          {t("Workforce.settings.selectAgent", "Agent")}
        </label>
        <AgentPicker
          value={agentId}
          onChange={setAgentId}
          placeholder={t(
            "Workforce.settings.pickAgent",
            "Search or select an agent…"
          )}
        />
      </div>

      <div className="grid grid-cols-2 gap-3">
        <div className="space-y-1.5">
          <label htmlFor="add-member-name" className="block text-xs font-medium text-muted-foreground">
            {t("Workforce.settings.displayName", "Display Name")}
          </label>
          <input
            id="add-member-name"
            type="text"
            value={displayName}
            onChange={(e) => setDisplayName(e.target.value)}
            placeholder={t("Workforce.settings.displayNameHint", "e.g. Analyst")}
            className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
          />
        </div>
        <div className="space-y-1.5">
          <label htmlFor="add-member-role" className="block text-xs font-medium text-muted-foreground">
            {t("Workforce.settings.role", "Role")}
          </label>
          <input
            id="add-member-role"
            type="text"
            value={role}
            onChange={(e) => setRole(e.target.value)}
            placeholder={t("Workforce.settings.roleHint", "e.g. Reviewer")}
            className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
          />
        </div>
      </div>

      <div className="flex justify-end gap-2 pt-1">
        <Button variant="ghost" size="sm" type="button" onClick={onCancel}>
          {t("common.cancel", "Cancel")}
        </Button>
        <Button
          variant="primary"
          size="sm"
          type="submit"
          disabled={!agentId.trim()}
        >
          <Plus className="h-3.5 w-3.5" />
          {t("Workforce.settings.addMember", "Add Member")}
        </Button>
      </div>
    </form>
  );
}

// ─── Main Component ──────────────────────────────────────────────

function WorkforceSettings() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { boardId } = useParams<{ boardId: string }>();
  const [searchParams, setSearchParams] = useSearchParams();
  // This page edits and deletes, so it must read the group's CURRENT version
  // when the URL names none: defaulting to 1 loaded a stale document whose save
  // and delete both 409 on any group past its first version.
  const {
    version: resolvedVersion,
    lookupFailed: versionLookupFailed,
    retry: retryVersionLookup,
  } = useGroupVersionLookup(boardId, searchParams.get("version"));
  const version = resolvedVersion ?? 1;

  // ─── Data hooks ──────────────────────────────────────────────────
  const { data: config, isLoading: isConfigLoading, isError } = useGroup(
    resolvedVersion !== undefined ? (boardId ?? "") : "",
    resolvedVersion,
  );
  const isLoading = isConfigLoading || (resolvedVersion === undefined && !versionLookupFailed);
  const { mutateAsync: updateGroupAsync, isPending: isUpdatePending } = useUpdateGroup();
  const deleteMutation = useDeleteGroup();
  const deleteWithMembersMutation = useDeleteGroupWithMembers();
  const { saveTemplate } = useTemplates();

  // ─── Form state ──────────────────────────────────────────────────
  const [name, setName] = useState("");
  const [description, setDescription] = useState("");
  const [style, setStyle] = useState<DiscussionStyle>("ROUND_TABLE");
  const [maxRounds, setMaxRounds] = useState(3);
  const [moderatorAgentId, setModeratorAgentId] = useState<string | null>(null);
  const [members, setMembers] = useState<GroupMember[]>([]);

  // ─── Advanced config state ──────────────────────────────────────
  const [protocol, setProtocol] = useState<ProtocolConfig>(DEFAULT_PROTOCOL);
  const [hitlConfig, setHitlConfig] = useState<GroupHitlConfig>(DEFAULT_HITL);
  const [dynamicAgents, setDynamicAgents] = useState<DynamicAgentConfig>(DEFAULT_DYNAMIC);
  const [tasks, setTasks] = useState<TaskDefinition[]>([]);
  const [recordDissents, setRecordDissents] = useState(false);
  const [listed, setListed] = useState(false);
  /** Reworks per task after a failed VERIFY (E2); 0 = a failed verification is final. */
  const [maxReworks, setMaxReworks] = useState(0);
  const [taskListConfig, setTaskListConfig] = useState<GroupTaskConfig>(DEFAULT_GROUP_TASK_CONFIG);
  /** Raw text of the delegation allow-list; see the field for why it is separate. */
  const [delegationTargetsDraft, setDelegationTargetsDraft] = useState("");

  // ─── UI state ────────────────────────────────────────────────────
  const [showDeleteDialog, setShowDeleteDialog] = useState(false);
  const [deleteMode, setDeleteMode] = useState<"group" | "all">("group");
  /** Hard delete — an explicit opt-in in the dialog, reset every time it opens. */
  const [deletePermanently, setDeletePermanently] = useState(false);
  const [showAddMember, setShowAddMember] = useState(false);
  const [expandedSections, setExpandedSections] = useState<Record<string, boolean>>({});
  const toggleSection = useCallback((key: string) => setExpandedSections((p) => ({ ...p, [key]: !p[key] })), []);

  // ─── Initialize form from config ────────────────────────────────
  // Every field is set, defaults included, so re-initialising from a later
  // version cannot leave a value behind from the earlier one.
  const initFrom = useCallback((cfg: AgentGroupConfiguration) => {
    setName(cfg.name ?? "");
    setDescription(cfg.description ?? "");
    setStyle(cfg.style ?? "ROUND_TABLE");
    setMaxRounds(cfg.maxRounds ?? 3);
    setModeratorAgentId(cfg.moderatorAgentId ?? null);
    setMembers(cfg.members ?? []);
    setProtocol(cfg.protocol ? { ...DEFAULT_PROTOCOL, ...cfg.protocol } : DEFAULT_PROTOCOL);
    setHitlConfig(cfg.hitlConfig ? { ...DEFAULT_HITL, ...cfg.hitlConfig } : DEFAULT_HITL);
    setDelegationTargetsDraft((cfg.dynamicAgents?.allowedDelegationTargets ?? []).join(", "));
    setDynamicAgents(
      cfg.dynamicAgents
        ? {
            ...DEFAULT_DYNAMIC,
            ...cfg.dynamicAgents,
            // `getGroup` already canonicalises this, but the settings page is also
            // reachable with a config from a cache written before that existed.
            lifecyclePolicy: normalizeLifecyclePolicy(cfg.dynamicAgents.lifecyclePolicy),
          }
        : DEFAULT_DYNAMIC,
    );
    setTasks(cfg.tasks ?? []);
    setRecordDissents(!!cfg.recordDissents);
    setListed(cfg.listed === true);
    setMaxReworks(cfg.maxReworks ?? 0);
    setTaskListConfig(
      cfg.taskListConfig ? normalizeGroupTaskConfig(cfg.taskListConfig) : DEFAULT_GROUP_TASK_CONFIG,
    );
  }, []);

  // ─── Dirty tracking ─────────────────────────────────────────────
  /** Whether the form holds anything `cfg` does not. */
  const formDiffersFrom = useCallback((cfg: AgentGroupConfiguration) => {
    if (name !== (cfg.name ?? "")) return true;
    if (description !== (cfg.description ?? "")) return true;
    if (style !== (cfg.style ?? "ROUND_TABLE")) return true;
    if (maxRounds !== (cfg.maxRounds ?? 3)) return true;
    if (moderatorAgentId !== (cfg.moderatorAgentId ?? null)) return true;
    if (JSON.stringify(members) !== JSON.stringify(cfg.members ?? [])) return true;
    // Compare against the SAME defaults-merged shape the form was initialised
    // with. Comparing raw `cfg.protocol` marks the page dirty forever the
    // moment a default key (a cost ceiling the stored config never carried) is
    // merged in on load.
    if (JSON.stringify(protocol) !== JSON.stringify({ ...DEFAULT_PROTOCOL, ...(cfg.protocol ?? {}) })) return true;
    // Only counts when there is a hitlConfig to persist to. This page cannot
    // create one (approval points, which are what actually gate a pause, are set
    // in the Manager), so tracking edits that can never be saved left the page
    // permanently dirty after a successful save.
    if (cfg.hitlConfig && JSON.stringify(hitlConfig) !== JSON.stringify({ ...DEFAULT_HITL, ...cfg.hitlConfig })) return true;
    if (
      JSON.stringify(dynamicAgents) !==
      JSON.stringify({
        ...DEFAULT_DYNAMIC,
        ...(cfg.dynamicAgents ?? {}),
        ...(cfg.dynamicAgents
          ? { lifecyclePolicy: normalizeLifecyclePolicy(cfg.dynamicAgents.lifecyclePolicy) }
          : {}),
      })
    ) return true;
    if (JSON.stringify(tasks) !== JSON.stringify(cfg.tasks ?? [])) return true;
    if (recordDissents !== !!cfg.recordDissents) return true;
    if (listed !== (cfg.listed === true)) return true;
    if (maxReworks !== (cfg.maxReworks ?? 0)) return true;
    if (
      JSON.stringify(taskListConfig) !==
      JSON.stringify(
        cfg.taskListConfig
          ? normalizeGroupTaskConfig(cfg.taskListConfig)
          : DEFAULT_GROUP_TASK_CONFIG,
      )
    ) return true;
    return false;
  }, [name, description, style, maxRounds, moderatorAgentId, members, protocol, hitlConfig, dynamicAgents, tasks, recordDissents, listed, maxReworks, taskListConfig]);

  const isDirty = useMemo(() => (config ? formDiffersFrom(config) : false), [config, formDiffersFrom]);

  /**
   * The config the form was last loaded from or saved as.
   *
   * After a save the page moves onto the version the save created. It used to
   * stay on the version it was opened with: that document never changed, so the
   * form stayed dirty forever, and a second save or a delete 409'd. When the
   * config under the page changes — the refetched copy of the version just
   * saved, or another version — the form adopts it, but only while it still
   * holds exactly the baseline: an edit in progress is never overwritten.
   */
  const [baseline, setBaseline] = useState<{
    version: number;
    config: AgentGroupConfiguration;
    /** Set by a save until the URL names the version it created. */
    awaitingUrl?: boolean;
  } | null>(null);
  useEffect(() => {
    if (!config) return;
    // Right after a save the router has not applied the new version yet (it
    // does so in a render of its own), so the config here is still the
    // superseded one — adopting it would flash the pre-save form. Wait for the
    // URL, once; afterwards any version change is followed as usual, including
    // a move back to an older version.
    if (baseline?.awaitingUrl) {
      if (version === baseline.version) setBaseline({ ...baseline, awaitingUrl: false });
      return;
    }
    if (baseline === null || (config !== baseline.config && !formDiffersFrom(baseline.config))) {
      initFrom(config);
      setBaseline({ version, config });
    }
  }, [config, version, baseline, formDiffersFrom, initFrom]);

  // ─── Unsaved-changes guard ──────────────────────────────────────
  // The browser prompt on close/reload AND the in-app prompt for links, Back and
  // navigate() — the page used to register only the former, so a sidebar click
  // dropped the edits silently.
  useUnsavedChangesGuard(isDirty);

  // ─── Save handler ───────────────────────────────────────────────
  const handleSave = useCallback(async () => {
    if (!boardId || !config || resolvedVersion === undefined) return;
    if (!name.trim()) {
      toast.error(t("Workforce.settings.nameRequired", "Team name is required"));
      return;
    }
    // The backend silently coerces a non-positive ceiling to "unlimited" — the
    // exact opposite of what a 0 was meant to say. Refuse it here instead.
    if (!isValidCostCeiling(protocol.maxCostPerDiscussion)) {
      toast.error(
        t(
          "Workforce.settings.costCeilingInvalid",
          "A cost ceiling must be greater than 0. Clear the field for no limit.",
        ),
      );
      return;
    }
    const updatedConfig = {
      ...config,
      name,
      description,
      style,
      maxRounds,
      moderatorAgentId,
      members,
      protocol,
      // Only persist hitlConfig if the group already had one. What actually makes
      // a discussion pause is `phase.requiresApproval` (see lib/hitl-config.ts),
      // and this page does not touch `phases` at all — so writing a hitlConfig
      // here invented an approval policy that gates nothing, and the Manager's
      // group editor then reads that block as "HITL enabled" for a group where no
      // phase is gated. Approval points are chosen in the Manager.
      ...(config.hitlConfig ? { hitlConfig } : {}),
      dynamicAgents,
      tasks: style === "TASK_FORCE" ? tasks : config.tasks,
      recordDissents,
      // Written only once on, or when it was set before, so a team that never
      // touched it stays free of the field (absent reads as unlisted).
      ...(listed || config.listed !== undefined ? { listed } : {}),
      // 0 is the default: keep a group that never set it free of the field.
      ...(maxReworks > 0 || config.maxReworks ? { maxReworks } : {}),
      // Absent means the addGroupTask/listGroupTasks tools are never assembled.
      // Writing a disabled block instead would be equivalent for the engine but
      // is noise in the stored document, so only persist it once it is on — or
      // once the group already carried one, so turning it back off is savable.
      taskListConfig:
        taskListConfig.allowAgentTaskCreation || config.taskListConfig ? taskListConfig : undefined,
    };
    try {
      const saved = await updateGroupAsync(
        { id: boardId, version, config: updatedConfig },
      );
      if (saved.version !== null) {
        // The new version is seeded with this very document by `useUpdateGroup`,
        // so once the URL names it the form matches its baseline exactly.
        const newVersion = saved.version;
        setBaseline({ version: newVersion, config: updatedConfig, awaitingUrl: true });
        setSearchParams(
          (prev) => {
            const params = new URLSearchParams(prev);
            params.set("version", String(newVersion));
            return params;
          },
          { replace: true },
        );
      }
      toast.success(
        t("Workforce.settings.saveSuccess", "Team settings saved")
      );
    } catch {
      toast.error(
        t("Workforce.settings.saveError", "Failed to save settings")
      );
    }
  }, [
    boardId,
    config,
    name,
    description,
    style,
    maxRounds,
    moderatorAgentId,
    members,
    protocol,
    hitlConfig,
    dynamicAgents,
    tasks,
    recordDissents,
    listed,
    maxReworks,
    taskListConfig,
    version,
    resolvedVersion,
    updateGroupAsync,
    setSearchParams,
    t,
  ]);

  // ─── Delete handler ─────────────────────────────────────────────
  const handleDelete = useCallback(() => {
    if (!boardId || !config || resolvedVersion === undefined) return;

    if (deleteMode === "all") {
      const onDeleted = () => {
        toast.success(
          t(
            "Workforce.settings.deleteAllSuccess",
            "Team and all its agents deleted"
          )
        );
        // The group is gone: its edits are moot, and `isDirty` has not
        // re-rendered yet, so the navigation guard would still block this.
        allowNextNavigation();
        navigate("/workforce");
      };
      deleteWithMembersMutation.mutate(
        { groupId: boardId, version, config, permanent: deletePermanently },
        {
          onSuccess: onDeleted,
          onError: (err) => {
            // Members refused for active conversations: ask before ending them.
            if (offerEndMemberConversations(err, { groupId: boardId, version, config, onDeleted })) {
              setShowDeleteDialog(false);
              return;
            }
            toast.error(
              t("Workforce.settings.deleteError", "Failed to delete team"),
              { description: describeGroupDeleteError(err, t) }
            );
          },
        }
      );
    } else {
      deleteMutation.mutate(
        { id: boardId, version, permanent: deletePermanently },
        {
          onSuccess: () => {
            toast.success(
              t("Workforce.settings.deleteSuccess", "Team deleted")
            );
            // The group is gone: its edits are moot, and `isDirty` has not
            // re-rendered yet, so the navigation guard would still block this.
            allowNextNavigation();
            navigate("/workforce");
          },
          onError: () => {
            toast.error(
              t("Workforce.settings.deleteError", "Failed to delete team")
            );
          },
        }
      );
    }
  }, [
    boardId,
    config,
    deleteMode,
    deletePermanently,
    version,
    resolvedVersion,
    deleteMutation,
    deleteWithMembersMutation,
    navigate,
    t,
  ]);

  // Recomputed from the LIVE form state rather than the saved config, so the
  // warning appears the moment the moderator is cleared, not after a save.
  const moderatorlessPhases = useMemo(
    () => moderatorlessPhaseNames({ moderatorAgentId, phases: config?.phases ?? null, style, maxRounds }),
    [moderatorAgentId, config?.phases, style, maxRounds],
  );

  // Same live-form recomputation as above: phases restricted to a ROLE no
  // member carries would run with zero speakers, silently.
  const roleGaps = useMemo(
    () => uncoveredRolePhases({ members, phases: config?.phases ?? null, style, maxRounds }),
    [members, config?.phases, style, maxRounds],
  );

  // Styles the backend supports. Unlike the creation paths, this edits an
  // EXISTING group: its saved style stays in the list even when unsupported,
  // because dropping it would silently rewrite the select to another value and
  // save that on the next submit.
  const availableStyles = useAvailableStyles();
  const styleOptions = useMemo(
    () => (availableStyles.includes(style) ? availableStyles : [...availableStyles, style]),
    [availableStyles, style],
  );

  /** Whether the stored config pins its own phases — see the note by the style field. */
  const hasExplicitPhases = (config?.phases?.length ?? 0) > 0;

  /**
   * A cost ceiling of 0 or less is refused rather than saved, because the
   * backend would coerce it to "unlimited" — the opposite of what it reads as.
   */
  const costCeilingInvalid = !isValidCostCeiling(protocol.maxCostPerDiscussion);

  // ─── Member helpers ─────────────────────────────────────────────
  const updateMember = useCallback(
    (index: number, patch: Partial<GroupMember>) => {
      setMembers((prev) =>
        prev.map((m, i) => (i === index ? { ...m, ...patch } : m))
      );
    },
    []
  );

  const removeMember = useCallback((index: number) => {
    setMembers((prev) => prev.filter((_, i) => i !== index));
  }, []);

  const addMember = useCallback(
    (member: GroupMember) => {
      if (members.some((m) => m.agentId === member.agentId)) {
        toast.warning(
          t("Workforce.settings.duplicateMember", "This agent is already a member")
        );
        return;
      }
      // Bean-validated server-side (`@Size(max = MAX_MEMBERS)`), so exceeding it
      // fails the whole save with a validation error rather than the one add.
      if (members.length >= MAX_GROUP_MEMBERS) {
        toast.error(
          t("Workforce.settings.memberLimit", "A team can hold at most {{max}} members", {
            max: MAX_GROUP_MEMBERS,
          })
        );
        return;
      }
      setMembers((prev) => [...prev, member]);
      setShowAddMember(false);
    },
    [members, t]
  );

  // ─── Loading state ──────────────────────────────────────────────
  if (isLoading || !boardId) {
    return (
      <div className="max-w-3xl ms-auto me-auto p-5 sm:p-8 space-y-6">
        <Skeleton className="h-6 w-32" />
        <Skeleton className="h-10 w-2/3" />
        <Skeleton className="h-4 w-1/2" />
        <div className="space-y-4 pt-4">
          <Skeleton className="h-10 w-full" />
          <Skeleton className="h-24 w-full" />
          <Skeleton className="h-10 w-full" />
          <Skeleton className="h-10 w-1/3" />
        </div>
      </div>
    );
  }

  // ─── Error state ───────────────────────────────────────────────
  if (versionLookupFailed || isError || (!isLoading && !config)) {
    return (
      <div className="flex-1 flex flex-col items-center justify-center gap-4 p-8">
        <p>{t("Workforce.settings.loadError", "Failed to load settings")}</p>
        <div className="flex gap-2">
          {versionLookupFailed && (
            <Button variant="outline" onClick={retryVersionLookup} data-testid="settings-retry-version">
              {t("common.retry", "Retry")}
            </Button>
          )}
          <Button onClick={() => navigate('/workforce')}>
            {t('Workforce.back', 'Back')}
          </Button>
        </div>
      </div>
    );
  }

  const isDeleting =
    deleteMutation.isPending || deleteWithMembersMutation.isPending;

  return (
    <div className="flex-1 overflow-auto max-w-3xl ms-auto me-auto p-5 sm:p-8 pb-24">
      {/* ── Back link ───────────────────────────────────────────── */}
      <AppLink
        to={`/workforce/${boardId}?version=${version}`}
        className="inline-flex items-center gap-1.5 text-sm text-muted-foreground hover:text-foreground transition-colors mb-6 group"
        data-testid="settings-back"
      >
        <ArrowLeft className="h-4 w-4 rtl:rotate-180" />
        {t("Workforce.settings.backToBoard", "Back to team")}
      </AppLink>

      {/* ── Page header ─────────────────────────────────────────── */}
      <div className="mb-8">
        <h1 className="text-2xl font-bold text-foreground tracking-tight">
          {name || t("Workforce.settings.untitled", "Untitled team")}
        </h1>
        <p className="text-sm text-muted-foreground mt-1">
          {t(
            "Workforce.settings.subtitle",
            "Configure your agent team and its members"
          )}
        </p>
      </div>

      {/* ═══════════════════════════════════════════════════════════
          SECTION 1: General Settings
          ═══════════════════════════════════════════════════════════ */}
      <section className="mb-10" aria-labelledby="section-general">
        <SectionHeader
          icon={<Settings className="h-4 w-4" />}
          title={t("Workforce.settings.general", "General Settings")}
          id="section-general"
          description={t(
            "Workforce.settings.generalDesc",
            "Basic configuration for your team"
          )}
        />

        <div className="space-y-5 rounded-xl border border-border bg-card p-5 shadow-sm">
          {/* Board Name */}
          <FormField
            label={t("Workforce.settings.boardName", "Team name")}
            htmlFor="settings-name"
          >
            <input
              id="settings-name"
              data-testid="settings-name"
              type="text"
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder={t(
                "Workforce.settings.boardNameHint",
                "Enter a team name…"
              )}
              className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
            />
          </FormField>

          {/* Description */}
          <FormField
            label={t("Workforce.settings.description", "Description")}
            htmlFor="settings-description"
          >
            <textarea
              id="settings-description"
              rows={3}
              value={description}
              onChange={(e) => setDescription(e.target.value)}
              placeholder={t(
                "Workforce.settings.descriptionHint",
                "What is this team for?"
              )}
              className="w-full rounded-lg border border-input bg-background ps-3 pe-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow resize-none"
            />
          </FormField>

          {/* Discussion Style */}
          <FormField
            label={t("Workforce.settings.discussionStyle", "Collaboration Framework")}
            htmlFor="settings-style"
          >
            <select
              id="settings-style"
              value={style}
              onChange={(e) => setStyle(e.target.value as DiscussionStyle)}
              className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow appearance-none cursor-pointer"
            >
              {styleOptions.map((s) => (
                <option key={s} value={s}>
                  {styleDisplay(s, t).icon} {styleDisplay(s, t).label}
                </option>
              ))}
            </select>
            <p className="text-xs text-muted-foreground mt-1">
              {styleDisplay(style, t).flow}
            </p>
          </FormField>

          {/* `resolvePhases` returns the stored phase list verbatim when it is
              non-empty and only expands the preset otherwise — so once phases
              have been materialized (which choosing approval points or per-phase
              behaviour in the Manager does), the framework and round controls
              above stop affecting the discussion entirely. Saying nothing meant
              a user could change the framework, save successfully, and watch the
              old flow run. */}
          {hasExplicitPhases && (
            <div
              className="flex items-start gap-2.5 rounded-lg border border-primary/20 bg-primary/5 px-3 py-2.5"
              data-testid="explicit-phases-note"
            >
              <Info className="mt-0.5 h-4 w-4 shrink-0 text-primary" />
              <p className="text-xs text-muted-foreground">
                {t(
                  "Workforce.settings.explicitPhasesNote",
                  "This team defines its phases explicitly ({{phases}}), so those run as written — the framework and round count above no longer change the flow.",
                  { phases: (config?.phases ?? []).map((p) => p.name).join(" → ") },
                )}{" "}
                <AppLink
                  to={`/manage/groups/${boardId}?version=${version}`}
                  className="font-medium text-primary underline-offset-2 hover:underline"
                >
                  {t("Workforce.settings.explicitPhasesEdit", "Edit phases")}
                </AppLink>
              </p>
            </div>
          )}

          {/* Max Rounds + Moderator row */}
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-5">
            <FormField
              label={t("Workforce.settings.maxRounds", "Max Rounds")}
              htmlFor="settings-max-rounds"
            >
              <input
                id="settings-max-rounds"
                type="number"
                min={1}
                // The backend's own ceiling. Clamping lower here would silently
                // rewrite a valid config authored elsewhere the first time
                // someone touched this field.
                max={MAX_DISCUSSION_ROUNDS}
                step={1}
                value={maxRounds}
                onChange={(e) => {
                  const val = Number(e.target.value);
                  if (isNaN(val)) return;
                  setMaxRounds(
                    Math.max(1, Math.min(MAX_DISCUSSION_ROUNDS, val))
                  );
                }}
                className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
              />
            </FormField>

            <FormField
              label={t("Workforce.settings.moderator", "Moderator")}
              htmlFor="settings-moderator"
            >
              <select
                id="settings-moderator"
                value={moderatorAgentId ?? ""}
                onChange={(e) =>
                  setModeratorAgentId(e.target.value || null)
                }
                className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow appearance-none cursor-pointer"
              >
                <option value="">
                  {t("Workforce.settings.noModerator", "None")}
                </option>
                {members.map((m) => (
                  <option key={m.agentId} value={m.agentId}>
                    {m.displayName || m.agentId}
                  </option>
                ))}
              </select>
            </FormField>
          </div>

          {/* Every preset ends in a phase restricted to the moderator. Without
              one the engine stands in the first member by speaking order and
              says so at runtime — a substitution the author never asked for, and
              one the backend only ever wrote to its own log. */}
          {moderatorlessPhases.length > 0 && (
            <div
              className="flex items-start gap-2.5 rounded-lg border border-warn-500/30 bg-warn-500/5 px-3 py-2.5"
              data-testid="moderatorless-phase-warning"
            >
              <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warn-500" />
              <p className="text-xs text-muted-foreground">
                {t(
                  "Workforce.settings.moderatorlessWarning",
                  "Restricted to a moderator this team does not have: {{phases}}. The first member by speaking order will stand in.",
                  { phases: moderatorlessPhases.join(", ") },
                )}
              </p>
            </div>
          )}

          {/* A phase addressed to ROLE:<x> with no member carrying <x> runs with
              zero speakers — the debate happens with one side missing and nothing
              says so until the transcript comes back hollow. */}
          {roleGaps.length > 0 && (
            <div
              className="flex flex-col gap-1.5 rounded-lg border border-warn-500/30 bg-warn-500/5 px-3 py-2.5"
              data-testid="role-coverage-warning"
            >
              {roleGaps.map((gap) => (
                <div key={gap.role} className="flex items-start gap-2.5">
                  <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warn-500" />
                  <p className="text-xs text-muted-foreground">
                    {t(
                      "groups.roleCoverageWarning",
                      'No member carries the role "{{role}}" — every member will speak in {{phases}} instead.',
                      { role: gap.role, phases: gap.phaseNames.join(", ") },
                    )}
                  </p>
                </div>
              ))}
            </div>
          )}
        </div>
      </section>

      {/* ═══════════════════════════════════════════════════════════
          SECTION 2: Team Management
          ═══════════════════════════════════════════════════════════ */}
      <section className="mb-10" aria-labelledby="section-team">
        <SectionHeader
          icon={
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
          }
          title={t("Workforce.settings.team", "Members")}
          id="section-team"
          description={t(
            "Workforce.settings.teamDesc",
            "Manage the agents in your team"
          )}
        />

        <div className="space-y-3">
          {members.map((member, index) => (
            <div
              key={`${member.agentId}-${index}`}
              className={cn(
                "group relative flex items-start gap-4 rounded-xl border border-border bg-card p-4 shadow-sm",
                "transition-all duration-200 hover:shadow-md hover:border-border/80"
              )}
            >
              {/* Avatar */}
              <div className="shrink-0 pt-0.5">
                <AdvisorAvatar
                  name={member.displayName}
                  agentId={member.agentId}
                  size="sm"
                />
              </div>

              {/* Editable fields */}
              <div className="flex-1 min-w-0 space-y-2">
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                  <div className="space-y-1">
                    <label htmlFor={`member-name-${index}`} className="block text-[11px] font-medium text-muted-foreground uppercase tracking-wide">
                      {t("Workforce.settings.displayName", "Display Name")}
                    </label>
                    <input
                      id={`member-name-${index}`}
                      type="text"
                      value={member.displayName}
                      onChange={(e) =>
                        updateMember(index, { displayName: e.target.value })
                      }
                      className="h-8 w-full rounded-md border border-input bg-background ps-2.5 pe-2.5 text-sm text-foreground focus:outline-none focus:ring-1 focus:ring-ring transition-shadow"
                    />
                  </div>
                  <div className="space-y-1">
                    <label htmlFor={`member-role-${index}`} className="block text-[11px] font-medium text-muted-foreground uppercase tracking-wide">
                      {t("Workforce.settings.role", "Role")}
                    </label>
                    <input
                      id={`member-role-${index}`}
                      type="text"
                      value={member.role ?? ""}
                      onChange={(e) =>
                        updateMember(index, {
                          role: e.target.value || null,
                        })
                      }
                      placeholder={t(
                        "Workforce.settings.roleOptional",
                        "Optional"
                      )}
                      className="h-8 w-full rounded-md border border-input bg-background ps-2.5 pe-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-ring transition-shadow"
                    />
                  </div>
                </div>

                {/* Bottom row: badge + link */}
                <div className="flex items-center gap-2 flex-wrap">
                  <Badge
                    variant={
                      member.memberType === "AGENT" ? "secondary" : "default"
                    }
                    className="text-[10px]"
                  >
                    {member.memberType === "AGENT"
                      ? t("Workforce.settings.typeAgent", "Agent")
                      : t("Workforce.settings.typeModerator", "Moderator")}
                  </Badge>
                </div>
              </div>

              {/* Remove button */}
              <button
                type="button"
                onClick={() => removeMember(index)}
                disabled={members.length <= 2}
                className={cn(
                  "shrink-0 rounded-md p-1.5 transition-all focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                  members.length <= 2
                    ? "text-muted-foreground/30 cursor-not-allowed"
                    : "text-muted-foreground opacity-0 group-hover:opacity-100 focus-visible:opacity-100 hover:bg-destructive/10 hover:text-destructive"
                )}
                aria-label={t(
                  "Workforce.settings.removeMember",
                  "Remove member"
                )}
                title={
                  members.length <= 2
                    ? t(
                        "Workforce.settings.minMembers",
                        "Minimum 2 members required"
                      )
                    : t("Workforce.settings.removeMember", "Remove member")
                }
              >
                <X className="h-4 w-4" />
              </button>
            </div>
          ))}

          {/* Add member */}
          {showAddMember ? (
            <AddMemberForm
              onAdd={addMember}
              onCancel={() => setShowAddMember(false)}
            />
          ) : (
            <button
              type="button"
              onClick={() => setShowAddMember(true)}
              data-testid="settings-add-member"
              className="flex w-full items-center justify-center gap-2 rounded-xl border-2 border-dashed border-border py-3 text-sm font-medium text-muted-foreground transition-all hover:border-primary/40 hover:text-primary hover:bg-primary/5 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            >
              <Plus className="h-4 w-4" />
              {t("Workforce.settings.addMember", "Add Member")}
            </button>
          )}
        </div>
      </section>

      {/* ═══════════════════════════════════════════════════════════
          SECTION 3: Protocol & Resilience
          ═══════════════════════════════════════════════════════════ */}
      <section className="mb-10" aria-labelledby="section-protocol">
        <button
          type="button"
          onClick={() => toggleSection("protocol")}
          className="w-full text-start rounded-lg transition-colors hover:bg-muted/50"
          aria-expanded={expandedSections.protocol ?? false}
        >
          <SectionHeader
            icon={<Clock className="h-4 w-4" />}
            title={t("Workforce.settings.protocol", "Protocol & Resilience")}
            id="section-protocol"
            description={t("Workforce.settings.protocolDesc", "Timeouts, retries, and failure handling for agent communication")}
            expanded={expandedSections.protocol ?? false}
          />
        </button>

        {(expandedSections.protocol ?? false) && (
          <div className="space-y-5 rounded-xl border border-border bg-card p-5 shadow-sm animate-in fade-in-0 slide-in-from-top-2 duration-200">
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-5">
              <FormField label={t("Workforce.settings.agentTimeout", "Agent Timeout (seconds)")} htmlFor="settings-agent-timeout">
                <input id="settings-agent-timeout" type="number" min={5} max={300} step={5} value={protocol.agentTimeoutSeconds}
                  onChange={(e) => { const v = Number(e.target.value); if (!isNaN(v)) setProtocol((p) => ({ ...p, agentTimeoutSeconds: Math.max(5, Math.min(300, v)) })); }}
                  className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow" />
              </FormField>
              <FormField label={t("Workforce.settings.maxRetries", "Max Retries")} htmlFor="settings-max-retries">
                <input id="settings-max-retries" type="number" min={0} max={10} step={1} value={protocol.maxRetries}
                  onChange={(e) => { const v = Number(e.target.value); if (!isNaN(v)) setProtocol((p) => ({ ...p, maxRetries: Math.max(0, Math.min(10, v)) })); }}
                  className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow" />
              </FormField>
            </div>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-5">
              <FormField label={t("Workforce.settings.onAgentFailure", "On Agent Failure")} htmlFor="settings-on-failure">
                <select id="settings-on-failure" value={protocol.onAgentFailure}
                  onChange={(e) => setProtocol((p) => ({ ...p, onAgentFailure: e.target.value as MemberFailurePolicy }))}
                  className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow appearance-none cursor-pointer">
                  <option value="SKIP">{t("Workforce.settings.failureSkip", "Skip — continue without this agent")}</option>
                  <option value="RETRY">{t("Workforce.settings.failureRetry", "Retry — try the agent again")}</option>
                  <option value="ABORT">{t("Workforce.settings.failureAbort", "Abort — stop the entire discussion")}</option>
                </select>
              </FormField>
              <FormField label={t("Workforce.settings.onUnavailable", "On Member Unavailable")} htmlFor="settings-on-unavailable">
                <select id="settings-on-unavailable" value={protocol.onMemberUnavailable}
                  onChange={(e) => setProtocol((p) => ({ ...p, onMemberUnavailable: e.target.value as MemberUnavailablePolicy }))}
                  className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow appearance-none cursor-pointer">
                  <option value="SKIP">{t("Workforce.settings.unavailableSkip", "Skip — proceed without them")}</option>
                  <option value="FAIL">{t("Workforce.settings.unavailableFail", "Fail — halt discussion")}</option>
                </select>
              </FormField>
            </div>
            <FormField label={t("Workforce.settings.maxTurns", "Max Turns (0 = unlimited)")} htmlFor="settings-max-turns">
              <input id="settings-max-turns" type="number" min={0} max={100} step={1} value={protocol.maxTurns ?? 0}
                onChange={(e) => { const v = Number(e.target.value); if (!isNaN(v)) setProtocol((p) => ({ ...p, maxTurns: Math.max(0, Math.min(100, v)) })); }}
                className="h-10 w-full sm:w-1/2 rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow" />
            </FormField>
            {/* maxReworks (E2) — a task that fails VERIFY goes back to its member
                with the verifier's feedback. Bounded by maxTurns and the ceiling. */}
            <FormField label={t("Workforce.settings.maxReworks", "Reworks after a failed verification (0–5)")} htmlFor="settings-max-reworks">
              <input id="settings-max-reworks" type="number" min={0} max={MAX_REWORKS} step={1} value={maxReworks}
                onChange={(e) => { const v = Number(e.target.value); if (!isNaN(v)) setMaxReworks(Math.max(0, Math.min(MAX_REWORKS, Math.trunc(v)))); }}
                data-testid="settings-max-reworks"
                className="h-10 w-full sm:w-1/2 rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow" />
              <p className="mt-1 text-xs text-muted-foreground">
                {t(
                  "Workforce.settings.maxReworksDesc",
                  "A task the verifier fails goes back to its member with the feedback, up to this many times. 0 keeps a failed verification final.",
                )}
              </p>
            </FormField>

            {/* Cost ceiling (EDDI I1) — a dollar bound on the whole discussion,
                checked before each turn and each TASK_FORCE execute wave. */}
            <div className="grid grid-cols-1 gap-5 border-t border-border pt-4 sm:grid-cols-2">
              <FormField label={t("Workforce.settings.maxCost", "Cost Ceiling (USD)")} htmlFor="settings-max-cost">
                <input
                  id="settings-max-cost"
                  type="number"
                  min={0}
                  step={0.5}
                  value={protocol.maxCostPerDiscussion ?? ""}
                  placeholder={t("Workforce.settings.maxCostUnlimited", "No limit")}
                  aria-invalid={!isValidCostCeiling(protocol.maxCostPerDiscussion)}
                  onChange={(e) => {
                    const raw = e.target.value;
                    setProtocol((p) => ({
                      ...p,
                      // An empty field means "no limit" — distinct from 0, which
                      // the backend would coerce to no limit anyway but which
                      // reads as "never run". Save refuses that; see handleSave.
                      maxCostPerDiscussion: raw === "" ? null : Number(raw),
                    }));
                  }}
                  aria-describedby={costCeilingInvalid ? "settings-max-cost-error" : undefined}
                  data-testid="settings-max-cost"
                  className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow aria-[invalid=true]:border-destructive"
                />
                {/* An `aria-invalid` red border with no text says something is
                    wrong without saying what. */}
                {costCeilingInvalid ? (
                  <p
                    id="settings-max-cost-error"
                    role="alert"
                    className="mt-1 text-[11px] text-destructive"
                    data-testid="settings-max-cost-error"
                  >
                    {t(
                      "Workforce.settings.costCeilingInvalid",
                      "A cost ceiling must be greater than 0. Clear the field for no limit.",
                    )}
                  </p>
                ) : (
                  <p className="mt-1 text-[11px] text-muted-foreground">
                    {t(
                      "Workforce.settings.maxCostHelp",
                      "Leave empty for no limit. A turn already in flight can still push the total slightly past the ceiling.",
                    )}
                  </p>
                )}
              </FormField>
              <FormField label={t("Workforce.settings.onCostExceeded", "When the ceiling is hit")} htmlFor="settings-on-cost">
                <select
                  id="settings-on-cost"
                  value={protocol.onCostExceeded ?? "SYNTHESIZE_NOW"}
                  disabled={protocol.maxCostPerDiscussion == null}
                  onChange={(e) => setProtocol((p) => ({ ...p, onCostExceeded: e.target.value as CostPolicy }))}
                  className="h-10 w-full cursor-pointer appearance-none rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground transition-shadow focus:outline-none focus:ring-2 focus:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
                >
                  <option value="SYNTHESIZE_NOW">{t("Workforce.settings.costSynthesize", "Synthesize now — skip ahead to the conclusion")}</option>
                  <option value="ABORT">{t("Workforce.settings.costAbort", "Abort — fail the discussion immediately")}</option>
                </select>
              </FormField>
            </div>
          </div>
        )}
      </section>

      {/* ═══════════════════════════════════════════════════════════
          SECTION 3b: Deliberation quality (dissents, agent-filed tasks)
          ═══════════════════════════════════════════════════════════ */}
      <section className="mb-10" aria-labelledby="section-deliberation">
        <button
          type="button"
          onClick={() => toggleSection("deliberation")}
          className="w-full rounded-lg text-start transition-colors hover:bg-muted/50"
          aria-expanded={expandedSections.deliberation ?? false}
        >
          <SectionHeader
            icon={<MessagesSquare className="h-4 w-4" />}
            title={t("Workforce.settings.deliberation", "Deliberation Quality")}
            id="section-deliberation"
            description={t(
              "Workforce.settings.deliberationDesc",
              "Capture minority views and let members file work they discover mid-discussion",
            )}
            expanded={expandedSections.deliberation ?? false}
          />
        </button>

        {(expandedSections.deliberation ?? false) && (
          <div className="space-y-5 rounded-xl border border-border bg-card p-5 shadow-sm animate-in fade-in-0 slide-in-from-top-2 duration-200">
            {/* Minority report (I4) */}
            <div className="flex items-start justify-between gap-4">
              <div>
                <p className="text-sm font-medium text-foreground">
                  {t("Workforce.settings.recordDissents", "Record a minority report")}
                </p>
                <p className="text-xs text-muted-foreground">
                  {t(
                    "Workforce.settings.recordDissentsDesc",
                    "After each synthesis, every member who did not write it gets one short turn to state where they still disagree. Costs one extra call per member.",
                  )}
                </p>
              </div>
              <button
                type="button"
                role="switch"
                aria-checked={recordDissents}
                aria-label={t("Workforce.settings.recordDissents", "Record a minority report")}
                onClick={() => setRecordDissents((v) => !v)}
                data-testid="settings-record-dissents"
                className={cn(
                  "relative mt-0.5 inline-flex h-6 w-11 shrink-0 cursor-pointer rounded-full border-2 border-transparent transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                  recordDissents ? "bg-primary" : "bg-muted",
                )}
              >
                <span className={cn("pointer-events-none block h-5 w-5 rounded-full bg-background shadow-lg ring-0 transition-transform", recordDissents ? "translate-x-5 rtl:-translate-x-5" : "translate-x-0")} />
              </button>
            </div>

            {/* Agent-filed tasks (I5) */}
            <div className="flex items-start justify-between gap-4 border-t border-border pt-4">
              <div>
                <p className="text-sm font-medium text-foreground">
                  {t("Workforce.settings.agentFiledTasks", "Let members file their own tasks")}
                </p>
                <p className="text-xs text-muted-foreground">
                  {t(
                    "Workforce.settings.agentFiledTasksDesc",
                    "Work an agent discovers mid-discussion becomes a real task the next execution wave picks up. Off means the tools do not exist for this team at all.",
                  )}
                </p>
              </div>
              <button
                type="button"
                role="switch"
                aria-checked={taskListConfig.allowAgentTaskCreation}
                aria-label={t("Workforce.settings.agentFiledTasks", "Let members file their own tasks")}
                onClick={() => setTaskListConfig((p) => ({ ...p, allowAgentTaskCreation: !p.allowAgentTaskCreation }))}
                data-testid="settings-agent-filed-tasks"
                className={cn(
                  "relative mt-0.5 inline-flex h-6 w-11 shrink-0 cursor-pointer rounded-full border-2 border-transparent transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                  taskListConfig.allowAgentTaskCreation ? "bg-primary" : "bg-muted",
                )}
              >
                <span className={cn("pointer-events-none block h-5 w-5 rounded-full bg-background shadow-lg ring-0 transition-transform", taskListConfig.allowAgentTaskCreation ? "translate-x-5 rtl:-translate-x-5" : "translate-x-0")} />
              </button>
            </div>

            {taskListConfig.allowAgentTaskCreation && (
              <div className="grid grid-cols-1 gap-5 sm:grid-cols-2">
                <FormField label={t("Workforce.settings.maxTasksPerDiscussion", "Max filed tasks / discussion")} htmlFor="settings-tasks-per-discussion">
                  <input
                    id="settings-tasks-per-discussion"
                    type="number"
                    min={1}
                    max={200}
                    value={taskListConfig.maxAgentAddedTasksPerDiscussion}
                    onChange={(e) => {
                      const v = Number(e.target.value);
                      if (!isNaN(v)) setTaskListConfig((p) => ({ ...p, maxAgentAddedTasksPerDiscussion: Math.max(1, Math.min(200, v)) }));
                    }}
                    className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
                  />
                  <p className="mt-1 text-[11px] text-muted-foreground">
                    {t("Workforce.settings.maxTasksPerDiscussionHelp", "Counts only agent-filed tasks, so a large planned backlog does not exhaust it.")}
                  </p>
                </FormField>
                <FormField label={t("Workforce.settings.maxTasksPerTurn", "Max filed tasks / turn")} htmlFor="settings-tasks-per-turn">
                  <input
                    id="settings-tasks-per-turn"
                    type="number"
                    min={1}
                    max={20}
                    value={taskListConfig.maxPerTurn}
                    onChange={(e) => {
                      const v = Number(e.target.value);
                      if (!isNaN(v)) setTaskListConfig((p) => ({ ...p, maxPerTurn: Math.max(1, Math.min(20, v)) }));
                    }}
                    className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
                  />
                  <p className="mt-1 text-[11px] text-muted-foreground">
                    {t("Workforce.settings.maxTasksPerTurnHelp", "Bounds a runaway single turn; the discussion cap bounds slow drift.")}
                  </p>
                </FormField>
              </div>
            )}
          </div>
        )}
      </section>

      {/* ═══════════════════════════════════════════════════════════
          SECTION 4: Human Oversight (HITL)
          ═══════════════════════════════════════════════════════════ */}
      <section className="mb-10" aria-labelledby="section-hitl">
        <button
          type="button"
          onClick={() => toggleSection("hitl")}
          className="w-full text-start rounded-lg transition-colors hover:bg-muted/50"
          aria-expanded={expandedSections.hitl ?? false}
        >
          <SectionHeader
            icon={<Shield className="h-4 w-4" />}
            title={t("Workforce.settings.hitl", "Human Oversight")}
            id="section-hitl"
            description={t("Workforce.settings.hitlDesc", "Configure when and how humans review AI decisions")}
            expanded={expandedSections.hitl ?? false}
          />
        </button>

        {(expandedSections.hitl ?? false) && (
          <div className="space-y-5 rounded-xl border border-border bg-card p-5 shadow-sm animate-in fade-in-0 slide-in-from-top-2 duration-200">
            {/* These controls shape HOW an approval behaves, not WHETHER one
                happens: a discussion pauses only where a phase carries
                requiresApproval, and choosing those phases lives in the Manager.
                Without saying so, the section read as "turn on approvals" and
                saved successfully while nothing ever paused. */}
            <div
              className="flex items-start gap-2.5 rounded-lg border border-primary/20 bg-primary/5 px-3 py-2.5"
              data-testid="hitl-approval-points-note"
            >
              <Info className="mt-0.5 h-4 w-4 shrink-0 text-primary" />
              <p className="text-xs text-muted-foreground">
                {t(
                  "Workforce.settings.hitlApprovalPointsNote",
                  "These settings control how an approval behaves. Which points in a discussion require approval is configured per phase in the Manager.",
                )}{" "}
                <AppLink
                  to={`/manage/groups/${boardId}?version=${version}`}
                  className="font-medium text-primary underline-offset-2 hover:underline"
                >
                  {t("Workforce.settings.hitlOpenManager", "Set approval points")}
                </AppLink>
              </p>
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-5">
              <FormField label={t("Workforce.settings.hitlGranularity", "Approval Granularity")} htmlFor="settings-hitl-granularity">
                <select id="settings-hitl-granularity" disabled={!config?.hitlConfig} value={hitlConfig.granularity ?? "PHASE"}
                  onChange={(e) => setHitlConfig((p) => ({ ...p, granularity: e.target.value as HitlGranularity }))}
                  className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow appearance-none cursor-pointer">
                  <option value="PHASE">{t("Workforce.settings.granularityPhase", "Per Phase — review after each discussion phase")}</option>
                  <option value="TASK">{t("Workforce.settings.granularityTask", "Per Task — review each individual task")}</option>
                </select>
              </FormField>
              <FormField label={t("Workforce.settings.hitlTimeout", "Approval Timeout")} htmlFor="settings-hitl-timeout">
                <input id="settings-hitl-timeout" disabled={!config?.hitlConfig} type="text" value={hitlConfig.approvalTimeout ?? ""}
                  onChange={(e) => setHitlConfig((p) => ({ ...p, approvalTimeout: e.target.value || null }))}
                  placeholder={t("Workforce.settings.hitlTimeoutHint", "e.g. PT15M (15 min), PT1H (1 hour)")}
                  className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow" />
                <p className="text-[11px] text-muted-foreground mt-1">
                  {t("Workforce.settings.hitlTimeoutHelp", "ISO-8601 duration. Leave empty for no timeout.")}
                </p>
              </FormField>
            </div>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-5">
              <FormField label={t("Workforce.settings.hitlTimeoutPolicy", "On Timeout")} htmlFor="settings-hitl-timeout-policy">
                <select id="settings-hitl-timeout-policy" disabled={!config?.hitlConfig} value={hitlConfig.timeoutPolicy ?? "WAIT_INDEFINITELY"}
                  onChange={(e) => setHitlConfig((p) => ({ ...p, timeoutPolicy: e.target.value as HitlTimeoutPolicy }))}
                  className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow appearance-none cursor-pointer">
                  <option value="WAIT_INDEFINITELY">{t("Workforce.settings.timeoutWait", "Wait indefinitely")}</option>
                  <option value="AUTO_APPROVE">{t("Workforce.settings.timeoutAutoApprove", "Auto-approve")}</option>
                  <option value="AUTO_REJECT">{t("Workforce.settings.timeoutAutoReject", "Auto-reject")}</option>
                  <option value="ABORT">{t("Workforce.settings.timeoutAbort", "Abort discussion")}</option>
                </select>
              </FormField>
              <FormField label={t("Workforce.settings.hitlRejection", "On Rejection")} htmlFor="settings-hitl-rejection">
                <select id="settings-hitl-rejection" disabled={!config?.hitlConfig} value={hitlConfig.onTaskRejection ?? "FAIL"}
                  onChange={(e) => setHitlConfig((p) => ({ ...p, onTaskRejection: e.target.value as HitlRejectionPolicy }))}
                  className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow appearance-none cursor-pointer">
                  <option value="FAIL">{t("Workforce.settings.rejectionFail", "Fail — stop the task")}</option>
                  <option value="RETRY">{t("Workforce.settings.rejectionRetry", "Retry — ask agent to revise")}</option>
                </select>
              </FormField>
            </div>
          </div>
        )}
      </section>

      {/* ═══════════════════════════════════════════════════════════
          SECTION 5: Dynamic Agents
          ═══════════════════════════════════════════════════════════ */}
      <section className="mb-10" aria-labelledby="section-dynamic">
        <button data-testid="settings-section-dynamic"
          type="button"
          onClick={() => toggleSection("dynamic")}
          className="w-full text-start rounded-lg transition-colors hover:bg-muted/50"
          aria-expanded={expandedSections.dynamic ?? false}
        >
          <SectionHeader
            icon={<Zap className="h-4 w-4" />}
            title={t("Workforce.settings.dynamic", "Dynamic Agents")}
            id="section-dynamic"
            description={t("Workforce.settings.dynamicDesc", "Allow agents to recruit, create, or delegate to other agents during discussions")}
            expanded={expandedSections.dynamic ?? false}
          />
        </button>

        {(expandedSections.dynamic ?? false) && (
          <div className="space-y-5 rounded-xl border border-border bg-card p-5 shadow-sm animate-in fade-in-0 slide-in-from-top-2 duration-200">
            {/* Master toggle */}
            <div className="flex items-center justify-between">
              <div>
                <p className="text-sm font-medium text-foreground">{t("Workforce.settings.dynamicEnable", "Enable Dynamic Agents")}</p>
                <p className="text-xs text-muted-foreground">{t("Workforce.settings.dynamicEnableDesc", "Allow agents to recruit, create, or delegate to other agents")}</p>
              </div>
              <button type="button" role="switch" aria-checked={dynamicAgents.enabled}
                aria-label={t("Workforce.settings.dynamicEnable", "Enable Dynamic Agents")}
                data-testid="settings-dynamic-enable"
                onClick={() => setDynamicAgents((p) => ({ ...p, enabled: !p.enabled }))}
                className={cn("relative inline-flex h-6 w-11 shrink-0 cursor-pointer rounded-full border-2 border-transparent transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring", dynamicAgents.enabled ? "bg-primary" : "bg-muted")}>
                <span className={cn("pointer-events-none block h-5 w-5 rounded-full bg-background shadow-lg ring-0 transition-transform", dynamicAgents.enabled ? "translate-x-5 rtl:-translate-x-5" : "translate-x-0")} />
              </button>
            </div>

            {dynamicAgents.enabled && (
              <>
                {/* Permission toggles */}
                <div className="grid grid-cols-1 sm:grid-cols-3 gap-4 border-t border-border pt-4">
                  {([
                    { key: "allowCreation" as const, label: t("Workforce.settings.allowCreation", "Allow Creation"), desc: t("Workforce.settings.allowCreationDesc", "Agents can spin up new agents on demand") },
                    { key: "allowRecruitment" as const, label: t("Workforce.settings.allowRecruitment", "Allow Recruitment"), desc: t("Workforce.settings.allowRecruitmentDesc", "Agents can recruit existing deployed agents") },
                    { key: "allowDelegation" as const, label: t("Workforce.settings.allowDelegation", "Allow Delegation"), desc: t("Workforce.settings.allowDelegationDesc", "Agents can delegate sub-tasks to other agents") },
                  ] as const).map((item) => (
                    <div key={item.key} className="flex items-start gap-3">
                      <button type="button" role="switch" aria-checked={dynamicAgents[item.key]}
                        aria-label={item.label}
                        onClick={() => setDynamicAgents((p) => ({ ...p, [item.key]: !p[item.key] }))}
                        className={cn("relative mt-0.5 inline-flex h-5 w-9 shrink-0 cursor-pointer rounded-full border-2 border-transparent transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring", dynamicAgents[item.key] ? "bg-primary" : "bg-muted")}>
                        <span className={cn("pointer-events-none block h-4 w-4 rounded-full bg-background shadow-lg transition-transform", dynamicAgents[item.key] ? "translate-x-4 rtl:-translate-x-4" : "translate-x-0")} />
                      </button>
                      <div>
                        <p className="text-sm font-medium text-foreground">{item.label}</p>
                        <p className="text-xs text-muted-foreground">{item.desc}</p>
                      </div>
                    </div>
                  ))}
                </div>

                {/* Limits */}
                <div className="grid grid-cols-1 sm:grid-cols-3 gap-5 border-t border-border pt-4">
                  <FormField label={t("Workforce.settings.maxCreated", "Max Created")} htmlFor="settings-max-created">
                    <input id="settings-max-created" type="number" min={1} max={50} value={dynamicAgents.maxCreatedAgentsPerDiscussion}
                      onChange={(e) => { const v = Number(e.target.value); if (!isNaN(v)) setDynamicAgents((p) => ({ ...p, maxCreatedAgentsPerDiscussion: Math.max(1, Math.min(50, v)) })); }}
                      className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm focus:outline-none focus:ring-2 focus:ring-ring transition-shadow" />
                  </FormField>
                  <FormField label={t("Workforce.settings.maxRecruited", "Max Recruited")} htmlFor="settings-max-recruited">
                    <input id="settings-max-recruited" type="number" min={1} max={50} value={dynamicAgents.maxRecruitedAgentsPerDiscussion}
                      onChange={(e) => { const v = Number(e.target.value); if (!isNaN(v)) setDynamicAgents((p) => ({ ...p, maxRecruitedAgentsPerDiscussion: Math.max(1, Math.min(50, v)) })); }}
                      className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm focus:outline-none focus:ring-2 focus:ring-ring transition-shadow" />
                  </FormField>
                  <FormField label={t("Workforce.settings.maxDelegations", "Max Delegations / Task")} htmlFor="settings-max-delegations">
                    <input id="settings-max-delegations" type="number" min={1} max={20} value={dynamicAgents.maxDelegationsPerTask}
                      onChange={(e) => { const v = Number(e.target.value); if (!isNaN(v)) setDynamicAgents((p) => ({ ...p, maxDelegationsPerTask: Math.max(1, Math.min(20, v)) })); }}
                      className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm focus:outline-none focus:ring-2 focus:ring-ring transition-shadow" />
                  </FormField>
                </div>

                {/* Delegation guardrails. Only meaningful while delegation is on
                    — a depth cap on a capability nobody has is noise. */}
                {dynamicAgents.allowDelegation && (
                  <div className="space-y-5 border-t border-border pt-4">
                    <div className="grid grid-cols-1 gap-5 sm:grid-cols-2">
                      <FormField label={t("Workforce.settings.maxDelegationDepth", "Max Delegation Depth")} htmlFor="settings-delegation-depth">
                        <input
                          id="settings-delegation-depth"
                          type="number"
                          min={1}
                          max={10}
                          value={dynamicAgents.maxDelegationDepth ?? DEFAULT_MAX_DELEGATION_DEPTH}
                          onChange={(e) => { const v = Number(e.target.value); if (!isNaN(v)) setDynamicAgents((p) => ({ ...p, maxDelegationDepth: Math.max(1, Math.min(10, v)) })); }}
                          data-testid="settings-delegation-depth"
                          className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
                        />
                        <p className="mt-1 text-[11px] text-muted-foreground">
                          {t("Workforce.settings.maxDelegationDepthHelp", "A delegating to B delegating to C is depth 2. The hop that would exceed this is refused — this is what stops a delegation cycle.")}
                        </p>
                      </FormField>
                      <FormField label={t("Workforce.settings.delegationTimeout", "Delegation Timeout (seconds)")} htmlFor="settings-delegation-timeout">
                        <input
                          id="settings-delegation-timeout"
                          type="number"
                          min={1}
                          max={900}
                          value={dynamicAgents.delegationTimeoutSeconds ?? DEFAULT_DELEGATION_TIMEOUT_SECONDS}
                          onChange={(e) => { const v = Number(e.target.value); if (!isNaN(v)) setDynamicAgents((p) => ({ ...p, delegationTimeoutSeconds: Math.max(1, Math.min(900, v)) })); }}
                          data-testid="settings-delegation-timeout"
                          className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
                        />
                        <p className="mt-1 text-[11px] text-muted-foreground">
                          {t("Workforce.settings.delegationTimeoutHelp", "How long a delegating agent waits for its delegate. Raise it when the delegate runs tools or a nested discussion.")}
                        </p>
                      </FormField>
                    </div>
                    <FormField label={t("Workforce.settings.allowedDelegationTargets", "Delegation Allow-list")} htmlFor="settings-delegation-targets">
                      {/* Edited as free text and parsed on change into the config
                          list, but DISPLAYED from its own draft. Rendering
                          `list.join(", ")` back into the field re-serializes on
                          every keystroke, so the separator you just typed
                          disappears under the cursor and " , " becomes
                          impossible to type. */}
                      <input
                        id="settings-delegation-targets"
                        type="text"
                        value={delegationTargetsDraft}
                        placeholder={t("Workforce.settings.allowedDelegationTargetsHint", "Any deployed agent")}
                        onChange={(e) => {
                          setDelegationTargetsDraft(e.target.value);
                          setDynamicAgents((p) => ({
                            ...p,
                            allowedDelegationTargets: parseDelegationTargets(e.target.value),
                          }));
                        }}
                        data-testid="settings-delegation-targets"
                        className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
                      />
                      <p className="mt-1 text-[11px] text-muted-foreground">
                        {t("Workforce.settings.allowedDelegationTargetsHelp", "Comma-separated agent IDs. Leave empty to allow any deployed agent.")}
                      </p>
                    </FormField>
                    <div className="space-y-2 border-t border-border pt-4" data-testid="settings-group-targets">
                      <h3 className="text-sm font-medium text-foreground">
                        {t("groups.groupTargets.title", "Start another team's discussion")}
                      </h3>
                      <p className="text-xs text-muted-foreground">
                        {t(
                          "groups.groupTargets.hint",
                          "Members may pass a question to one of these teams. That team discusses it on its own budget and sends its answer back.",
                        )}
                      </p>
                      <GroupTargetPicker
                        value={dynamicAgents.allowedGroupTargets ?? []}
                        onChange={(targets) => setDynamicAgents((p) => withGroupTargets(p, targets))}
                        selfGroupId={boardId}
                        waitSeconds={effectiveDelegationTimeout(dynamicAgents.delegationTimeoutSeconds)}
                        turnSeconds={protocol.agentTimeoutSeconds || DEFAULT_AGENT_TIMEOUT_SECONDS}
                      />
                    </div>
                  </div>
                )}

                {/* Model & lifecycle */}
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-5 border-t border-border pt-4">
                  <div className="flex items-center justify-between">
                    <div>
                      <p className="text-sm font-medium text-foreground">{t("Workforce.settings.inheritModel", "Inherit Parent Model")}</p>
                      <p className="text-xs text-muted-foreground">{t("Workforce.settings.inheritModelDesc", "Created agents use the parent's LLM model")}</p>
                    </div>
                    <button type="button" role="switch" aria-checked={dynamicAgents.inheritParentModel}
                      aria-label={t("Workforce.settings.inheritModel", "Inherit Parent Model")}
                      onClick={() => setDynamicAgents((p) => ({ ...p, inheritParentModel: !p.inheritParentModel }))}
                      className={cn("relative inline-flex h-5 w-9 shrink-0 cursor-pointer rounded-full border-2 border-transparent transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring", dynamicAgents.inheritParentModel ? "bg-primary" : "bg-muted")}>
                      <span className={cn("pointer-events-none block h-4 w-4 rounded-full bg-background shadow-lg transition-transform", dynamicAgents.inheritParentModel ? "translate-x-4 rtl:-translate-x-4" : "translate-x-0")} />
                    </button>
                  </div>
                  <FormField label={t("Workforce.settings.lifecycle", "Lifecycle Policy")} htmlFor="settings-lifecycle">
                    <select id="settings-lifecycle" value={dynamicAgents.lifecyclePolicy}
                      onChange={(e) => setDynamicAgents((p) => ({ ...p, lifecyclePolicy: e.target.value as LifecyclePolicy }))}
                      className="h-10 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow appearance-none cursor-pointer">
                      <option value="EPHEMERAL">{t("Workforce.settings.lifecycleEphemeral", "Ephemeral — deleted after discussion")}</option>
                      <option value="KEEP_DEPLOYED">{t("Workforce.settings.lifecycleKeep", "Keep Deployed — persist after discussion")}</option>
                      <option value="UNDEPLOY_ONLY">{t("Workforce.settings.lifecycleUndeploy", "Undeploy Only — stopped but not deleted")}</option>
                      <option value="AGENT_DECIDES">{t("Workforce.settings.lifecycleAgentDecides", "Agent Decides — agent chooses its own fate")}</option>
                    </select>
                  </FormField>
                </div>
              </>
            )}
          </div>
        )}
      </section>

      {/* ═══════════════════════════════════════════════════════════
          SECTION 6: Task Definitions (TASK_FORCE only)
          ═══════════════════════════════════════════════════════════ */}
      {style === "TASK_FORCE" && (
        <section className="mb-10" aria-labelledby="section-tasks">
          <SectionHeader
            icon={<ListTodo className="h-4 w-4" />}
            title={t("Workforce.settings.tasks", "Pre-configured Tasks")}
            id="section-tasks"
            description={t("Workforce.settings.tasksDesc", "Define tasks upfront so the PLAN phase is skipped and agents execute immediately")}
          />

          <div className="space-y-3">
            {tasks.map((task, idx) => (
              <div key={idx} className="rounded-xl border border-border bg-card p-4 shadow-sm space-y-3 animate-in fade-in-0 duration-150">
                <div className="flex items-start justify-between gap-2">
                  <div className="flex-1 space-y-3">
                    <FormField label={t("Workforce.settings.taskSubject", "Subject")} htmlFor={`task-subject-${idx}`}>
                      <input id={`task-subject-${idx}`} type="text" value={task.subject}
                        onChange={(e) => setTasks((prev) => prev.map((tk, i) => i === idx ? { ...tk, subject: e.target.value } : tk))}
                        placeholder={t("Workforce.settings.taskSubjectHint", "What needs to be done?")}
                        className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow" />
                    </FormField>
                    <FormField label={t("Workforce.settings.taskDescription", "Description")} htmlFor={`task-desc-${idx}`}>
                      <textarea id={`task-desc-${idx}`} rows={2} value={task.description}
                        onChange={(e) => setTasks((prev) => prev.map((tk, i) => i === idx ? { ...tk, description: e.target.value } : tk))}
                        placeholder={t("Workforce.settings.taskDescHint", "Detailed instructions for this task…")}
                        className="w-full rounded-lg border border-input bg-background ps-3 pe-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow resize-none" />
                    </FormField>
                    <div className="grid grid-cols-2 gap-3">
                      <FormField label={t("Workforce.settings.taskAssignRole", "Assign to Role")} htmlFor={`task-role-${idx}`}>
                        <input id={`task-role-${idx}`} type="text" value={task.assignToRole}
                          onChange={(e) => setTasks((prev) => prev.map((tk, i) => i === idx ? { ...tk, assignToRole: e.target.value } : tk))}
                          placeholder="ALL"
                          className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm focus:outline-none focus:ring-2 focus:ring-ring transition-shadow" />
                      </FormField>
                      <FormField label={t("Workforce.settings.taskPriority", "Priority")} htmlFor={`task-priority-${idx}`}>
                        <input id={`task-priority-${idx}`} type="number" min={0} max={10} value={task.priority}
                          onChange={(e) => { const v = Number(e.target.value); if (!isNaN(v)) setTasks((prev) => prev.map((tk, i) => i === idx ? { ...tk, priority: Math.max(0, v) } : tk)); }}
                          className="h-9 w-full rounded-lg border border-input bg-background ps-3 pe-3 text-sm focus:outline-none focus:ring-2 focus:ring-ring transition-shadow" />
                      </FormField>
                    </div>
                  </div>
                  <button type="button" onClick={() => setTasks((prev) => prev.filter((_, i) => i !== idx))}
                    className="shrink-0 rounded-md p-1.5 text-muted-foreground hover:bg-destructive/10 hover:text-destructive transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    aria-label={t("Workforce.settings.removeTask", "Remove task")}>
                    <X className="h-4 w-4" />
                  </button>
                </div>
              </div>
            ))}

            <button type="button"
              onClick={() => setTasks((prev) => [...prev, { subject: "", description: "", assignToRole: "ALL", dependsOn: null, priority: 0 }])}
              className="flex w-full items-center justify-center gap-2 rounded-xl border-2 border-dashed border-border py-3 text-sm font-medium text-muted-foreground transition-all hover:border-primary/40 hover:text-primary hover:bg-primary/5 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
              <Plus className="h-4 w-4" />
              {t("Workforce.settings.addTask", "Add Task")}
            </button>
          </div>
        </section>
      )}

      {/* End-user catalog listing (opt-in, IRestCatalog). Placed after the
          collaboration sections, which address their switches by position. */}
      <section className="mb-10">
        <CatalogListingToggle kind="group" listed={listed} onChange={setListed} />
      </section>

      {/* ═══════════════════════════════════════════════════════════
          SECTION 7: Danger Zone
          ═══════════════════════════════════════════════════════════ */}
      <section className="mb-10" aria-labelledby="section-danger">
        <SectionHeader
          icon={<Trash2 className="h-4 w-4" />}
          title={t("Workforce.settings.dangerZone", "Danger Zone")}
          id="section-danger"
          description={t(
            "Workforce.settings.dangerDesc",
            "Irreversible actions — proceed with caution"
          )}
        />

        <div className="rounded-xl border border-destructive/30 bg-destructive/5 p-5 space-y-4">
          <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3">
            <div>
              <p className="text-sm font-medium text-foreground">
                {t("Workforce.settings.deleteBoard", "Delete team only")}
              </p>
              <p className="text-xs text-muted-foreground mt-0.5">
                {t(
                  "Workforce.settings.deleteBoardDesc",
                  "Delete this agent team. Its agents are kept."
                )}
              </p>
            </div>
            <Button
              variant="destructive"
              size="sm"
              onClick={() => {
                setDeleteMode("group");
                setDeletePermanently(false);
                setShowDeleteDialog(true);
              }}
              className="shrink-0"
              data-testid="settings-delete-team"
            >
              <Trash2 className="h-3.5 w-3.5" />
              {t("Workforce.settings.deleteBoard", "Delete team only")}
            </Button>
          </div>

          <hr className="border-destructive/20" />

          <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3">
            <div>
              <p className="text-sm font-medium text-foreground">
                {t(
                  "Workforce.settings.deleteBoardAll",
                  "Delete team and all its agents"
                )}
              </p>
              <p className="text-xs text-muted-foreground mt-0.5">
                {t(
                  "Workforce.settings.deleteBoardAllDesc",
                  "Delete this team and all of its member agents."
                )}
              </p>
            </div>
            <Button
              variant="destructive"
              size="sm"
              onClick={() => {
                setDeleteMode("all");
                setDeletePermanently(false);
                setShowDeleteDialog(true);
              }}
              className="shrink-0"
            >
              <Trash2 className="h-3.5 w-3.5" />
              {t(
                "Workforce.settings.deleteBoardAll",
                "Delete team and all its agents"
              )}
            </Button>
          </div>
        </div>
      </section>

      {/* ═══════════════════════════════════════════════════════════
          Save Button — sticky bottom
          ═══════════════════════════════════════════════════════════ */}
      <div className="fixed inset-x-0 bottom-0 z-40 border-t border-border bg-background/80 backdrop-blur-lg">
        <div className="max-w-3xl ms-auto me-auto flex items-center justify-between ps-5 pe-5 sm:ps-8 sm:pe-8 py-3">
          <p
            className={cn(
              "text-xs transition-opacity duration-200",
              isDirty
                ? "text-warn-500 opacity-100"
                : "text-muted-foreground opacity-0"
            )}
          >
            {t("Workforce.settings.unsavedChanges", "You have unsaved changes")}
          </p>
          <Button
            variant="ghost"
            size="sm"
            onClick={() => {
              saveTemplate({
                name,
                description,
                style,
                members: members.map((m) => ({
                  displayName: m.displayName,
                  role: m.role ?? "",
                  agentId: m.agentId,
                })),
                maxRounds,
              });
              toast.success(t("Workforce.settings.templateSaved", "Saved as template"));
            }}
          >
            <Bookmark className="h-4 w-4" />
            {t("Workforce.settings.saveAsTemplate", "Save as Template")}
          </Button>
          <Button
            variant="primary"
            size="md"
            onClick={handleSave}
            // Blocked on an invalid cost ceiling as well as on a clean form, the
            // same way GroupHitlEditor blocks on an invalid timeout. `handleSave`
            // still re-checks and toasts — this only stops the click from looking
            // like it might work.
            disabled={!isDirty || isUpdatePending || costCeilingInvalid}
            data-testid="settings-save"
          >
            {isUpdatePending
              ? t("Workforce.settings.saving", "Saving…")
              : t("Workforce.settings.saveChanges", "Save Changes")}
          </Button>
        </div>
      </div>

      {/* ═══════════════════════════════════════════════════════════
          Delete Confirmation Dialog
          ═══════════════════════════════════════════════════════════ */}
      <AlertDialog
        open={showDeleteDialog}
        onOpenChange={setShowDeleteDialog}
        title={
          deleteMode === "all"
            ? t(
                "Workforce.settings.deleteAllTitle",
                "Delete team and all its agents?"
              )
            : t("Workforce.settings.deleteTitle", "Delete team?")
        }
        description={
          deleteMode === "all"
            ? t(
                "Workforce.settings.deleteAllConfirm",
                "This deletes this team and all of its member agents."
              )
            : t(
                "Workforce.settings.deleteConfirm",
                "This deletes this team. Its member agents are not affected."
              )
        }
        confirmLabel={
          deletePermanently
            ? t("common.deletePermanently", "Delete permanently")
            : t("common.delete", "Delete")
        }
        cancelLabel={t("common.cancel", "Cancel")}
        onConfirm={handleDelete}
        variant="destructive"
        isPending={isDeleting}
      >
        <PermanentDeleteOption
          checked={deletePermanently}
          onChange={setDeletePermanently}
          consequence={deleteMode === "all" ? t("groups.deletePermanentlyWithMembersHint", "Cannot be undone: the team, its backlog and schedules and every member agent are removed for good. Without this they are only marked deleted and stay recoverable until purged.") : t("groups.deletePermanentlyHint", "Cannot be undone: the team, its backlog, cadences and their schedules are removed for good. Without this the team is only marked deleted and stays recoverable until purged.")}
        />
      </AlertDialog>
    </div>
  );
}

export { WorkforceSettings };
