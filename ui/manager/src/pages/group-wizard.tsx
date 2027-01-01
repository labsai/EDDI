import { useState, useCallback, useMemo, useId } from "react";
import { useTranslation } from "react-i18next";
import type { TFunction } from "i18next";
import {
  ArrowLeft,
  ArrowRight,
  Check,
  Users,
  Rocket,
  RefreshCw,
  Plus,
  Trash2,
  Sparkles,
  CheckCircle2,
  ExternalLink,
  ChevronDown,
  Wand2,
  UserPlus,
  Link2,
  Star,
  AlertTriangle,
  Pencil,
  UserCheck,
  Clock,
  Hand,
  LayoutTemplate,
  Settings2,
  ClipboardCheck,
} from "lucide-react";
import { cn, hashColor, getInitials } from "@eddi/app-kit/lib/utils";
import { Badge } from "@eddi/ui";
import { Link } from "react-router-dom";
import { toast } from "sonner";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { ProviderSelect } from "@eddi/app-kit/components/shared/provider-select";
import { RefetchErrorNotice } from "@/components/shared/refetch-error-notice";
import { useCreateGroup, useAvailableStyles, isStyleSupported } from "@eddi/app-kit/hooks/use-groups";
import { useAgentDescriptors, groupAgentsByName } from "@eddi/app-kit/hooks/use-agents";
import { useCan } from "@eddi/app-kit/hooks/use-auth";
import { styleLabel, styleDisplay } from "@eddi/conversation/team";
import {
  groupSaveProblems,
  idsTakenByOtherMembers,
  optionsOfferedTo,
  uncoveredRolePhases,
  type GroupSaveProblem,
} from "@eddi/app-kit/lib/group-config";
import { GroupSaveProblems } from "@eddi/app-kit/components/groups/group-save-problems";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import {
  type DiscussionStyle,
  type GroupMember,
  type AgentGroupConfiguration,
  type OnHumanTimeout,
} from "@eddi/app-kit/lib/api/groups";
import type { GroupHitlConfig } from "@eddi/app-kit/lib/api/hitl";
import {
  getStylePhases,
  applyApprovalPhases,
  DEFAULT_GROUP_HITL_CONFIG,
  isValidIsoDuration,
  requiresApprovalTimeout,
} from "@eddi/app-kit/lib/hitl-config";
import { granularityLabel } from "@eddi/app-kit/lib/hitl-labels";
import { parseResourceUri } from "@eddi/app-kit/lib/api/agents";
import { useEnrichedGroupDescriptors } from "@eddi/app-kit/hooks/use-groups";
import {
  getGroupTemplates,
  DEFAULT_AGENT_TIMEOUT_SECONDS,
  type GroupTemplate,
} from "@eddi/app-kit/lib/group-templates";
import {
  setupAgent,
  resolveSetupVersion,
  LLM_PROVIDERS,
  type SetupAgentRequest,
} from "@eddi/app-kit/lib/api/agent-setup";
import { useDeployWithGrants } from "@eddi/app-kit/hooks/use-deploy-with-grants";
import { describeUndeployed, reportDeployOutcome, showDeployWarning } from "@eddi/app-kit/lib/deploy-outcome";
import {
  acceptsOptionalApiKey,
  isProvisionableBySetup,
  llmSetupProblem,
  requestBaseUrl,
  teamEndpointKind,
  type LlmSetupProblem,
} from "@eddi/app-kit/lib/model-suggestions";
import { SELF_HOSTED_EXAMPLES, SELF_HOSTED_PROVIDER_ID } from "@eddi/app-kit/lib/llm-provider-catalog";
import { LlmEndpointFields } from "@eddi/app-kit/components/shared/llm-endpoint-fields";
import {
  llmProblemMessage,
  providerNeedsKey,
  providerLabel,
} from "@eddi/app-kit/components/workforce/wizard/member-validation";
import { useLeaveConfirm } from "@eddi/app-kit/components/workforce/wizard/use-leave-confirm";
import { DurationField } from "@/components/shared/duration-field";
import { BackLink } from "@/components/shared/back-link";
import { summarizeRoles } from "@/lib/role-labels";
import { mapWithConcurrency } from "@eddi/app-kit/lib/concurrency";

/** New agents provisioned at once by the wizard: faster than one by one, gentle on the backend. */
const MEMBER_SETUP_CONCURRENCY = 3;

/* ================================================================
   Types & Constants
   ================================================================ */

interface MemberSlot extends GroupMember {
  /**
   * Stable for the slot's lifetime, unlike its position, which shifts when a
   * card above it is removed. A per-slot "Create Agent" finishes long after
   * the click, so it writes back by this id. Never sent: `handleCreate` maps
   * slots to `GroupMember` field by field.
   */
  id: string;
  /** Whether this slot should create a new agent vs use existing */
  mode: "existing" | "new";
  /** New agent creation fields */
  systemPrompt: string;
  provider: string;
  model: string;
  apiKey: string;
  baseUrl: string;
  /** Whether this agent has been created successfully */
  created: boolean;
  /** Set while creating */
  creating: boolean;
  /**
   * Created but not live yet: the version to deploy. Set when the agent is
   * created, cleared once it is deployed - so a deploy the person cancelled (or
   * that failed) is retried by the next Create instead of being forgotten.
   */
  pendingDeploy?: { version: number };
}

interface WizardState {
  name: string;
  description: string;
  style: DiscussionStyle;
  maxRounds: number;
  members: MemberSlot[];
  moderator: MemberSlot | null;
  /** Human-in-the-loop approval settings. */
  hitlEnabled: boolean;
  hitl: GroupHitlConfig;
  /** Names of the phases that require human approval (the pause trigger). */
  approvalPhases: string[];
  /**
   * HUMAN member turn policy (I6) — only meaningful (and only sent) when at
   * least one member is `memberType: "HUMAN"`. Empty `humanTurnTimeout` = wait
   * indefinitely.
   */
  humanTurnTimeout: string;
  humanOnTimeout: OnHumanTimeout;
}

/** Config-step validity gate for the HITL settings. */
function isHitlConfigValid(state: WizardState): boolean {
  if (!state.hitlEnabled) return true;
  if (state.approvalPhases.length === 0) return false;
  if (requiresApprovalTimeout(state.hitl.timeoutPolicy)) {
    return !!state.hitl.approvalTimeout && isValidIsoDuration(state.hitl.approvalTimeout);
  }
  return true;
}

/**
 * A state update: a patch, or a function of the CURRENT state returning one.
 * Anything written after an `await` must use the function form - a patch built
 * from the render that started the work reverts whatever changed meanwhile.
 */
type WizardUpdate = Partial<WizardState> | ((s: WizardState) => Partial<WizardState>);

// A counter, not crypto.randomUUID(): that exists only in a secure context,
// and the Manager is often served over plain http from a non-localhost host.
let slotSeq = 0;
function nextSlotId(): string {
  slotSeq += 1;
  return `slot-${slotSeq}`;
}

function createEmptySlot(index: number, displayName?: string, role?: string | null): MemberSlot {
  return {
    id: nextSlotId(),
    agentId: "",
    displayName: displayName || "",
    speakingOrder: index + 1,
    role: role || null,
    memberType: "AGENT",
    mode: "new",
    systemPrompt: "",
    provider: "anthropic",
    model: "",
    apiKey: "",
    baseUrl: "",
    created: false,
    creating: false,
  };
}

function createModeratorSlot(): MemberSlot {
  return {
    id: nextSlotId(),
    agentId: "",
    displayName: "Moderator",
    speakingOrder: 0,
    role: "MODERATOR",
    memberType: "AGENT",
    mode: "new",
    // Blank on purpose: the localized default prompt is shown as the
    // placeholder and used when this stays empty (see `defaultModeratorPrompt`).
    systemPrompt: "",
    provider: "anthropic",
    model: "",
    apiKey: "",
    baseUrl: "",
    created: false,
    creating: false,
  };
}

/**
 * Whether a slot still needs an LLM agent provisioned before the group can be
 * created.
 *
 * Only an AGENT member ever does. A GROUP member points at an existing nested
 * group and a HUMAN member at a principal id; neither has a "create new" flow in
 * the card UI, so `mode` is meaningless for them and merely whatever the last
 * transition happened to leave behind. Keying purely on `mode === "new"` meant a
 * GROUP member with no group picked got a real deployed agent created for it,
 * whose id was then submitted as the nested group's config id.
 *
 * The `memberType` guard is the one that makes this safe: it holds no matter how
 * `mode` was set, so no future transition can reintroduce the same bug.
 */
function needsAgentCreation(slot: MemberSlot): boolean {
  return slot.memberType === "AGENT" && slot.mode === "new" && !slot.created && !slot.agentId;
}

const DEFAULT_PROVIDER = "anthropic";

/** Model and base URL messages, styled like the missing-key note. */
const LLM_ERROR_CLASS = "mt-1 text-[11px] text-warn-600 dark:text-warn-400";

/**
 * The prompt a new member gets when its prompt box is left empty — also shown
 * as that box's placeholder, so what you see is what is sent. Worded without an
 * article before the role ("a Engineering expert"), which no language-neutral
 * template can get right for every role.
 */
function defaultMemberPrompt(t: TFunction, name: string, role: string | null): string {
  const n = name.trim();
  const r = (role ?? "").trim();
  if (n && r) {
    return t(
      "groupWizard.defaultMemberPromptRole",
      "You are {{name}}, specialising in {{role}}. Provide clear, actionable insights from your domain perspective.",
      { name: n, role: r },
    );
  }
  if (n) {
    return t(
      "groupWizard.defaultMemberPrompt",
      "You are {{name}}. Provide clear, actionable insights from your domain perspective.",
      { name: n },
    );
  }
  return t(
    "groupWizard.defaultMemberPromptNoName",
    "You are a member of this team. Provide clear, actionable insights from your domain perspective.",
  );
}

function defaultModeratorPrompt(t: TFunction): string {
  return t(
    "groupWizard.defaultModeratorPrompt",
    "You are a skilled moderator. Synthesize the team's discussion into a clear, balanced summary that captures key insights, areas of agreement, and remaining disagreements.",
  );
}

/** Whether a provider has a key field at all; only `providerNeedsKey` makes it required. */
function takesApiKey(provider: string): boolean {
  return providerNeedsKey(provider) || acceptsOptionalApiKey(provider);
}

/** An example model id, for the placeholder of a provider's model field. */
function exampleModel(provider: string): string {
  return LLM_PROVIDERS.find((p) => p.id === provider)?.defaultModel || (acceptsOptionalApiKey(provider) ? SELF_HOSTED_EXAMPLES.model : "");
}

/**
 * The `setup` request for one slot. A key is only sent when the provider takes
 * one (required or optional): the slot carries whatever was typed last, and a keyless provider would
 * otherwise have the backend vault it for nothing.
 */
function buildSetupRequest(slot: MemberSlot, name: string, systemPrompt: string): SetupAgentRequest {
  const provider = slot.provider || DEFAULT_PROVIDER;
  return {
    name,
    systemPrompt,
    provider,
    model: slot.model || (LLM_PROVIDERS.find((p) => p.id === provider)?.defaultModel ?? "claude-sonnet-5-5"),
    apiKey: takesApiKey(provider) ? slot.apiKey.trim() || undefined : undefined,
    baseUrl: requestBaseUrl(provider, slot.baseUrl),
    // Created first, deployed afterwards through the grant flow: a new agent is
    // on no vault key's grant yet, so deploying it in the same call would be
    // refused for any restricted key.
    deploy: false,
  };
}

/**
 * A slot that is about to be provisioned on a provider that needs an API key it
 * does not have. The backend refuses it (`AgentSetupService.setupAgent`), and
 * by then the members ahead of it in the list are already deployed.
 */
function missingApiKey(slot: MemberSlot): boolean {
  if (!needsAgentCreation(slot)) return false;
  return providerNeedsKey(slot.provider || DEFAULT_PROVIDER) && !slot.apiKey.trim();
}

/**
 * A model or base URL the backend would refuse, or without which the agent could
 * not run, on a slot that is about to be provisioned.
 */
function slotLlmProblem(slot: MemberSlot): LlmSetupProblem | null {
  if (!needsAgentCreation(slot)) return null;
  return llmSetupProblem(slot.provider || DEFAULT_PROVIDER, slot.model, slot.baseUrl);
}

/** What a member is called in messages: its name, else its seat number. */
function memberLabel(m: MemberSlot, index: number, t: TFunction): string {
  return m.displayName.trim() || t("groupWizard.memberFallbackName", "Member {{n}}", { n: index + 1 });
}

/**
 * Why the user cannot leave this step yet, as sentences. Empty means they can.
 * The same list gates Next and is shown under it, so a disabled button always
 * says what is missing instead of just looking broken.
 */
function stepBlockers(
  stepId: (typeof STEPS)[number]["id"],
  state: WizardState,
  availableStyles: readonly DiscussionStyle[],
  t: TFunction,
  /** False for a role that cannot call `POST /administration/agents/setup` (admin-only). */
  mayCreateAgents = true,
): string[] {
  const out: string[] = [];
  if (stepId === "config") {
    if (!state.name.trim()) out.push(t("groupWizard.blockerName", "Enter a team name."));
    if (state.hitlEnabled) {
      if (state.approvalPhases.length === 0) {
        out.push(
          t(
            "groupWizard.blockerHitlPhases",
            "Select at least one phase to pause at, or turn off human approval.",
          ),
        );
      } else if (!isHitlConfigValid(state)) {
        out.push(
          t(
            "groupWizard.blockerHitlTimeout",
            "Enter a valid approval timeout (for example PT15M), or choose a different timeout policy.",
          ),
        );
      }
    }
    if (!isStyleSupported(state.style, availableStyles)) {
      out.push(
        t("groupWizard.blockerStyle", "Pick a discussion style this server supports."),
      );
    }
  }
  if (stepId === "members") {
    if (state.members.length < 2) {
      out.push(t("groupWizard.needMembers"));
    }
    state.members.forEach((m, i) => {
      const who = memberLabel(m, i, t);
      if (!m.displayName.trim()) {
        out.push(t("groupWizard.blockerMemberName", "{{member}}: add a display name.", { member: who }));
      }
      if (m.memberType === "HUMAN") {
        if (!m.agentId.trim()) {
          out.push(t("groupWizard.blockerMemberPrincipal", "{{member}}: enter the person's principal ID.", { member: who }));
        }
      } else if (m.memberType === "GROUP") {
        if (!m.agentId.trim()) {
          out.push(t("groupWizard.blockerMemberGroup", "{{member}}: pick the nested team.", { member: who }));
        }
      } else if (!mayCreateAgents && needsAgentCreation(m)) {
        // Creating an agent calls the admin-only setup endpoint: say so before the
        // steps, not as a 403 after earlier members were already created.
        out.push(
          t(
            "groupWizard.blockerCreateNeedsAdmin",
            "{{member}}: creating a new agent needs an administrator. Pick an existing agent instead.",
            { member: who },
          ),
        );
      } else if (m.mode === "existing" && !m.agentId) {
        out.push(
          t("groupWizard.blockerMemberAgent", "{{member}}: pick an existing agent, or switch to Create New.", { member: who }),
        );
      } else if (slotLlmProblem(m)) {
        out.push(`${who}: ${llmProblemMessage(slotLlmProblem(m)!, m.provider || DEFAULT_PROVIDER, t)}`);
      } else if (missingApiKey(m)) {
        out.push(
          t(
            "groupWizard.blockerMemberKey",
            "{{member}}: add an API key for {{provider}}, or choose a provider that needs none (for example Ollama).",
            { member: who, provider: providerLabel(m.provider || DEFAULT_PROVIDER) },
          ),
        );
      }
    });
    if (!mayCreateAgents && state.moderator && needsAgentCreation(state.moderator)) {
      out.push(
        t(
          "groupWizard.blockerCreateNeedsAdmin",
          "{{member}}: creating a new agent needs an administrator. Pick an existing agent instead.",
          { member: t("groupWizard.moderator", "Moderator") },
        ),
      );
    }
    // Same else-if as the members above: a role that may not create the moderator
    // is told so once, not also asked for a key it can never use.
    const moderatorProblem = state.moderator ? slotLlmProblem(state.moderator) : null;
    if (mayCreateAgents && state.moderator && moderatorProblem) {
      out.push(
        `${t("groupWizard.moderator", "Moderator")}: ${llmProblemMessage(moderatorProblem, state.moderator.provider || DEFAULT_PROVIDER, t)}`,
      );
    } else if (mayCreateAgents && state.moderator && missingApiKey(state.moderator)) {
      out.push(
        t(
          "groupWizard.blockerModeratorKey",
          "Moderator: add an API key for {{provider}}, or choose a provider that needs none (for example Ollama).",
          { provider: providerLabel(state.moderator.provider || DEFAULT_PROVIDER) },
        ),
      );
    }
    // An explicitly-typed turn timeout must be a duration the backend can
    // parse — an unparseable one is silently treated as "wait indefinitely"
    // there, which is not what the user meant by typing it.
    if (state.humanTurnTimeout.trim() && !isValidIsoDuration(state.humanTurnTimeout)) {
      out.push(
        t("groupWizard.blockerTurnTimeout", "Set the human turn timeout to a number greater than zero, or clear it."),
      );
    }
  }
  return out;
}

/**
 * What the backend would refuse about the group this wizard is about to build.
 *
 * Computed from the same shape `handleCreate` sends — including the phases it
 * materializes when approvals are on, which switch off the preset role rule —
 * and checked BEFORE the first member agent is created. Checked after, as it
 * effectively was, the agents were already deployed when the 400 came back.
 */
function wizardSaveProblems(state: WizardState): GroupSaveProblem[] {
  const members = state.members.filter((m) => m.agentId || m.displayName);
  return groupSaveProblems(
    {
      members,
      phases:
        state.hitlEnabled && state.approvalPhases.length > 0
          ? applyApprovalPhases(getStylePhases(state.style, state.maxRounds), state.approvalPhases)
          : null,
      style: state.style,
      maxRounds: state.maxRounds,
    },
    (_member, index) => {
      const slot = members[index];
      return !!slot && needsAgentCreation(slot);
    },
  );
}

const INITIAL_STATE: WizardState = {
  name: "",
  description: "",
  style: "ROUND_TABLE",
  maxRounds: 2,
  members: [],
  moderator: null,
  hitlEnabled: false,
  hitl: DEFAULT_GROUP_HITL_CONFIG,
  approvalPhases: [],
  humanTurnTimeout: "",
  humanOnTimeout: "SKIP_TURN",
};

const STEPS = [
  { id: "template", icon: LayoutTemplate, labelKey: "groupWizard.stepTemplate", fallback: "Preset" },
  { id: "config", icon: Settings2, labelKey: "groupWizard.stepConfig", fallback: "Setup" },
  { id: "members", icon: Users, labelKey: "groupWizard.stepMembers", fallback: "Members" },
  { id: "review", icon: ClipboardCheck, labelKey: "groupWizard.stepReview", fallback: "Review" },
] as const;

/** Per-style "best for" line, shown on the style cards. */
const STYLE_BEST_FOR: Record<string, string> = {
  ROUND_TABLE: "Open brainstorming — every perspective on a question.",
  PEER_REVIEW: "Reviewing a draft or proposal from several angles.",
  DEVIL_ADVOCATE: "Stress-testing a plan before you commit to it.",
  DELPHI: "Forecasts and estimates where independent opinions should converge.",
  DEBATE: "Weighing a decision with two opposing sides.",
  TASK_FORCE: "Planning and carrying out multi-step work with assigned tasks.",
  NEGOTIATION: "Reaching agreement between parties with different interests.",
};

function styleBestFor(style: string, t: TFunction): string {
  const fallback = STYLE_BEST_FOR[style];
  return fallback ? t(`groupWizard.styleBestFor.${style}`, fallback) : "";
}

/** Style-specific accent colors */
const STYLE_COLORS: Record<DiscussionStyle, { bg: string; border: string; text: string; accent: string }> = {
  ROUND_TABLE: { bg: "bg-ochre-500/10", border: "border-ochre-500/30", text: "text-ochre-600 dark:text-ochre-400", accent: "bg-ochre-500" },
  PEER_REVIEW: { bg: "bg-teal-500/10", border: "border-teal-500/30", text: "text-teal-600 dark:text-teal-400", accent: "bg-teal-500" },
  DEVIL_ADVOCATE: { bg: "bg-rose-500/10", border: "border-rose-500/30", text: "text-rose-600 dark:text-rose-400", accent: "bg-rose-500" },
  DELPHI: { bg: "bg-violet-500/10", border: "border-violet-500/30", text: "text-violet-600 dark:text-violet-400", accent: "bg-violet-500" },
  DEBATE: { bg: "bg-indigo-500/10", border: "border-indigo-500/30", text: "text-indigo-600 dark:text-indigo-400", accent: "bg-indigo-500" },
  TASK_FORCE: { bg: "bg-orange-500/10", border: "border-orange-500/30", text: "text-orange-600 dark:text-orange-400", accent: "bg-orange-500" },
  NEGOTIATION: { bg: "bg-emerald-500/10", border: "border-emerald-500/30", text: "text-emerald-600 dark:text-emerald-400", accent: "bg-emerald-500" },
  CUSTOM: { bg: "bg-secondary/20", border: "border-border", text: "text-foreground", accent: "bg-muted-foreground" },
};

/* ================================================================
   Main Wizard Component
   ================================================================ */

export function GroupWizardPage() {
  const { t } = useTranslation();
  const [currentStep, setCurrentStep] = useState(0);
  const [state, setState] = useState<WizardState>(INITIAL_STATE);
  const [resultId, setResultId] = useState<string | null>(null);
  const [resultVersion, setResultVersion] = useState<number>(1);
  const [creationProgress, setCreationProgress] = useState<string | null>(null);
  const [isBatchCreating, setIsBatchCreating] = useState(false);

  const createMutation = useCreateGroup();
  const { deployMany } = useDeployWithGrants();
  // Gate progression on it here too: ConfigStep only renders the warning, and
  // this wizard provisions agents before saving.
  const availableStyles = useAvailableStyles();

  const isCreating = createMutation.isPending || isBatchCreating;
  const step = STEPS[currentStep];

  // Anything the user configured — prompts and API keys included — is lost on
  // reload or when leaving, until the group exists. `update`/`setState` always
  // produce a new object, so identity with the initial state is "untouched".
  const isDirty = state !== INITIAL_STATE && !resultId;
  const { requestLeave, dialog: leaveDialog } = useLeaveConfirm(isDirty);

  const update = useCallback(
    (patch: WizardUpdate) => setState((s) => ({ ...s, ...(typeof patch === "function" ? patch(s) : patch) })),
    [],
  );

  // A card's own "Create Agent" is still running: the final Create would
  // provision that slot a second time, since it has no agent id yet.
  const slotProvisioning = state.members.some((m) => m.creating) || !!state.moderator?.creating;
  // No going back while agents are being created. During the final Create its
  // click-time copy of the members would overwrite any edit (see handleCreate);
  // during a card's own create, picking a preset would replace the card its
  // agent is written back to, leaving that agent deployed with no card.
  const navigationLocked = isCreating || slotProvisioning;

  function selectTemplate(tmpl: GroupTemplate) {
    update({
      name: tmpl.name,
      description: tmpl.description,
      style: tmpl.style,
      maxRounds: tmpl.maxRounds,
      members: tmpl.roles.map((r, i) => createEmptySlot(i, r.displayName, r.role)),
      moderator: tmpl.moderatorSuggested ? createModeratorSlot() : null,
      approvalPhases: [],
    });
    setCurrentStep(1);
  }

  const mayCreateAgents = useCan("setup.guided");
  const blockers = step ? stepBlockers(step.id, state, availableStyles, t, mayCreateAgents) : [];
  const canProceed = blockers.length === 0;

  function handleNext() {
    if (!canProceed) return;
    if (currentStep < STEPS.length - 1) setCurrentStep(currentStep + 1);
  }

  function handleBack() {
    if (currentStep > 0) setCurrentStep(currentStep - 1);
  }

  async function handleCreate() {
    if (isCreating || slotProvisioning || wizardSaveProblems(state).length > 0) return;
    // The write-backs below use this click-time copy of the members. That is
    // safe only because nothing else can change them meanwhile: no card is
    // provisioning (checked above) and navigation is locked while isCreating,
    // and the review step renders no editors.
    setIsBatchCreating(true);
    const updatedMembers = [...state.members];
    let updatedModerator = state.moderator ? { ...state.moderator } : null;

    // Every exit that leaves agents behind must write them back into state.
    // Provisioning is not idempotent: a retry that does not know which slots
    // already have a deployed agent creates and deploys a second copy of each.
    const persistProgress = () =>
      setState((s) => ({ ...s, members: updatedMembers, moderator: updatedModerator }));
    const abort = (err: unknown) => {
      toast.error(t("groupWizard.agentCreateFailed", { error: getErrorMessage(err) }));
      setIsBatchCreating(false);
      setCreationProgress(null);
      persistProgress();
    };

    // --- Phase 1: Auto-create all uncreated "new" agents (and the moderator) ---
    // A few at a time rather than one after another. Every agent that WAS
    // created is written back before a failure is reported: provisioning is
    // not idempotent, so a retry must know which slots already have one.
    type Creation = { kind: "member"; slot: MemberSlot; index: number } | { kind: "moderator"; slot: MemberSlot };
    const creations: Creation[] = updatedMembers
      .map((slot, index): Creation => ({ kind: "member", slot, index }))
      .filter(({ slot }) => needsAgentCreation(slot));
    if (updatedModerator && needsAgentCreation(updatedModerator)) {
      creations.push({ kind: "moderator", slot: updatedModerator });
    }

    const failures = await mapWithConcurrency(creations, MEMBER_SETUP_CONCURRENCY, async (job) => {
      setCreationProgress(
        job.kind === "moderator"
          ? t("groupWizard.creatingModerator")
          : t("groupWizard.creatingSlot", { name: job.slot.displayName }),
      );
      try {
        const result = await setupAgent(
          job.kind === "moderator"
            ? buildSetupRequest(
                job.slot,
                `${state.name} — ${t("groupWizard.moderator")}`.trim(),
                job.slot.systemPrompt || defaultModeratorPrompt(t),
              )
            : buildSetupRequest(
                job.slot,
                `${state.name} — ${job.slot.displayName}`.trim(),
                job.slot.systemPrompt || defaultMemberPrompt(t, job.slot.displayName, job.slot.role ?? null),
              ),
        );
        const version = await resolveSetupVersion(result);
        const created = { agentId: result.agentId, created: true, pendingDeploy: { version } };
        if (job.kind === "moderator") updatedModerator = { ...updatedModerator!, ...created };
        else updatedMembers[job.index] = { ...updatedMembers[job.index]!, ...created };
        return null;
      } catch (err) {
        return err;
      }
    });
    const failed = failures.findIndex((f) => f !== null);
    if (failed >= 0) {
      abort(failures[failed]);
      return; // Stop on the first failure; the created ones are kept
    }

    // --- Phase 1b: Deploy every created-but-not-live agent, grants asked ONCE ---
    // (also the ones a previous attempt created and could not deploy).
    const toDeploy = [...updatedMembers, ...(updatedModerator ? [updatedModerator] : [])].filter(
      (m) => m.pendingDeploy && m.agentId,
    );
    if (toDeploy.length > 0) {
      setCreationProgress(t("groupWizard.deployingAgents", "Deploying the agents..."));
      const results = await deployMany({
        targets: toDeploy.map((m) => ({
          agentId: m.agentId,
          version: m.pendingDeploy!.version,
          agentName: m.displayName,
        })),
      });
      results.forEach((r) => showDeployWarning(r.outcome));
      const live = new Set(results.filter((r) => r.outcome.kind === "deployed").map((r) => r.target.agentId));
      const settle = (m: MemberSlot): MemberSlot =>
        live.has(m.agentId) ? { ...m, pendingDeploy: undefined } : m;
      for (let i = 0; i < updatedMembers.length; i++) updatedMembers[i] = settle(updatedMembers[i]!);
      if (updatedModerator) updatedModerator = settle(updatedModerator);
      setState((s) => ({ ...s, members: updatedMembers, moderator: updatedModerator }));

      const problem = describeUndeployed(
        results.filter((r) => r.outcome.kind !== "deployed"),
        t,
      );
      if (problem) {
        // Do not save a group whose members are not live, and do not call it done:
        // the agents exist, so say that and how to finish.
        toast.error(problem, { duration: 15000 });
        setIsBatchCreating(false);
        setCreationProgress(null);
        return;
      }
    }

    // Update state with created agents
    setState((s) => ({ ...s, members: updatedMembers, moderator: updatedModerator }));

    // --- Phase 2: Create the group ---
    setCreationProgress(t("groupWizard.creatingGroup"));
    const config: AgentGroupConfiguration = {
      name: state.name,
      description: state.description,
      members: updatedMembers
        .filter((m) => m.agentId || m.displayName)
        .map((m) => ({
          agentId: m.agentId,
          displayName: m.displayName,
          speakingOrder: m.speakingOrder,
          role: m.role,
          memberType: m.memberType,
        })),
      moderatorAgentId: updatedModerator?.agentId || null,
      style: state.style,
      maxRounds: state.maxRounds,
      // Materialize phases with per-phase approval flags only when HITL is on;
      // otherwise leave null so the backend expands the preset at runtime.
      phases:
        state.hitlEnabled && state.approvalPhases.length > 0
          ? applyApprovalPhases(getStylePhases(state.style, state.maxRounds), state.approvalPhases)
          : null,
      protocol: {
        agentTimeoutSeconds: DEFAULT_AGENT_TIMEOUT_SECONDS,
        onAgentFailure: "SKIP",
        maxRetries: 2,
        onMemberUnavailable: "SKIP",
      },
      hitlConfig: state.hitlEnabled
        ? {
            approvalTimeout: state.hitl.approvalTimeout?.trim() || null,
            timeoutPolicy: state.hitl.timeoutPolicy,
            // TASK granularity only applies to TASK_FORCE (the only style with an
            // EXECUTE phase); force PHASE elsewhere so it can't be inert-configured.
            granularity: state.style === "TASK_FORCE" ? state.hitl.granularity : "PHASE",
            onTaskRejection: state.hitl.onTaskRejection,
          }
        : undefined,
      // Only sent when a HUMAN member actually exists — an absent
      // humanMemberConfig on a group with no human members is the backend's own
      // "wait indefinitely" default, so there is nothing to configure otherwise.
      humanMemberConfig: updatedMembers.some((m) => m.memberType === "HUMAN")
        ? {
            turnTimeout: state.humanTurnTimeout.trim() || null,
            onTimeout: state.humanOnTimeout,
          }
        : undefined,
    };

    createMutation.mutate(config, {
      onSuccess: (data) => {
        toast.success(t("groupWizard.success"));
        // Parse the location URI to extract the actual group ID + version
        let id = "new";
        let version = 1;
        try {
          const location = (data as { location?: string })?.location;
          if (location) {
            const parsed = parseResourceUri(location);
            id = parsed.id;
            version = parsed.version;
          }
        } catch {
          // fallback — use raw data if parse fails
          id = typeof data === "string" ? data : (data as { id?: string })?.id ?? "new";
        }
        setResultId(id);
        setResultVersion(version);
        setIsBatchCreating(false);
        setCreationProgress(null);
      },
      onError: (err) => {
        // The backend's sentence, not a generic error: it names what it rejected,
        // and the agents above have already been created for this group.
        toast.error(getErrorMessage(err));
        setIsBatchCreating(false);
        setCreationProgress(null);
      },
    });
  }

  // ---- Success state ----
  if (resultId) {
    return (
      <div className="mx-auto max-w-2xl space-y-8">
        <div className="rounded-2xl border border-emerald-500/30 bg-card p-8 text-center shadow-lg">
          <div className="mx-auto mb-4 flex h-16 w-16 items-center justify-center rounded-full bg-emerald-500/10">
            <CheckCircle2 className="h-8 w-8 text-emerald-500" />
          </div>
          <h2 className="text-2xl font-bold text-foreground">
            {t("groupWizard.created")}
          </h2>
          <p className="mt-2 text-muted-foreground">
            {state.name} — {state.members.length} {t("groups.members")} · {styleLabel(state.style, t)}
          </p>

          <div className="mt-6 flex items-center justify-center gap-3">
            <Link
              to={`/manage/groups/${resultId}?version=${resultVersion}`}
              className="inline-flex items-center gap-2 rounded-lg bg-primary px-5 py-2.5 text-sm font-medium text-primary-foreground shadow-sm transition-all hover:bg-primary/90 hover:shadow-md active:scale-[0.98]"
            >
              {t("groupWizard.viewGroup")}
              <ExternalLink className="h-4 w-4" />
            </Link>
            <button
              onClick={() => {
                setState(INITIAL_STATE);
                setCurrentStep(0);
                setResultId(null);
                setResultVersion(1);
              }}
              className="inline-flex items-center gap-2 rounded-lg border border-border px-4 py-2.5 text-sm font-medium text-muted-foreground transition-colors hover:bg-secondary hover:text-foreground"
            >
              {t("groupWizard.createAnother")}
            </button>
          </div>
        </div>
      </div>
    );
  }

  const styleColors = STYLE_COLORS[state.style] || STYLE_COLORS.ROUND_TABLE;

  return (
    <div className="mx-auto max-w-3xl space-y-8">
      {/* Header */}
      <div className="space-y-2">
        <BackLink
          to="/manage/groups"
          label={t("groupWizard.backToGroups")}
          onNavigate={requestLeave}
        />
        <h1 className="flex items-center gap-3 text-3xl font-bold text-foreground">
          <div className="flex h-10 w-10 items-center justify-center rounded-xl bg-primary/10">
            <Wand2 className="h-5 w-5 text-primary" />
          </div>
          {t("groupWizard.title")}
        </h1>
        <p className="text-muted-foreground">
          {t("groupWizard.subtitle")}
        </p>
      </div>

      {/* Step progress */}
      <ol
        className="flex items-start gap-2"
        data-testid="group-wizard-steps"
        aria-label={t("groupWizard.stepsLabel", "Wizard progress")}
      >
        {STEPS.map((s, i) => {
          const Icon = s.icon;
          const isActive = i === currentStep;
          const isComplete = i < currentStep;
          const title = t(s.labelKey, s.fallback);
          return (
            <li
              key={s.id}
              className={cn("flex items-start gap-2", i < STEPS.length - 1 && "flex-1")}
            >
              <div className="flex flex-col items-center gap-1.5">
                <button
                  type="button"
                  onClick={() => i < currentStep && setCurrentStep(i)}
                  disabled={i > currentStep || navigationLocked}
                  aria-label={t("groupWizard.stepAria", "Step {{n}}: {{title}}", { n: i + 1, title })}
                  aria-current={isActive ? "step" : undefined}
                  data-testid={`group-wizard-step-${s.id}`}
                  className={cn(
                    "flex h-10 w-10 shrink-0 items-center justify-center rounded-full border-2 transition-all duration-300",
                    isActive &&
                      "border-primary bg-primary text-primary-foreground shadow-md shadow-primary/25 scale-110",
                    isComplete &&
                      "border-emerald-500 bg-emerald-500 text-white",
                    !isActive &&
                      !isComplete &&
                      "border-border bg-card text-muted-foreground",
                    navigationLocked && isComplete && "cursor-not-allowed opacity-50",
                  )}
                >
                  {isComplete ? (
                    <Check className="h-4 w-4" />
                  ) : (
                    <Icon className="h-4 w-4" />
                  )}
                </button>
                <span
                  aria-hidden="true"
                  className={cn(
                    "hidden text-xs sm:block",
                    isActive ? "font-medium text-foreground" : "text-muted-foreground",
                  )}
                >
                  {title}
                </span>
              </div>
              {i < STEPS.length - 1 && (
                <div
                  aria-hidden="true"
                  className={cn(
                    "mt-5 h-0.5 flex-1 rounded-full transition-colors duration-300",
                    isComplete ? "bg-emerald-500" : "bg-border",
                  )}
                />
              )}
            </li>
          );
        })}
      </ol>

      {/* Step content */}
      <div className="rounded-xl border bg-card p-6 shadow-sm">
        {step?.id === "template" && <TemplateStep onSelect={selectTemplate} onSkip={() => setCurrentStep(1)} />}
        {step?.id === "config" && <ConfigStep state={state} onChange={update} />}
        {step?.id === "members" && <MembersStep state={state} onChange={update} styleColors={styleColors} />}
        {step?.id === "review" && <ReviewStep state={state} />}
      </div>

      {/* Why Next is disabled — a disabled button alone never says what is missing. */}
      {step?.id !== "review" && blockers.length > 0 && (
        <div
          id="group-wizard-blockers"
          className="rounded-lg border border-warn-500/30 bg-warn-500/5 p-3"
          role="status"
          data-testid="group-wizard-blockers"
        >
          <p className="flex items-center gap-1.5 text-xs font-medium text-warn-600 dark:text-warn-400">
            <AlertTriangle className="h-3.5 w-3.5" aria-hidden="true" />
            {t("groupWizard.blockersTitle", "To continue:")}
          </p>
          <ul className="mt-1 list-disc space-y-0.5 ps-9 text-xs text-muted-foreground">
            {blockers.map((b) => (
              <li key={b}>{b}</li>
            ))}
          </ul>
        </div>
      )}

      {/* Navigation */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <button
          onClick={handleBack}
          disabled={currentStep === 0 || navigationLocked}
          className={cn(
            "inline-flex items-center gap-2 rounded-lg px-4 py-2.5 text-sm font-medium transition-colors disabled:cursor-not-allowed disabled:opacity-50",
            currentStep === 0
              ? "invisible"
              : "text-muted-foreground hover:bg-secondary hover:text-foreground",
          )}
          data-testid="group-wizard-back"
        >
          <ArrowLeft className="h-4 w-4 rtl:rotate-180" />
          {t("common.back", "Back")}
        </button>

        {step?.id !== "review" ? (
          <button
            onClick={handleNext}
            disabled={!canProceed}
            aria-describedby={!canProceed ? "group-wizard-blockers" : undefined}
            className="inline-flex items-center gap-2 rounded-lg bg-primary px-5 py-2.5 text-sm font-medium text-primary-foreground shadow-sm transition-all hover:bg-primary/90 hover:shadow-md disabled:cursor-not-allowed disabled:opacity-50 active:scale-[0.98]"
            data-testid="group-wizard-next"
          >
            {t("common.next", "Next")}
            <ArrowRight className="h-4 w-4 rtl:rotate-180" />
          </button>
        ) : (
          <button
            onClick={() => handleCreate()}
            disabled={isCreating || slotProvisioning || wizardSaveProblems(state).length > 0}
            className="inline-flex items-center gap-2 rounded-lg bg-primary px-5 py-2.5 text-sm font-medium text-primary-foreground shadow-sm transition-all hover:bg-primary/90 hover:shadow-md disabled:cursor-not-allowed disabled:opacity-50 active:scale-[0.98]"
            data-testid="group-wizard-create"
          >
            {isCreating ? (
              <>
                <RefreshCw className="h-4 w-4 animate-spin" />
                {creationProgress || t("groupWizard.createGroup")}
              </>
            ) : (
              <>
                <Rocket className="h-4 w-4" />
                {t("groupWizard.createGroup")}
              </>
            )}
          </button>
        )}
      </div>
      {leaveDialog}
    </div>
  );
}

/* ================================================================
   Step 1: Choose Template
   ================================================================ */

function TemplateStep({
  onSelect,
  onSkip,
}: {
  onSelect: (tmpl: GroupTemplate) => void;
  onSkip: () => void;
}) {
  const { t } = useTranslation();
  // Only templates whose style the backend supports — picking one the server
  // cannot run would fail at save, after every member agent was provisioned.
  const availableStyles = useAvailableStyles();
  const templates = getGroupTemplates(t).filter((tpl) =>
    availableStyles.includes(tpl.style),
  );

  return (
    <div>
      <h2 className="text-xl font-semibold text-foreground">
        {t("groupWizard.templateTitle")}
      </h2>
      <p className="mt-1 text-sm text-muted-foreground">
        {t("groupWizard.templateDesc")}
      </p>
      {/* Two template systems exist: these client-side starter presets, which
          pre-fill this wizard, and the packaged templates the server ships,
          which are instantiated by assigning existing agents to their roles. */}
      <p className="mt-2 text-xs text-muted-foreground" data-testid="presets-note">
        {t(
          "groupWizard.presetsNote",
          "These are starter presets that fill in this wizard. To use a packaged, pre-tuned discussion and assign your existing agents to its roles instead, see",
        )}{" "}
        <Link
          to="/manage/groups/templates"
          className="font-medium text-primary underline-offset-2 hover:underline"
        >
          {t("groupWizard.presetsLink", "Team templates")}
        </Link>
        .
      </p>

      <div className="mt-6 grid grid-cols-1 gap-4 sm:grid-cols-2" data-testid="template-grid">
        {templates.map((tmpl) => {
          const styleInfo = styleDisplay(tmpl.style, t);
          const roleChips = summarizeRoles(tmpl.roles.map((r) => r.role));
          return (
            <button
              key={tmpl.key}
              onClick={() => onSelect(tmpl)}
              className="group relative flex flex-col items-start gap-3 rounded-xl border-2 border-border p-5 text-start transition-all duration-200 hover:border-primary/40 hover:shadow-md"
              data-testid={`template-${tmpl.key}`}
            >
              <div className="flex items-center gap-3">
                <div className="flex h-12 w-12 items-center justify-center rounded-xl bg-primary/10 text-2xl">
                  {tmpl.icon}
                </div>
                <div>
                  <p className="text-sm font-semibold text-foreground">{tmpl.name}</p>
                  <p className="text-xs text-muted-foreground">
                    {styleInfo?.icon} {styleInfo?.label}
                  </p>
                </div>
              </div>
              <p className="text-xs text-muted-foreground leading-relaxed line-clamp-2">
                {tmpl.description}
              </p>
              <div className="flex flex-wrap gap-1.5">
                {/* Roles collapse to "Label ×n" and lose their enum spelling:
                    four "Forecasting" analysts are one chip, DEVIL_ADVOCATE
                    reads as words. */}
                {roleChips.slice(0, 4).map((r) => (
                  <Badge key={r.label} variant="secondary" className="text-[10px]">
                    {r.count > 1 ? `${r.label} ×${r.count}` : r.label}
                  </Badge>
                ))}
                {roleChips.length > 4 && (
                  <Badge variant="outline" className="text-[10px]">
                    +{roleChips.length - 4}
                  </Badge>
                )}
              </div>
            </button>
          );
        })}

        {/* Blank option */}
        <button
          onClick={onSkip}
          className="flex flex-col items-center justify-center gap-3 rounded-xl border-2 border-dashed border-border p-5 text-center transition-all duration-200 hover:border-primary/40 hover:shadow-md"
          data-testid="template-blank"
        >
          <div className="flex h-12 w-12 items-center justify-center rounded-xl bg-muted text-muted-foreground">
            <Plus className="h-6 w-6" />
          </div>
          <div>
            <p className="text-sm font-semibold text-foreground">
              {t("groupWizard.startBlank")}
            </p>
            <p className="text-xs text-muted-foreground mt-0.5">
              {t("groupWizard.blankDesc")}
            </p>
          </div>
        </button>
      </div>
    </div>
  );
}

/* ================================================================
   Step 2: Group Configuration
   ================================================================ */

function ConfigStep({
  state,
  onChange,
}: {
  state: WizardState;
  onChange: (patch: Partial<WizardState>) => void;
}) {
  const { t } = useTranslation();
  // What the backend actually supports. This wizard PROVISIONS AGENTS before it
  // saves the group, so letting an unsupported style through would burn real
  // agent creations on a save that then 400s — it is flagged and blocks Next
  // instead of being carried along.
  const availableStyles = useAvailableStyles();
  const styleSupported = isStyleSupported(state.style, availableStyles);
  const styleColor = STYLE_COLORS[state.style] ?? STYLE_COLORS.CUSTOM;
  // Rough call count: each member speaks once per round, plus one synthesis
  // call when there is a moderator. Phases such as a final synthesis or an
  // independent first pass shift it a little, so it is an estimate, not a quote.
  const estimatedCalls =
    state.members.length * state.maxRounds + (state.moderator ? 1 : 0);

  return (
    <div>
      <h2 className="text-xl font-semibold text-foreground">
        {t("groupWizard.configTitle")}
      </h2>
      <p className="mt-1 text-sm text-muted-foreground">
        {t("groupWizard.configDesc")}
      </p>

      <div className="mt-6 space-y-5">
        {/* Name */}
        <div>
          <label htmlFor="gw-name" className="mb-1.5 block text-sm font-medium text-foreground">
            {t("common.name", "Name")} *
          </label>
          <input
            id="gw-name"
            type="text"
            value={state.name}
            onChange={(e) => onChange({ name: e.target.value })}
            placeholder={t("groupWizard.namePlaceholder")}
            className="w-full rounded-lg border border-input bg-background px-3 py-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
            data-testid="gw-name"
            autoFocus
          />
        </div>

        {/* Description */}
        <div>
          <label htmlFor="gw-desc" className="mb-1.5 block text-sm font-medium text-foreground">
            {t("common.description", "Description")}
          </label>
          <textarea
            id="gw-desc"
            value={state.description}
            onChange={(e) => onChange({ description: e.target.value })}
            placeholder={t("groupWizard.descPlaceholder")}
            rows={2}
            className="w-full rounded-lg border border-input bg-background px-3 py-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring resize-y transition-shadow"
            data-testid="gw-description"
          />
        </div>

        {/* Discussion Style — visual cards */}
        <div>
          <span id="gw-style-label" className="mb-1.5 block text-sm font-medium text-foreground">
            {t("groups.discussionStyle", "Discussion Style")}
          </span>
          <div
            role="radiogroup"
            aria-labelledby="gw-style-label"
            className="grid grid-cols-2 sm:grid-cols-3 gap-2"
          >
            {availableStyles.filter((s) => s !== "CUSTOM").map((s) => {
              const info = styleDisplay(s, t);
              const colors = STYLE_COLORS[s] ?? STYLE_COLORS.CUSTOM;
              const selected = state.style === s;
              return (
                <button
                  key={s}
                  type="button"
                  role="radio"
                  aria-checked={selected}
                  onClick={() => onChange({ style: s, approvalPhases: [] })}
                  className={cn(
                    "group relative flex flex-col items-start rounded-lg border-2 p-3 text-start transition-all",
                    selected
                      ? `${colors.border} ${colors.bg} shadow-sm`
                      : "border-border hover:border-primary/30"
                  )}
                  data-testid={`gw-style-${s}`}
                >
                  <div className="flex items-center gap-2">
                    <span className="text-lg">{info?.icon}</span>
                    <span className={cn("text-xs font-semibold", selected ? colors.text : "text-foreground")}>{info?.label}</span>
                  </div>
                  <p className="mt-1 text-[10px] text-muted-foreground leading-snug line-clamp-3">
                    {styleBestFor(s, t)}
                  </p>
                  {selected && (
                    <div className={cn("absolute inset-e-1.5 top-1.5 flex h-5 w-5 items-center justify-center rounded-full text-white", colors.accent)}>
                      <Check className="h-3 w-3" />
                    </div>
                  )}
                </button>
              );
            })}
          </div>

          {/* The full flow of the chosen style — the cards only have room for
              what it is good for, not how it actually runs. */}
          {styleDisplay(state.style, t).flow && (
            <div
              className={cn("mt-2 rounded-lg border p-3", styleColor.border, styleColor.bg)}
              data-testid="gw-style-details"
            >
              <p className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                {t("groupWizard.howItRuns", "How it runs")}
              </p>
              <p className={cn("mt-0.5 text-xs font-medium", styleColor.text)}>
                {styleDisplay(state.style, t).flow}
              </p>
              <p className="mt-1 text-xs text-muted-foreground">
                {styleBestFor(state.style, t)}
              </p>
            </div>
          )}
        </div>

        {/* A template can preselect a style the running backend does not have —
            say so before any agent is provisioned for it. */}
        {!styleSupported && (
          <div
            className="flex items-start gap-2 rounded-lg border border-destructive/40 bg-destructive/5 p-3"
            data-testid="gw-unsupported-style"
          >
            <AlertTriangle className="h-4 w-4 text-destructive shrink-0 mt-0.5" />
            <p className="text-xs text-muted-foreground">
              {t(
                "groups.unsupportedStyle",
                "This server does not support {{style}}. Pick another framework to continue.",
                { style: styleDisplay(state.style, t).label },
              )}
            </p>
          </div>
        )}

        {/* Max Rounds */}
        <div>
          <label htmlFor="gw-rounds" className="mb-1.5 block text-sm font-medium text-foreground">
            {t("groups.maxRounds", "Max Rounds")}
          </label>
          <div className="flex items-center gap-3">
            <input
              id="gw-rounds"
              type="range"
              min={1}
              max={10}
              value={state.maxRounds}
              onChange={(e) => {
                const nr = parseInt(e.target.value);
                // Keep approval-point selections valid when the phase list changes.
                const validNames = new Set(getStylePhases(state.style, nr).map((p) => p.name));
                onChange({
                  maxRounds: nr,
                  approvalPhases: state.approvalPhases.filter((n) => validNames.has(n)),
                });
              }}
              aria-describedby="gw-rounds-hint"
              className="flex-1 accent-primary"
            />
            <span className="w-8 text-center text-sm font-bold text-foreground">{state.maxRounds}</span>
          </div>
          <p id="gw-rounds-hint" className="mt-1.5 text-xs text-muted-foreground" data-testid="gw-rounds-hint">
            {t(
              "groupWizard.roundsExplain",
              "One round is every member speaking once. More rounds let members respond to each other, but every extra round adds LLM calls and cost.",
            )}
            {state.members.length > 0 && (
              <>
                {" "}
                {state.moderator
                  ? t(
                      "groupWizard.roundsEstimateModerator",
                      "Estimated: about {{calls}} LLM calls per discussion ({{members}} members × {{rounds}} rounds + 1 moderator).",
                      { calls: estimatedCalls, members: state.members.length, rounds: state.maxRounds },
                    )
                  : t(
                      "groupWizard.roundsEstimate",
                      "Estimated: about {{calls}} LLM calls per discussion ({{members}} members × {{rounds}} rounds).",
                      { calls: estimatedCalls, members: state.members.length, rounds: state.maxRounds },
                    )}
              </>
            )}
          </p>
        </div>

        {/* Human-in-the-Loop approval */}
        <HitlWizardSection state={state} onChange={onChange} />
      </div>
    </div>
  );
}

/* ================================================================
   Human-in-the-Loop configuration (part of Step 2)
   ================================================================ */

function HitlWizardSection({
  state,
  onChange,
}: {
  state: WizardState;
  onChange: (patch: Partial<WizardState>) => void;
}) {
  const { t } = useTranslation();
  const phases = useMemo(
    () => getStylePhases(state.style, state.maxRounds),
    [state.style, state.maxRounds],
  );
  const hitl = state.hitl;
  const patchHitl = (u: Partial<GroupHitlConfig>) => onChange({ hitl: { ...hitl, ...u } });

  function toggleEnabled() {
    if (state.hitlEnabled) {
      onChange({ hitlEnabled: false, approvalPhases: [] });
      return;
    }
    // Sensible default gate: approve the plan before execution (TASK_FORCE),
    // else approve the final synthesis.
    const defaultPhase =
      state.style === "TASK_FORCE"
        ? phases.find((p) => p.type === "EXECUTE")?.name
        : phases.find((p) => p.type === "SYNTHESIS")?.name;
    onChange({
      hitlEnabled: true,
      approvalPhases: defaultPhase ? [defaultPhase] : [],
    });
  }

  function togglePhase(name: string) {
    const set = new Set(state.approvalPhases);
    if (set.has(name)) set.delete(name);
    else set.add(name);
    onChange({ approvalPhases: [...set] });
  }

  const finiteTimeout = requiresApprovalTimeout(hitl.timeoutPolicy);
  const timeoutInvalid =
    finiteTimeout && (!hitl.approvalTimeout || !isValidIsoDuration(hitl.approvalTimeout));

  return (
    <div className="rounded-xl border border-border bg-secondary/10 p-4">
      {/* Header + master toggle */}
      <label className="flex items-start gap-3 cursor-pointer" htmlFor="gw-hitl-enable">
        <input
          id="gw-hitl-enable"
          type="checkbox"
          checked={state.hitlEnabled}
          onChange={toggleEnabled}
          className="mt-0.5 h-4 w-4 rounded border-input accent-primary"
          data-testid="gw-hitl-enable"
        />
        <span className="min-w-0 flex-1">
          <span className="flex items-center gap-1.5 text-sm font-medium text-foreground">
            <Hand className="h-4 w-4 text-warn-500" aria-hidden="true" />
            {t("groupWizard.hitlTitle", "Require human approval")}
          </span>
          <span className="mt-0.5 block text-xs text-muted-foreground">
            {t("groupWizard.hitlDesc", "Pause the discussion at chosen phases and wait for a human decision before continuing.")}
          </span>
        </span>
      </label>

      {state.hitlEnabled && (
        <div className="mt-4 space-y-4 ps-7">
          {/* Approval points */}
          <div>
            <p className="mb-1.5 text-xs font-medium text-foreground">
              {t("groupWizard.hitlApprovalPoints", "Pause for approval at")}
            </p>
            {phases.length === 0 ? (
              <p className="text-xs text-muted-foreground">
                {t("groupWizard.hitlNoPhases", "This style has no preset phases to gate.")}
              </p>
            ) : (
              <div className="space-y-1.5" data-testid="gw-hitl-phases">
                {phases.map((p, i) => (
                  <label
                    key={p.name}
                    className="flex items-center gap-2 rounded-md border border-border bg-background px-3 py-1.5 text-sm"
                  >
                    <input
                      type="checkbox"
                      checked={state.approvalPhases.includes(p.name)}
                      onChange={() => togglePhase(p.name)}
                      className="h-3.5 w-3.5 rounded border-input accent-primary"
                      data-testid={`gw-hitl-phase-${i}`}
                    />
                    <span className="flex-1 text-foreground">{p.name}</span>
                    <Badge variant="outline" className="text-[10px]">{p.type}</Badge>
                  </label>
                ))}
              </div>
            )}
            {state.approvalPhases.length === 0 && phases.length > 0 && (
              <p className="mt-1.5 flex items-center gap-1 text-xs text-warn-500">
                <AlertTriangle className="h-3 w-3" aria-hidden="true" />
                {t("groupWizard.hitlNoApprovalPoints", "Select at least one phase, or the discussion will never pause.")}
              </p>
            )}
          </div>

          {/* Timeout policy */}
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div>
              <label htmlFor="gw-hitl-policy" className="mb-1 block text-xs font-medium text-foreground">
                {t("groupWizard.hitlTimeoutPolicy", "If no decision in time")}
              </label>
              <select
                id="gw-hitl-policy"
                value={hitl.timeoutPolicy ?? "WAIT_INDEFINITELY"}
                onChange={(e) => {
                  const policy = e.target.value as GroupHitlConfig["timeoutPolicy"];
                  const updates: Partial<GroupHitlConfig> = { timeoutPolicy: policy };
                  // Seed a valid default when switching to a finite policy (which
                  // requires a positive timeout) so the config isn't left invalid —
                  // mirrors the agent-level HITL editor.
                  if (
                    requiresApprovalTimeout(policy) &&
                    !(hitl.approvalTimeout && isValidIsoDuration(hitl.approvalTimeout))
                  ) {
                    updates.approvalTimeout = "PT15M";
                  }
                  patchHitl(updates);
                }}
                className="w-full appearance-none rounded-lg border border-input bg-background px-3 py-2 pe-8 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                data-testid="gw-hitl-policy"
              >
                <option value="WAIT_INDEFINITELY">{t("hitl.timeoutWaitIndefinitely", "Wait Indefinitely")}</option>
                <option value="AUTO_APPROVE">{t("hitl.timeoutAutoApprove", "Auto-Approve")}</option>
                <option value="AUTO_REJECT">{t("hitl.timeoutAutoReject", "Auto-Reject")}</option>
                <option value="ABORT">{t("hitl.timeoutAbort", "Abort")}</option>
              </select>
            </div>

            {/* Approval timeout (only when a finite policy is chosen) */}
            {finiteTimeout && (
              <div>
                <label htmlFor="gw-hitl-timeout" className="mb-1 block text-xs font-medium text-foreground">
                  {t("groupWizard.hitlApprovalTimeout", "Approval timeout")}
                </label>
                <input
                  id="gw-hitl-timeout"
                  type="text"
                  value={hitl.approvalTimeout ?? ""}
                  onChange={(e) => patchHitl({ approvalTimeout: e.target.value || null })}
                  placeholder="PT15M"
                  className={cn(
                    "w-full rounded-lg border bg-background px-3 py-2 text-sm font-mono text-foreground focus:outline-none focus:ring-2 focus:ring-ring",
                    timeoutInvalid ? "border-destructive" : "border-input",
                  )}
                  data-testid="gw-hitl-timeout"
                  aria-invalid={timeoutInvalid}
                />
                <p className={cn("mt-1 text-[10px]", timeoutInvalid ? "text-destructive" : "text-muted-foreground")}>
                  {timeoutInvalid
                    ? t("groupWizard.hitlTimeoutInvalid", "Enter a positive ISO-8601 duration, e.g. PT15M or PT1H30M.")
                    : t("groupWizard.hitlTimeoutHint", "ISO-8601 duration, e.g. PT30S, PT15M, PT2H.")}
                </p>
              </div>
            )}
          </div>

          {/* Granularity + task-rejection — only meaningful for TASK_FORCE, which
              is the only style with a task-bearing (EXECUTE) phase. */}
          {state.style === "TASK_FORCE" && (
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div>
              <label htmlFor="gw-hitl-granularity" className="mb-1 block text-xs font-medium text-foreground">
                {t("groupWizard.hitlGranularity", "Approval granularity")}
              </label>
              <select
                id="gw-hitl-granularity"
                value={hitl.granularity ?? "PHASE"}
                onChange={(e) => patchHitl({ granularity: e.target.value as GroupHitlConfig["granularity"] })}
                className="w-full appearance-none rounded-lg border border-input bg-background px-3 py-2 pe-8 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                data-testid="gw-hitl-granularity"
              >
                <option value="PHASE">{t("hitl.granularityPhase", "Phase")}</option>
                <option value="TASK">{t("hitl.granularityTask", "Task")}</option>
              </select>
              <p className="mt-1 text-[10px] text-muted-foreground">
                {t("groupWizard.hitlGranularityHint", "Task-level approval applies to TASK_FORCE execution — approve or reject each task individually.")}
              </p>
            </div>

            {hitl.granularity === "TASK" && (
              <div>
                <label htmlFor="gw-hitl-rejection" className="mb-1 block text-xs font-medium text-foreground">
                  {t("groupWizard.hitlOnTaskRejection", "When a task is rejected")}
                </label>
                <select
                  id="gw-hitl-rejection"
                  value={hitl.onTaskRejection ?? "FAIL"}
                  onChange={(e) => patchHitl({ onTaskRejection: e.target.value as GroupHitlConfig["onTaskRejection"] })}
                  className="w-full appearance-none rounded-lg border border-input bg-background px-3 py-2 pe-8 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                  data-testid="gw-hitl-rejection"
                >
                  <option value="FAIL">{t("hitl.rejectionFail", "Fail the task")}</option>
                  <option value="RETRY">{t("hitl.rejectionRetry", "Retry the task")}</option>
                </select>
              </div>
            )}
          </div>
          )}

          {/* Pin note */}
          {state.approvalPhases.length > 0 && (
            <p className="text-[10px] text-muted-foreground">
              {t("groupWizard.hitlPinNote", "Enabling approval points fixes this team's discussion phases ({{granularity}} granularity).", { granularity: granularityLabel(t, state.style === "TASK_FORCE" ? hitl.granularity : "PHASE") })}
            </p>
          )}
        </div>
      )}
    </div>
  );
}

/* ================================================================
   Step 3: Members — Card-based with per-slot Create New / Existing
   ================================================================ */

function MembersStep({
  state,
  onChange,
  styleColors,
}: {
  state: WizardState;
  onChange: (update: WizardUpdate) => void;
  styleColors: typeof STYLE_COLORS[DiscussionStyle];
}) {
  const { t } = useTranslation();
  const { data: agentDescriptors, refetch: refetchAgents } = useAgentDescriptors(100);
  const agents = agentDescriptors ? groupAgentsByName(agentDescriptors) : [];
  const { deploy } = useDeployWithGrants();
  // Provisioning a new agent ends in the admin-only setup endpoint. The cards
  // disable their create buttons too; this keeps the callbacks honest.
  const mayCreateAgents = useCan("setup.guided");

  // Every member and moderator write goes through the current state, keyed by
  // slot id: the agent creations below write back after awaiting the server,
  // by when other cards may have been created, edited or removed.
  function addMember() {
    // Built outside the updater: `nextSlotId` must not run inside one.
    const slot = createEmptySlot(state.members.length);
    onChange((s) => ({ members: [...s.members, slot] }));
  }

  function removeMember(id: string) {
    onChange((s) => ({ members: s.members.filter((m) => m.id !== id) }));
  }

  function updateMember(id: string, updates: Partial<MemberSlot>) {
    onChange((s) => ({ members: s.members.map((m) => (m.id === id ? { ...m, ...updates } : m)) }));
  }

  function updateModerator(updates: Partial<MemberSlot>) {
    onChange((s) => ({ moderator: s.moderator && { ...s.moderator, ...updates } }));
  }

  async function createAgentForSlot(id: string) {
    const slot = state.members.find((m) => m.id === id);
    if (!mayCreateAgents || !slot || slot.creating || !slot.displayName.trim() || missingApiKey(slot) || slotLlmProblem(slot)) return;

    updateMember(id, { creating: true });

    const req = buildSetupRequest(
      slot,
      `${state.name} — ${slot.displayName}`.trim(),
      slot.systemPrompt || defaultMemberPrompt(t, slot.displayName, slot.role ?? null),
    );

    // Known once the agent exists, so a failure AFTER that still records it.
    let created: { agentId: string; version: number } | null = null;
    try {
      const result = await setupAgent(req);
      created = { agentId: result.agentId, version: await resolveSetupVersion(result) };
      // Through the grant flow: a new agent is on no vault key's grant yet.
      const options = { agentId: created.agentId, agentName: slot.displayName, version: created.version };
      const outcome = await deploy(options);
      updateMember(id, {
        agentId: created.agentId,
        created: true,
        creating: false,
        // Not live? The final Create deploys it again rather than forgetting it.
        pendingDeploy: outcome.kind === "deployed" ? undefined : { version: created.version },
      });
      if (outcome.kind === "deployed") {
        toast.success(t("groupWizard.agentCreated", { name: slot.displayName }));
        showDeployWarning(outcome);
      } else {
        reportDeployOutcome(outcome, options, t);
      }
    } catch (err) {
      updateMember(
        id,
        created
          ? { agentId: created.agentId, created: true, creating: false, pendingDeploy: { version: created.version } }
          : { creating: false },
      );
      toast.error(t("groupWizard.agentCreateFailed", { error: getErrorMessage(err) }));
    }
  }

  async function createModeratorAgent() {
    const mod = state.moderator;
    if (!mayCreateAgents || !mod || mod.creating || missingApiKey(mod) || slotLlmProblem(mod)) return;

    updateModerator({ creating: true });

    const req = buildSetupRequest(
      mod,
      `${state.name} — ${t("groupWizard.moderator")}`.trim(),
      mod.systemPrompt || defaultModeratorPrompt(t),
    );

    let created: { agentId: string; version: number } | null = null;
    try {
      const result = await setupAgent(req);
      created = { agentId: result.agentId, version: await resolveSetupVersion(result) };
      const options = { agentId: created.agentId, agentName: mod.displayName, version: created.version };
      const outcome = await deploy(options);
      updateModerator({
        agentId: created.agentId,
        created: true,
        creating: false,
        pendingDeploy: outcome.kind === "deployed" ? undefined : { version: created.version },
      });
      if (outcome.kind === "deployed") {
        toast.success(t("groupWizard.moderatorCreated"));
        showDeployWarning(outcome);
      } else {
        reportDeployOutcome(outcome, options, t);
      }
    } catch (err) {
      updateModerator(
        created
          ? { agentId: created.agentId, created: true, creating: false, pendingDeploy: { version: created.version } }
          : { creating: false },
      );
      toast.error(t("groupWizard.agentCreateFailed", { error: getErrorMessage(err) }));
    }
  }

  /**
   * Copy one provider/model/key/URL onto every advisor that is still to be
   * created — all four together, so no old URL survives beside a new key.
   */
  function applyToAllNew(llm: Pick<MemberSlot, "provider" | "model" | "apiKey" | "baseUrl">) {
    onChange((s) => ({
      members: s.members.map((m) => (needsAgentCreation(m) ? { ...m, ...llm } : m)),
      moderator: s.moderator && needsAgentCreation(s.moderator) ? { ...s.moderator, ...llm } : s.moderator,
    }));
  }

  return (
    <div>
      <div className="flex items-center justify-between mb-1">
        <h2 className="text-xl font-semibold text-foreground">
          {t("groupWizard.membersTitle")}
        </h2>
        <div className="flex items-center gap-2">
          <button
            onClick={() => refetchAgents()}
            className="inline-flex items-center gap-1 rounded-md px-2 py-1 text-xs text-muted-foreground hover:bg-secondary hover:text-foreground transition-colors"
            title={t("groupWizard.refreshAgents")}
          >
            <RefreshCw className="h-3 w-3" />
          </button>
          <Badge variant="secondary" className="text-xs">
            {agents.length} {t("groupWizard.existingAgents")}
          </Badge>
        </div>
      </div>
      <p className="text-sm text-muted-foreground mb-4">
        {t("groupWizard.membersDesc")}
      </p>

      {/* One provider/key for every advisor still to be created, instead of
          typing the same key into each card. */}
      {mayCreateAgents &&
        (state.members.some(needsAgentCreation) ||
          (state.moderator && needsAgentCreation(state.moderator))) && (
        <BulkLlmDefaults onApply={applyToAllNew} />
      )}

      {/* Member Cards */}
      <div className="space-y-3 max-h-[500px] overflow-y-auto pe-1">
        {state.members.map((member, idx) => (
          <MemberCard
            key={member.id}
            member={member}
            index={idx}
            // An agent seated in another slot is not offered again: both seats
            // would share one member conversation, and EDDI 6.6 refuses the save.
            agents={optionsOfferedTo(agents, state.members, idx)}
            takenIds={idsTakenByOtherMembers(state.members, idx)}
            styleColors={styleColors}
            onUpdate={(updates) => updateMember(member.id, updates)}
            onRemove={() => removeMember(member.id)}
            onCreateAgent={() => createAgentForSlot(member.id)}
            t={t}
          />
        ))}
      </div>

      {/* Add member button */}
      <button
        onClick={addMember}
        className="flex w-full items-center justify-center gap-2 rounded-lg border-2 border-dashed border-border p-3 mt-3 text-sm font-medium text-muted-foreground hover:border-primary/40 hover:text-primary transition-colors"
        data-testid="gw-add-member"
      >
        <Plus className="h-4 w-4" />
        {t("groupWizard.addMember")}
      </button>

      {/* Moderator Section */}
      <div className={cn("mt-5 rounded-xl border-2 p-4", styleColors.border, styleColors.bg)}>
        <div className="flex items-center justify-between mb-2">
          <div className="flex items-center gap-2">
            <Star className="h-4 w-4 text-primary" />
            <span className="text-sm font-semibold text-foreground">
              {t("groupWizard.moderator")}
            </span>
            <span className="text-xs text-muted-foreground">
              {t("groupWizard.moderatorHint")}
            </span>
          </div>
          {!state.moderator ? (
            <button
              onClick={() => onChange({ moderator: createModeratorSlot() })}
              data-testid="gw-add-moderator"
              className="inline-flex items-center gap-1 rounded-md bg-primary/10 px-2.5 py-1 text-xs font-medium text-primary hover:bg-primary/20 transition-colors"
            >
              <UserPlus className="h-3 w-3" />
              {t("groupWizard.addModerator")}
            </button>
          ) : (
            <button
              onClick={() => onChange({ moderator: null })}
              // Removed mid-create, its agent would be left deployed with nothing pointing at it.
              disabled={state.moderator.creating}
              className="rounded-md p-1 text-muted-foreground hover:text-destructive hover:bg-destructive/10 transition-colors disabled:cursor-not-allowed disabled:opacity-50"
              title={t("groupWizard.removeModerator")}
              data-testid="gw-remove-moderator"
            >
              <Trash2 className="h-3.5 w-3.5" />
            </button>
          )}
        </div>

        {state.moderator && (
          <ModeratorCard
            moderator={state.moderator}
            agents={agents}
            onChange={updateModerator}
            onCreateAgent={createModeratorAgent}
            t={t}
          />
        )}
      </div>

      {/* Member count indicator */}
      {state.members.length < 2 && (
        <p className="mt-3 text-xs text-warn-500 font-medium flex items-center gap-1.5">
          <AlertTriangle className="h-3.5 w-3.5" />
          {t("groupWizard.needMembers")}
        </p>
      )}

      {/* HUMAN member turn settings (I6) — only relevant once a HUMAN member exists. */}
      {state.members.some((m) => m.memberType === "HUMAN") && (
        <div className="mt-4 rounded-xl border border-primary/30 bg-primary/5 p-4" data-testid="human-turn-settings">
          <h3 className="flex items-center gap-1.5 text-xs font-semibold uppercase tracking-wider text-muted-foreground">
            <UserCheck className="h-3.5 w-3.5" />
            {t("groupWizard.humanTurnSettingsTitle", "Human member turn settings")}
          </h3>
          <p className="mt-1 text-xs text-muted-foreground">
            {t(
              "groupWizard.humanTurnSettingsHint",
              "The discussion pauses and waits when it's a human member's turn to speak. Choose what happens if they don't respond in time.",
            )}
          </p>
          <p className="mt-1 text-xs text-muted-foreground" data-testid="human-shared-discussion-hint">
            {t(
              "groupWizard.humanSharedDiscussionHint",
              "When a human member other than the person who starts the discussion takes part, the agents do not use the starter's personal document library, personal memories or linked accounts there. Files shared into the discussion and team memories still work. The same applies when the team names somebody else to decide a tied vote or to answer the facilitator's escalations.",
            )}
          </p>
          <div className="mt-3 grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div>
              <span className="mb-1 flex items-center gap-1 text-xs font-medium text-muted-foreground">
                <Clock className="h-3 w-3" />
                {t("groupWizard.humanTurnTimeoutLabel", "Turn timeout")}
              </span>
              {/* Number + unit; the ISO-8601 string is an implementation detail
                  the picker writes for the user. */}
              <DurationField
                value={state.humanTurnTimeout}
                onChange={(iso) => onChange({ humanTurnTimeout: iso })}
                label={t("groupWizard.humanTurnTimeoutLabel", "Turn timeout")}
                invalid={!!state.humanTurnTimeout.trim() && !isValidIsoDuration(state.humanTurnTimeout)}
                testId="human-turn-timeout-input"
              />
              {state.humanTurnTimeout.trim() && !isValidIsoDuration(state.humanTurnTimeout) ? (
                <p className="mt-1 text-[11px] text-destructive">
                  {t("groupWizard.humanTurnTimeoutInvalid", "Enter a number greater than zero.")}
                </p>
              ) : (
                <p className="mt-1 text-[11px] text-muted-foreground">
                  {t("groupWizard.humanTurnTimeoutPlaceholder", "Leave empty to wait indefinitely.")}
                </p>
              )}
            </div>
            <div>
              <label htmlFor="gw-human-on-timeout" className="mb-1 block text-xs font-medium text-muted-foreground">
                {t("groupWizard.humanOnTimeoutLabel", "On timeout")}
              </label>
              <select
                id="gw-human-on-timeout"
                value={state.humanOnTimeout}
                onChange={(e) => onChange({ humanOnTimeout: e.target.value as OnHumanTimeout })}
                disabled={!state.humanTurnTimeout.trim()}
                className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm focus:outline-none focus:ring-2 focus:ring-ring disabled:opacity-50"
                data-testid="human-on-timeout-select"
              >
                <option value="SKIP_TURN">
                  {t("groupWizard.humanOnTimeoutSkip", "Skip their turn and continue")}
                </option>
                <option value="ABORT">
                  {t("groupWizard.humanOnTimeoutAbort", "Abort the discussion")}
                </option>
              </select>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

/* ================================================================
   Bulk provider / key for new agents
   ================================================================ */

function BulkLlmDefaults({
  onApply,
}: {
  onApply: (llm: Pick<MemberSlot, "provider" | "model" | "apiKey" | "baseUrl">) => void;
}) {
  const { t } = useTranslation();
  const id = useId();
  const [provider, setProvider] = useState(DEFAULT_PROVIDER);
  const [model, setModel] = useState("");
  const [apiKey, setApiKey] = useState("");
  const [baseUrl, setBaseUrl] = useState("");
  const needsKey = providerNeedsKey(provider);
  const optionalKey = acceptsOptionalApiKey(provider);
  const problem = llmSetupProblem(provider, model, baseUrl);
  // Nothing is flagged as missing here before it was applied: the required marks
  // and the disabled button say it. Only a value that is wrong gets a message.
  const bulkEndpoint = (
    <LlmEndpointFields
      idPrefix="gw-bulk"
      provider={provider}
      baseUrl={baseUrl}
      onBaseUrlChange={(url, moved) => {
        setBaseUrl(url);
        if (moved) setApiKey("");
      }}
      error={problem === "baseUrlInvalid" ? llmProblemMessage(problem, provider, t) : undefined}
      errorClassName={LLM_ERROR_CLASS}
      inputClassName="py-1.5 text-xs"
    />
  );

  return (
    <div
      className="mb-4 space-y-2 rounded-xl border border-border bg-secondary/10 p-3"
      data-testid="gw-bulk-defaults"
    >
      <p className="text-xs font-semibold text-foreground">
        {t("groupWizard.bulkTitle", "Same provider and key for all new agents")}
      </p>
      <p className="text-[11px] text-muted-foreground">
        {t(
          "groupWizard.bulkHint",
          "Every new agent needs an LLM provider and, for most providers, an API key. Fill it in once here and apply it to all of them; you can still change a single agent afterwards.",
        )}
      </p>
      <div className={cn("grid grid-cols-1 gap-2", teamEndpointKind(provider) !== "required" && "sm:grid-cols-2")}>
        <div>
          <label htmlFor={`${id}-provider`} className="mb-1 block text-xs font-medium text-muted-foreground">
            {t("groupWizard.provider")}
          </label>
          <ProviderSelect
            id={`${id}-provider`}
            value={provider}
            onChange={(next) => {
              setProvider(next);
              setModel("");
              setApiKey("");
              setBaseUrl("");
            }}
            include={isProvisionableBySetup}
            testId="gw-bulk-provider"
            className="w-full rounded-lg border border-input bg-background px-3 py-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
        </div>
        {teamEndpointKind(provider) === "required" && bulkEndpoint}
        <div>
          <label htmlFor={`${id}-model`} className="mb-1 block text-xs font-medium text-muted-foreground">
            {t("groupWizard.model")}
            {provider === SELF_HOSTED_PROVIDER_ID && <span className="text-destructive"> *</span>}
          </label>
          <input
            id={`${id}-model`}
            value={model}
            onChange={(e) => setModel(e.target.value)}
            placeholder={`e.g. ${exampleModel(provider)}`}
            data-testid="gw-bulk-model"
            aria-required={provider === SELF_HOSTED_PROVIDER_ID || undefined}
            className="w-full rounded-lg border border-input bg-background px-3 py-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
        </div>
      </div>
      {teamEndpointKind(provider) !== "required" && bulkEndpoint}
      {(needsKey || optionalKey) && (
        <div>
          <label className="mb-1 block text-xs font-medium text-muted-foreground">
            {t("groupWizard.apiKey")}
            {optionalKey && <span className="font-normal"> ({t("llmProviders.optional", "optional")})</span>}
          </label>
          <SecretKeyPicker
            value={apiKey}
            onChange={setApiKey}
            placeholder={t("groupWizard.apiKeyPlaceholder")}
            testId="gw-bulk-apikey"
            ariaLabel={t("groupWizard.apiKey")}
          />
        </div>
      )}
      <button
        type="button"
        onClick={() =>
          onApply({
            provider,
            model,
            apiKey: takesApiKey(provider) ? apiKey : "",
            baseUrl: requestBaseUrl(provider, baseUrl) ?? "",
          })
        }
        disabled={(needsKey && !apiKey.trim()) || problem !== null}
        className="inline-flex items-center gap-1.5 rounded-lg bg-primary/10 px-3 py-1.5 text-xs font-medium text-primary transition-colors hover:bg-primary/20 disabled:cursor-not-allowed disabled:opacity-50"
        data-testid="gw-bulk-apply"
      >
        <Wand2 className="h-3 w-3" aria-hidden="true" />
        {t("groupWizard.bulkApply", "Apply to all new agents")}
      </button>
    </div>
  );
}

/* ================================================================
   Member Card Component
   ================================================================ */

function MemberCard({
  member,
  index,
  agents,
  styleColors,
  onUpdate,
  onRemove,
  onCreateAgent,
  takenIds,
  t,
}: {
  member: MemberSlot;
  index: number;
  agents: { id: string; name: string }[];
  /** Ids other slots already hold — keyed by id whatever the member type. */
  takenIds?: Set<string>;
  styleColors: typeof STYLE_COLORS[DiscussionStyle];
  onUpdate: (updates: Partial<MemberSlot>) => void;
  onRemove: () => void;
  onCreateAgent: () => void;
  t: ReturnType<typeof useTranslation>["t"];
}) {
  const mayCreateAgents = useCan("setup.guided");
  const provider = member.provider || DEFAULT_PROVIDER;
  const needsKey = providerNeedsKey(provider);
  const optionalKey = acceptsOptionalApiKey(provider);
  const keyMissing = missingApiKey(member);
  const problem = slotLlmProblem(member);
  const endpoint = (
    <LlmEndpointFields
      idPrefix={`gw-member-${index}`}
      provider={provider}
      baseUrl={member.baseUrl}
      onBaseUrlChange={(baseUrl, moved) => onUpdate(moved ? { baseUrl, apiKey: "" } : { baseUrl })}
      error={problem && problem !== "model" ? llmProblemMessage(problem, provider, t) : undefined}
      errorClassName={LLM_ERROR_CLASS}
      inputClassName="py-1.5 text-xs"
    />
  );
  const id = useId();

  /**
   * Switching a member's type must clear its identity. `agentId` means a
   * DIFFERENT thing per type — a deployed agent, a nested group's config id, or
   * a human's principal id — so carrying it across a switch would submit, say,
   * an agent id as somebody's login. `created`/`creating` belong to the
   * agent-creation flow; leaving `created` true additionally suppressed the
   * whole card body, hiding the principal-id input a HUMAN member needs.
   */
  const selectMemberType = (memberType: NonNullable<MemberSlot["memberType"]>) => {
    if (member.memberType === memberType) return;
    onUpdate({
      memberType,
      agentId: "",
      created: false,
      creating: false,
      // Only AGENT can be created from here; GROUP and HUMAN are always a
      // reference to something that already exists. See `needsAgentCreation`.
      mode: memberType === "AGENT" ? "new" : "existing",
    });
  };

  return (
    <div
      className={cn(
        "rounded-xl border bg-card overflow-hidden transition-all",
        member.created
          ? "border-emerald-500/40"
          : member.mode === "new"
            ? styleColors.border
            : "border-border",
      )}
      data-testid={`member-card-${index}`}
    >
      {/* Card header */}
      <div className="flex items-center gap-3 px-4 py-3 bg-secondary/20">
        <div
          className={cn(
            "flex h-9 w-9 shrink-0 items-center justify-center rounded-full text-xs font-bold text-white shadow-sm",
            member.created ? "bg-emerald-500" : hashColor(member.agentId || String(index))
          )}
        >
          {member.created ? <Check className="h-4 w-4" /> : getInitials(member.displayName || "?")}
        </div>

        <div className="flex-1 min-w-0 space-y-1">
          <div className={cn(
            "flex items-center gap-1.5 rounded-md border px-2 py-0.5 transition-colors",
            member.displayName.trim()
              ? "border-border/60 focus-within:border-primary/50"
              : "border-warn-500/50 bg-warn-500/5"
          )}>
            <Pencil className="h-3 w-3 shrink-0 text-muted-foreground/50" />
            <input
              value={member.displayName}
              onChange={(e) => onUpdate({ displayName: e.target.value })}
              className="w-full bg-transparent text-sm font-semibold text-foreground focus:outline-none placeholder:text-muted-foreground/60"
              placeholder={t("groupWizard.displayNamePlaceholder")}
              aria-label={t("groupWizard.memberNameLabel", "Display name")}
              autoFocus={!member.displayName && !member.created}
              data-testid={`member-name-${index}`}
            />
          </div>
          <input
            value={member.role ?? ""}
            onChange={(e) => onUpdate({ role: e.target.value || null })}
            className="w-full bg-transparent text-xs text-muted-foreground ps-2.5 focus:outline-none placeholder:text-muted-foreground/50"
            placeholder={t("groupWizard.rolePlaceholder")}
            aria-label={t("groupWizard.memberRoleLabel", "Role")}
          />
        </div>

        {/* Type toggle: Agent / Group / Human */}
        <div
          role="group"
          aria-label={t("groupWizard.memberTypeLabel", "Member type")}
          className="flex items-center rounded-md border border-border bg-background overflow-hidden shrink-0"
        >
          <button
            aria-pressed={member.memberType === "AGENT"}
            onClick={() => selectMemberType("AGENT")}
            disabled={member.creating}
            className={cn(
              "px-2.5 py-1 text-[10px] font-medium transition-colors disabled:cursor-not-allowed disabled:opacity-50",
              member.memberType === "AGENT"
                ? "bg-primary text-primary-foreground"
                : "text-muted-foreground hover:text-foreground"
            )}
          >
            {t("common.agent", "Agent")}
          </button>
          <button
            aria-pressed={member.memberType === "GROUP"}
            onClick={() => selectMemberType("GROUP")}
            disabled={member.creating}
            className={cn(
              "px-2.5 py-1 text-[10px] font-medium transition-colors disabled:cursor-not-allowed disabled:opacity-50",
              member.memberType === "GROUP"
                ? "bg-primary text-primary-foreground"
                : "text-muted-foreground hover:text-foreground"
            )}
          >
            <Users className="inline h-2.5 w-2.5 me-0.5" />
            {t("common.group", "Agent team")}
          </button>
          <button
            aria-pressed={member.memberType === "HUMAN"}
            onClick={() => selectMemberType("HUMAN")}
            disabled={member.creating}
            className={cn(
              "px-2.5 py-1 text-[10px] font-medium transition-colors disabled:cursor-not-allowed disabled:opacity-50",
              member.memberType === "HUMAN"
                ? "bg-primary text-primary-foreground"
                : "text-muted-foreground hover:text-foreground"
            )}
            data-testid={`member-type-human-${index}`}
          >
            <UserCheck className="inline h-2.5 w-2.5 me-0.5" />
            {t("groupWizard.memberTypeHuman", "Human")}
          </button>
        </div>

        <button
          onClick={onRemove}
          // Removing or retyping the card while its agent is being created would
          // leave that agent deployed with nothing pointing at it.
          disabled={member.creating}
          className="shrink-0 rounded-md p-1.5 text-muted-foreground hover:text-destructive hover:bg-destructive/10 transition-colors disabled:cursor-not-allowed disabled:opacity-50"
          title={t("common.delete")}
          data-testid={`remove-member-${index}`}
        >
          <Trash2 className="h-3.5 w-3.5" />
        </button>
      </div>

      {/* Card body — mode toggle + form */}
      {!member.created && (
        <div className="px-4 py-3 space-y-3">
          {/* GROUP type: just show a group selector */}
          {member.memberType === "GROUP" ? (
            <GroupMemberPicker
              agentId={member.agentId}
              onUpdate={onUpdate}
              exclude={takenIds}
              t={t}
            />
          ) : member.memberType === "HUMAN" ? (
            <div className="space-y-1.5">
              <label htmlFor={`${id}-principal`} className="block text-xs font-medium text-muted-foreground">
                {t("groupWizard.humanPrincipalId", "Principal ID")}
              </label>
              <input
                id={`${id}-principal`}
                value={member.agentId}
                onChange={(e) => onUpdate({ agentId: e.target.value })}
                placeholder={t("groupWizard.humanPrincipalIdPlaceholder", "The user's login/principal id")}
                className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                data-testid={`human-principal-id-${index}`}
              />
              <p className="text-[11px] text-muted-foreground">
                {t(
                  "groupWizard.humanPrincipalIdHint",
                  "The identity that may submit this member's turns — the discussion pauses and waits for them when it's their turn to speak.",
                )}
              </p>
            </div>
          ) : (
            <>
              {/* Mode toggle */}
              <div className="flex gap-2">
                <button
                  onClick={() => onUpdate({ mode: "existing", agentId: "" })}
                  className={cn(
                    "flex-1 flex items-center justify-center gap-2 rounded-lg border-2 py-2 text-xs font-medium transition-all disabled:cursor-not-allowed disabled:opacity-50",
                    member.mode === "existing"
                      ? "border-primary bg-primary/5 text-primary"
                      : "border-border text-muted-foreground hover:border-primary/30"
                  )}
                >
                  <Link2 className="h-3.5 w-3.5" />
                  {t("groupWizard.useExisting")}
                </button>
                <button
                  onClick={() => onUpdate({ mode: "new", agentId: "" })}
                  disabled={!mayCreateAgents}
                  title={mayCreateAgents ? undefined : t("groupWizard.createNewAdminOnly", "Creating a new agent needs an administrator. Use an existing agent.")}
                  data-testid="member-create-new"
                  className={cn(
                    "flex-1 flex items-center justify-center gap-2 rounded-lg border-2 py-2 text-xs font-medium transition-all disabled:cursor-not-allowed disabled:opacity-50",
                    member.mode === "new"
                      ? `${styleColors.border} ${styleColors.bg} ${styleColors.text}`
                      : "border-border text-muted-foreground hover:border-primary/30"
                  )}
                >
                  <Sparkles className="h-3.5 w-3.5" />
                  {t("groupWizard.createNew")}
                </button>
              </div>

              {/* Existing agent mode */}
              {member.mode === "existing" && (
                <div className="relative">
                  <select
                    value={member.agentId}
                    onChange={(e) => onUpdate({ agentId: e.target.value })}
                    aria-label={t("groupWizard.selectAgent")}
                    className={cn(
                      "w-full appearance-none rounded-lg border bg-background px-3 py-2 pe-8 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring",
                      !member.agentId ? "border-warn-400/50" : "border-input"
                    )}
                  >
                    <option value="">{t("groupWizard.selectAgent")}</option>
                    {agents.map((agent) => (
                      <option key={agent.id} value={agent.id}>
                        {agent.name || agent.id.slice(0, 12)}
                      </option>
                    ))}
                  </select>
                  <ChevronDown className="pointer-events-none absolute inset-e-2.5 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
                </div>
              )}

              {/* Create new agent mode */}
              {member.mode === "new" && (
                <div className="space-y-2.5">
                  {/* System prompt */}
                  <div>
                    <label htmlFor={`${id}-prompt`} className="mb-1 block text-xs font-medium text-muted-foreground">
                      {t("groupWizard.systemPrompt")}
                    </label>
                    <textarea
                      id={`${id}-prompt`}
                      value={member.systemPrompt}
                      onChange={(e) => onUpdate({ systemPrompt: e.target.value })}
                      placeholder={defaultMemberPrompt(t, member.displayName, member.role)}
                      rows={2}
                      className="w-full rounded-lg border border-input bg-background px-3 py-2 text-xs text-foreground placeholder:text-muted-foreground/60 focus:outline-none focus:ring-1 focus:ring-ring resize-y"
                    />
                  </div>

                  {/* Provider + Model row */}
                  <div className={cn("grid gap-2", teamEndpointKind(provider) === "required" ? "grid-cols-1" : "grid-cols-2")}>
                    <div>
                      <label className="mb-1 block text-xs font-medium text-muted-foreground">
                        {t("groupWizard.provider")}
                      </label>
                      <div className="relative">
                        <ProviderSelect
                          testId={`gw-provider-${index}`}
                          value={member.provider}
                          onChange={(provider) => {
                            // Clear the key too: a key typed for one vendor must never be
                            // submitted with another's configuration.
                            onUpdate({
                              provider,
                              model: "",
                              apiKey: "",
                              baseUrl: "",
                            });
                          }}
                          ariaLabel={t("groupWizard.provider")}
                          // setup cannot configure every provider (Vertex AI needs a
                          // project and location it has no field for).
                          include={isProvisionableBySetup}
                          className="w-full appearance-none rounded-lg border border-input bg-background px-3 py-1.5 pe-7 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                        />
                        <ChevronDown className="pointer-events-none absolute inset-e-2 top-1/2 h-3 w-3 -translate-y-1/2 text-muted-foreground" />
                      </div>
                    </div>
                    {teamEndpointKind(provider) === "required" && endpoint}
                    <div>
                      <label htmlFor={`${id}-model`} className="mb-1 block text-xs font-medium text-muted-foreground">
                        {t("groupWizard.model")}
                        {provider === SELF_HOSTED_PROVIDER_ID && <span className="text-destructive"> *</span>}
                      </label>
                      <input
                        id={`${id}-model`}
                        data-testid={`gw-model-${index}`}
                        aria-required={provider === SELF_HOSTED_PROVIDER_ID || undefined}
                        value={member.model}
                        onChange={(e) => onUpdate({ model: e.target.value })}
                        className="w-full rounded-lg border border-input bg-background px-3 py-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                        placeholder={t("groupWizard.modelPlaceholder", "e.g. {{model}}", { model: exampleModel(provider) })}
                        aria-invalid={problem === "model" || undefined}
                        aria-describedby={problem === "model" ? `${id}-model-error` : undefined}
                      />
                      {problem === "model" && (
                        <p id={`${id}-model-error`} className={LLM_ERROR_CLASS}>
                          {llmProblemMessage(problem, provider, t)}
                        </p>
                      )}
                    </div>
                  </div>

                  {teamEndpointKind(provider) !== "required" && endpoint}

                  {/* API Key (only if the provider takes one) */}
                  {(needsKey || optionalKey) && (
                    <div>
                      <label className="mb-1 block text-xs font-medium text-muted-foreground">
                        {t("groupWizard.apiKey")}
                        {optionalKey && <span className="font-normal"> ({t("llmProviders.optional", "optional")})</span>}
                      </label>
                      <SecretKeyPicker
                        value={member.apiKey}
                        onChange={(v) => onUpdate({ apiKey: v })}
                        placeholder={t("groupWizard.apiKeyPlaceholder")}
                        testId={`gw-apikey-${index}`}
                        ariaLabel={t("groupWizard.apiKey")}
                        aria-invalid={keyMissing || undefined}
                      />
                      {keyMissing && (
                        <p className="mt-1 text-[11px] text-warn-600 dark:text-warn-400" data-testid={`gw-apikey-required-${index}`}>
                          {t("groupWizard.apiKeyRequired", "{{provider}} needs an API key before this agent can be created.", {
                            provider: providerLabel(member.provider || DEFAULT_PROVIDER),
                          })}
                        </p>
                      )}
                    </div>
                  )}

                  {/* Create button */}
                  <button
                    onClick={onCreateAgent}
                    disabled={!mayCreateAgents || member.creating || !member.displayName.trim() || keyMissing || !!problem}
                    title={mayCreateAgents ? undefined : t("groupWizard.createNewAdminOnly", "Creating a new agent needs an administrator. Use an existing agent.")}
                    className="w-full inline-flex items-center justify-center gap-2 rounded-lg bg-primary/10 px-4 py-2 text-xs font-medium text-primary hover:bg-primary/20 transition-colors disabled:opacity-50 disabled:cursor-not-allowed"
                    data-testid={`gw-create-agent-${index}`}
                  >
                    {member.creating ? (
                      <RefreshCw className="h-3 w-3 animate-spin" />
                    ) : (
                      <Wand2 className="h-3 w-3" />
                    )}
                    {member.creating
                      ? t("groupWizard.creatingAgent")
                      : t("groupWizard.createThisAgent")}
                  </button>
                </div>
              )}
            </>
          )}
        </div>
      )}

      {/* Created confirmation */}
      {member.created && (
        member.pendingDeploy ? (
          // Created, but the deploy was cancelled or failed: the next Create
          // deploys it, so it must not read as done.
          <div className="px-4 py-2 bg-warning/5 border-t border-warning/20 flex items-center gap-2" data-testid="member-not-deployed">
            <AlertTriangle className="h-3.5 w-3.5 text-warning" />
            <span className="text-xs text-warning font-medium">
              {t("groupWizard.agentNotDeployed", "Agent created but not deployed")}
            </span>
            <span className="text-[10px] text-muted-foreground font-mono ms-auto">
              {member.agentId.slice(0, 12)}…
            </span>
          </div>
        ) : (
        <div
          className="px-4 py-2 bg-emerald-500/5 border-t border-emerald-500/20 flex items-center gap-2"
          data-testid={`member-created-${index}`}
        >
          <CheckCircle2 className="h-3.5 w-3.5 text-emerald-500" />
          <span className="text-xs text-emerald-600 dark:text-emerald-400 font-medium">
            {t("groupWizard.agentReady")}
          </span>
          <span className="text-[10px] text-muted-foreground font-mono ms-auto">
            {member.agentId.slice(0, 12)}…
          </span>
        </div>
        )
      )}
    </div>
  );
}

/* ================================================================
   Moderator Card (compact version of MemberCard)
   ================================================================ */

function ModeratorCard({
  moderator,
  agents,
  onChange,
  onCreateAgent,
  t,
}: {
  moderator: MemberSlot;
  agents: { id: string; name: string }[];
  onChange: (updates: Partial<MemberSlot>) => void;
  onCreateAgent: () => void;
  t: ReturnType<typeof useTranslation>["t"];
}) {
  const mayCreateAgents = useCan("setup.guided");
  const provider = moderator.provider || DEFAULT_PROVIDER;
  const needsKey = providerNeedsKey(provider);
  const optionalKey = acceptsOptionalApiKey(provider);
  const keyMissing = missingApiKey(moderator);
  const problem = slotLlmProblem(moderator);
  const endpoint = (
    <LlmEndpointFields
      idPrefix="gw-moderator"
      provider={provider}
      baseUrl={moderator.baseUrl}
      onBaseUrlChange={(baseUrl, moved) => onChange(moved ? { baseUrl, apiKey: "" } : { baseUrl })}
      error={problem && problem !== "model" ? llmProblemMessage(problem, provider, t) : undefined}
      errorClassName={LLM_ERROR_CLASS}
      inputClassName="py-1.5 text-xs"
    />
  );
  const id = useId();

  if (moderator.created && moderator.pendingDeploy) {
    // Created, but the deploy was cancelled or failed: the next Create deploys it.
    return (
      <div className="flex items-center gap-2 rounded-lg bg-warning/5 border border-warning/20 p-2.5" data-testid="moderator-not-deployed">
        <AlertTriangle className="h-3.5 w-3.5 text-warning shrink-0" />
        <span className="text-xs text-warning font-medium flex-1">
          {t("groupWizard.agentNotDeployed", "Agent created but not deployed")}
        </span>
        <span className="text-[10px] text-muted-foreground font-mono">
          {moderator.agentId.slice(0, 12)}…
        </span>
      </div>
    );
  }

  if (moderator.created) {
    return (
      <div
        className="flex items-center gap-2 rounded-lg bg-emerald-500/5 border border-emerald-500/20 p-2.5"
        data-testid="moderator-created"
      >
        <CheckCircle2 className="h-3.5 w-3.5 text-emerald-500 shrink-0" />
        <span className="text-xs text-emerald-600 dark:text-emerald-400 font-medium flex-1">
          {t("groupWizard.moderatorReady")}
        </span>
        <span className="text-[10px] text-muted-foreground font-mono">
          {moderator.agentId.slice(0, 12)}…
        </span>
      </div>
    );
  }

  return (
    <div className="space-y-2.5">
      {/* Mode toggle */}
      <div className="flex gap-2">
        <button
          onClick={() => onChange({ mode: "existing", agentId: "" })}
          className={cn(
            "flex-1 flex items-center justify-center gap-2 rounded-lg border-2 py-2 text-xs font-medium transition-all disabled:cursor-not-allowed disabled:opacity-50",
            moderator.mode === "existing"
              ? "border-primary bg-primary/5 text-primary"
              : "border-border text-muted-foreground hover:border-primary/30"
          )}
        >
          <Link2 className="h-3.5 w-3.5" />
          {t("groupWizard.useExisting")}
        </button>
        <button
          onClick={() => onChange({ mode: "new", agentId: "" })}
          disabled={!mayCreateAgents}
          title={mayCreateAgents ? undefined : t("groupWizard.createNewAdminOnly", "Creating a new agent needs an administrator. Use an existing agent.")}
          data-testid="moderator-create-new"
          className={cn(
            "flex-1 flex items-center justify-center gap-2 rounded-lg border-2 py-2 text-xs font-medium transition-all disabled:cursor-not-allowed disabled:opacity-50",
            moderator.mode === "new"
              ? "border-primary bg-primary/5 text-primary"
              : "border-border text-muted-foreground hover:border-primary/30"
          )}
        >
          <Sparkles className="h-3.5 w-3.5" />
          {t("groupWizard.createNew")}
        </button>
      </div>

      {moderator.mode === "existing" ? (
        <div className="relative">
          <select
            value={moderator.agentId}
            onChange={(e) => onChange({ agentId: e.target.value })}
            className="w-full appearance-none rounded-lg border border-input bg-background px-3 py-2 pe-8 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
          >
            <option value="">{t("groupWizard.selectAgent")}</option>
            {agents.map((agent) => (
              <option key={agent.id} value={agent.id}>
                {agent.name || agent.id.slice(0, 12)}
              </option>
            ))}
          </select>
          <ChevronDown className="pointer-events-none absolute inset-e-2.5 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
        </div>
      ) : (
        <div className="space-y-2">
          <textarea
            value={moderator.systemPrompt}
            onChange={(e) => onChange({ systemPrompt: e.target.value })}
            placeholder={defaultModeratorPrompt(t)}
            aria-label={t("groupWizard.systemPrompt")}
            data-testid="gw-moderator-prompt"
            rows={2}
            className="w-full rounded-lg border border-input bg-background px-3 py-2 text-xs text-foreground placeholder:text-muted-foreground/60 focus:outline-none focus:ring-1 focus:ring-ring resize-y"
          />
          <div className={cn("grid gap-2", teamEndpointKind(provider) === "required" ? "grid-cols-1" : "grid-cols-2")}>
            <div className="relative">
              <ProviderSelect
                testId="gw-moderator-provider"
                value={moderator.provider}
                onChange={(provider) => {
                  // Same as the member slot: the key belongs to the previous vendor.
                  onChange({ provider, model: "", apiKey: "", baseUrl: "" });
                }}
                ariaLabel={t("groupWizard.provider")}
                include={isProvisionableBySetup}
                className="w-full appearance-none rounded-lg border border-input bg-background px-3 py-1.5 pe-7 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              />
              <ChevronDown className="pointer-events-none absolute inset-e-2 top-1/2 h-3 w-3 -translate-y-1/2 text-muted-foreground" />
            </div>
            {teamEndpointKind(provider) === "required" && endpoint}
            <input
              id={`${id}-model`}
              data-testid="gw-moderator-model"
              aria-required={provider === SELF_HOSTED_PROVIDER_ID || undefined}
              value={moderator.model}
              onChange={(e) => onChange({ model: e.target.value })}
              aria-label={t("groupWizard.model")}
              className="rounded-lg border border-input bg-background px-3 py-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              placeholder={t("groupWizard.modelPlaceholder", "e.g. {{model}}", { model: exampleModel(provider) })}
              aria-invalid={problem === "model" || undefined}
              aria-describedby={problem === "model" ? `${id}-model-error` : undefined}
            />
          </div>
          {problem === "model" && (
            <p id={`${id}-model-error`} className={LLM_ERROR_CLASS}>
              {llmProblemMessage(problem, provider, t)}
            </p>
          )}
          {teamEndpointKind(provider) !== "required" && endpoint}
          {(needsKey || optionalKey) && (
            <div>
              <label className="mb-1 block text-xs font-medium text-muted-foreground">
                {t("groupWizard.apiKey")}
                {optionalKey && <span className="font-normal"> ({t("llmProviders.optional", "optional")})</span>}
              </label>
              <SecretKeyPicker
                value={moderator.apiKey}
                onChange={(v) => onChange({ apiKey: v })}
                placeholder={t("groupWizard.apiKeyPlaceholder")}
                testId="gw-moderator-apikey"
                ariaLabel={t("groupWizard.apiKey")}
                aria-invalid={keyMissing || undefined}
              />
              {keyMissing && (
                <p className="mt-1 text-[11px] text-warn-600 dark:text-warn-400">
                  {t("groupWizard.apiKeyRequired", "{{provider}} needs an API key before this agent can be created.", {
                    provider: providerLabel(moderator.provider || DEFAULT_PROVIDER),
                  })}
                </p>
              )}
            </div>
          )}
          <button
            onClick={onCreateAgent}
            disabled={!mayCreateAgents || moderator.creating || keyMissing || !!problem}
            title={mayCreateAgents ? undefined : t("groupWizard.createNewAdminOnly", "Creating a new agent needs an administrator. Use an existing agent.")}
            className="w-full inline-flex items-center justify-center gap-2 rounded-lg bg-primary/10 px-4 py-2 text-xs font-medium text-primary hover:bg-primary/20 transition-colors disabled:opacity-50"
            data-testid="gw-create-moderator"
          >
            {moderator.creating ? (
              <RefreshCw className="h-3 w-3 animate-spin" />
            ) : (
              <Wand2 className="h-3 w-3" />
            )}
            {moderator.creating
              ? t("groupWizard.creatingAgent")
              : t("groupWizard.createModerator")}
          </button>
        </div>
      )}
    </div>
  );
}

/* ================================================================
   Step 4: Review
   ================================================================ */

function ReviewStep({
  state,
}: {
  state: WizardState;
}) {
  const { t } = useTranslation();
  const styleInfo = styleDisplay(state.style, t);
  // `?? CUSTOM`: pickers may offer a backend-only style with no color entry.
  const colors = STYLE_COLORS[state.style] ?? STYLE_COLORS.CUSTOM;

  const willCreateCount = state.members.filter(needsAgentCreation).length
    + (state.moderator && needsAgentCreation(state.moderator) ? 1 : 0);
  // Scoped to AGENT for the same reason as `needsAgentCreation`: this warns about
  // an agent that was never picked, and a GROUP/HUMAN member carries `mode:
  // "existing"` without one ever being relevant.
  const unassignedExistingCount = state.members.filter(
    (m) => m.memberType === "AGENT" && m.mode === "existing" && !m.agentId,
  ).length;
  const newCount = state.members.filter((m) => m.created).length;

  // A DEBATE with nobody on CON, a DEVIL_ADVOCATE group with no advocate: the
  // phases addressed to that role would run with zero speakers, and nothing
  // downstream ever says so. Warn here, at the last screen before Create.
  const roleGaps = uncoveredRolePhases({
    members: state.members,
    phases: null,
    style: state.style,
    maxRounds: state.maxRounds,
  });
  const saveProblems = wizardSaveProblems(state);

  return (
    <div>
      <h2 className="text-xl font-semibold text-foreground">
        {t("groupWizard.reviewTitle")}
      </h2>
      <p className="mt-1 text-sm text-muted-foreground">
        {t("groupWizard.reviewDesc")}
      </p>

      <div className="mt-6 space-y-5">
        <GroupSaveProblems problems={saveProblems} testId="wizard-save-problems" />
        {/* Summary card */}
        <div className={cn("rounded-xl border-2 p-5 space-y-3", colors.border, colors.bg)}>
          <h3 className="text-lg font-bold text-foreground">{state.name}</h3>
          {state.description && (
            <p className="text-sm text-muted-foreground">{state.description}</p>
          )}
          <div className="flex flex-wrap gap-2">
            <Badge variant="outline" className={cn("text-xs", colors.text)}>
              {styleInfo?.icon} {styleInfo?.label}
            </Badge>
            <Badge variant="secondary" className="text-xs">
              <Users className="me-1 h-3 w-3" />
              {state.members.length} members
            </Badge>
            <Badge variant="secondary" className="text-xs">
              {state.maxRounds} rounds
            </Badge>
            {state.moderator && (
              <Badge variant="default" className="text-xs">
                <Star className="me-1 h-3 w-3" /> Moderator
              </Badge>
            )}
            {state.hitlEnabled && (
              <Badge variant="outline" className="text-xs text-warn-600 dark:text-warn-400">
                <Hand className="me-1 h-3 w-3" />
                {t("groupWizard.hitlReviewBadge", "Human approval")}
                {state.approvalPhases.length > 0 && ` · ${state.approvalPhases.length}`}
              </Badge>
            )}
          </div>
        </div>

        {/* Auto-creation notice */}
        {willCreateCount > 0 && (
          <div className="flex items-start gap-2 rounded-lg border border-primary/30 bg-primary/5 p-3" data-testid="auto-create-notice">
            <Sparkles className="h-4 w-4 text-primary shrink-0 mt-0.5" />
            <div>
              <p className="text-sm font-medium text-primary">
                {t("groupWizard.autoCreateNotice", { count: willCreateCount })}
              </p>
              <p className="text-xs text-muted-foreground mt-0.5">
                {t("groupWizard.autoCreateHint")}
              </p>
            </div>
          </div>
        )}

        {/* Unassigned existing warning */}
        {unassignedExistingCount > 0 && (
          <div className="flex items-start gap-2 rounded-lg border border-warn-500/30 bg-warn-500/5 p-3">
            <AlertTriangle className="h-4 w-4 text-warn-500 shrink-0 mt-0.5" />
            <div>
              <p className="text-sm font-medium text-warn-600 dark:text-warn-400">
                {t("groupWizard.unassignedWarning", { count: unassignedExistingCount })}
              </p>
              <p className="text-xs text-muted-foreground mt-0.5">
                {t("groupWizard.unassignedHint")}
              </p>
            </div>
          </div>
        )}

        {/* Role coverage warning — a ROLE:<x> phase with no member carrying <x> */}
        {roleGaps.length > 0 && (
          <div
            className="flex flex-col gap-2 rounded-lg border border-warn-500/30 bg-warn-500/5 p-3"
            data-testid="wizard-role-coverage-warning"
          >
            {roleGaps.map((gap) => (
              <div key={gap.role} className="flex items-start gap-2">
                <AlertTriangle className="h-4 w-4 text-warn-500 shrink-0 mt-0.5" />
                <div>
                  <p className="text-sm font-medium text-warn-600 dark:text-warn-400">
                    {t(
                      "groupWizard.roleCoverageWarning",
                      'No member has the role "{{role}}"',
                      { role: gap.role },
                    )}
                  </p>
                  <p className="text-xs text-muted-foreground mt-0.5">
                    {t(
                      "groupWizard.roleCoverageHint",
                      "The server falls back to letting every member speak in {{phases}}, so both sides get argued by the same people. Go back to Members and set the role field.",
                      { phases: gap.phaseNames.join(", ") },
                    )}
                  </p>
                </div>
              </div>
            ))}
          </div>
        )}

        {/* Members */}
        <div>
          <h4 className="text-xs font-semibold uppercase tracking-wider text-muted-foreground mb-2">
            {t("groupWizard.reviewMembers")}
            {newCount > 0 && (
              <span className="ms-2 font-normal normal-case text-emerald-500">
                ({newCount} newly created)
              </span>
            )}
          </h4>
          <div className="space-y-1">
            {state.members.map((m, i) => (
              <div key={i} className="flex items-center gap-3 rounded-lg px-3 py-2 hover:bg-secondary/30 transition-colors">
                <div
                  className={cn(
                    "flex h-7 w-7 shrink-0 items-center justify-center rounded-full text-[10px] font-bold text-white",
                    m.created ? "bg-emerald-500" : hashColor(m.agentId || String(i))
                  )}
                >
                  {m.created ? <Check className="h-3 w-3" /> : getInitials(m.displayName || "?")}
                </div>
                <span className="text-sm font-medium text-foreground flex-1">{m.displayName}</span>
                {m.role && (
                  <Badge variant="outline" className="text-[10px]">{m.role}</Badge>
                )}
                {m.memberType === "GROUP" && (
                  <Badge variant="secondary" className="text-[10px]">
                    <Users className="h-2.5 w-2.5 me-0.5" /> Group
                  </Badge>
                )}
                {m.created && (
                  <Badge variant="success" className="text-[10px]">✓ new</Badge>
                )}
                <span className="font-mono text-[10px] text-muted-foreground">
                  {m.agentId ? m.agentId.slice(0, 8) + "…" : "unassigned"}
                </span>
              </div>
            ))}

            {/* Moderator in review */}
            {state.moderator && (
              <div className="flex items-center gap-3 rounded-lg px-3 py-2 bg-primary/5 border border-primary/20">
                <div className="flex h-7 w-7 shrink-0 items-center justify-center rounded-full bg-primary text-primary-foreground text-[10px] font-bold">
                  <Star className="h-3 w-3" />
                </div>
                <span className="text-sm font-medium text-foreground flex-1">Moderator</span>
                <Badge variant="default" className="text-[10px]">⭐ Synthesis</Badge>
                <span className="font-mono text-[10px] text-muted-foreground">
                  {state.moderator.agentId ? state.moderator.agentId.slice(0, 8) + "…" : "unassigned"}
                </span>
              </div>
            )}
          </div>
        </div>

        {/* Flow preview */}
        {styleInfo && (
          <div className={cn("rounded-lg border p-3", colors.border, colors.bg)}>
            <p className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground mb-1">
              {t("groupWizard.flowPreview")}
            </p>
            <p className={cn("text-xs font-medium", colors.text)}>
              {styleInfo.flow}
            </p>
          </div>
        )}
      </div>
    </div>
  );
}

/* ================================================================
   Group Member Picker — shown when memberType is GROUP
   ================================================================ */

function GroupMemberPicker({
  agentId,
  onUpdate,
  exclude,
  t,
}: {
  agentId: string;
  onUpdate: (updates: Partial<MemberSlot>) => void;
  exclude?: Set<string>;
  t: ReturnType<typeof useTranslation>["t"];
}) {
  const { data: groups, isLoading, isError, refetch } = useEnrichedGroupDescriptors(100);
  const hasGroups = groups && groups.length > 0;

  return (
    <div>
      <label className="mb-1 block text-xs font-medium text-muted-foreground">
        {t("groupWizard.selectGroup", "Select an existing team…")}
      </label>

      {isLoading ? (
        <div className="rounded-lg border border-input bg-background px-3 py-2 text-xs text-muted-foreground animate-pulse">
          {t("common.loading", "Loading…")}
        </div>
      ) : isError && !groups ? (
        // Distinct from "no groups available" — that reads as a fact about the
        // account and points the user at creating one, which does not help when
        // the list simply failed to load. Gated on !groups so a background
        // refetch failure keeps the cached, still-selectable list visible.
        <RefetchErrorNotice
          onRetry={() => refetch()}
          message={t("common.loadError", "Failed to load data")}
        />
      ) : !hasGroups ? (
        <div className="rounded-lg border border-dashed border-warn-400/50 bg-warn-400/5 px-3 py-3 text-center">
          <Users className="h-4 w-4 text-warn-500 mx-auto mb-1" />
          <p className="text-xs font-medium text-warn-600 dark:text-warn-400">
            {t("groupWizard.noGroupsYet", "No agent teams available")}
          </p>
          <p className="text-[10px] text-muted-foreground mt-0.5">
            {t("groupWizard.noGroupsHint", "Create an agent team first, then add it as a nested sub-team member.")}
          </p>
        </div>
      ) : (
        <div className="relative">
          <select
            value={agentId}
            onChange={(e) => onUpdate({ agentId: e.target.value, mode: "existing" })}
            className={cn(
              "w-full appearance-none rounded-lg border bg-background px-3 py-2 pe-8 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring",
              !agentId ? "border-warn-400/50" : "border-input"
            )}
          >
            <option value="">{t("groupWizard.selectGroup", "Select an existing team…")}</option>
            {groups.filter((group) => group.id === agentId || !exclude?.has(group.id)).map((group) => (
              <option key={group.id} value={group.id}>
                {group.name || group.id.slice(0, 12)} ({group.memberCount} members)
              </option>
            ))}
          </select>
          <ChevronDown className="pointer-events-none absolute inset-e-2.5 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
        </div>
      )}

      {hasGroups && (
        <p className="mt-1 text-[10px] text-muted-foreground">
          {t("groupWizard.groupMemberHint", "This team will take part in the discussion as a nested sub-team.")}
        </p>
      )}
    </div>
  );
}
