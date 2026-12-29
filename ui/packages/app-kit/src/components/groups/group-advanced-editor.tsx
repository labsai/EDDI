import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { Save, X, RefreshCw } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@eddi/ui";
import { useUpdateGroup } from "../../hooks/use-groups";
import { getErrorMessage } from "../../lib/api-client";
import { useAgentDescriptors, groupAgentsByName } from "../../hooks/use-agents";
import { LLM_PROVIDERS } from "../../lib/api/agent-setup";
import { ProviderSelect } from "../shared/provider-select";
import { HandoffConfigSection } from "./handoff-config-section";
import { GroupEvidenceSection } from "./group-evidence-section";
import { evidenceProblem } from "../../lib/group-evidence";
import { GroupDocumentSplitSection, GroupMemberSharingSection } from "./group-document-split-editor";
import { GroupNegotiationSection } from "./group-negotiation-section";
import { groupNegotiates, negotiationHasProblems } from "../../lib/group-negotiation";
import { GroupTargetPicker } from "./group-target-picker";
import { documentSplitProblems, memberSharingProblems } from "../../lib/group-document-split";
import { delegationEnabled, withGroupTargets } from "../../lib/group-targets";
import { effectiveDelegationTimeout } from "../../lib/group-config";
import { DEFAULT_AGENT_TIMEOUT_SECONDS } from "../../lib/group-templates";
import { handoffProblems, type GroupHandoffConfig } from "../../lib/api/team-handoffs";
import { offeredWithoutBaseUrl } from "../../lib/model-suggestions";
import {
  ARTIFACT_DEFAULT_MAX_PER_DISCUSSION,
  CONTEXT_WINDOW_DEFAULT_MAX_RECENT_ENTRIES,
  FACILITATOR_DEFAULT_MAX_MOVES,
  FACILITATOR_MAX_MOVES_CEILING,
  RETRO_CEILING_MAX_PER_RUN,
  RETRO_CEILING_MAX_STORED,
  RETRO_DEFAULT_MAX_PER_RUN,
  RETRO_DEFAULT_MAX_STORED,
} from "../../lib/api/groups";
import type {
  AgentGroupConfiguration,
  AssignmentMode,
  FacilitatorCheckpoint,
  FacilitatorMove,
} from "../../lib/api/groups";

/**
 * Inline editor for the advanced collaboration block — transcript windowing
 * (I9), retro lessons (I8), shared artifacts (I17), the facilitator (I12) and
 * TASK_FORCE assignment mode (I18).
 *
 * These five shipped as a read-only summary that was hidden whenever nothing
 * was set, which is the state every existing group is in — so the features were
 * both unreachable and invisible from the Manager. This is the write path, built
 * to the same shape as {@link GroupHitlEditor}: one inline panel, a master
 * switch per feature, save through {@link useUpdateGroup}.
 *
 * Each feature is independently toggleable and each toggle writes `undefined`
 * when off rather than a disabled block, so turning something off leaves no
 * half-configured object behind for the backend to interpret.
 */

/** Moves that act mid-phase, so they only make sense at an EACH_REPEAT checkpoint. */
const MID_PHASE_MOVES: FacilitatorMove[] = ["END_PHASE", "EXTEND_PHASE"];

const ALL_MOVES: FacilitatorMove[] = [
  "CONTINUE",
  "END_PHASE",
  "EXTEND_PHASE",
  "CALL_VOTE",
  "RECRUIT",
  "ESCALATE_HUMAN",
];

const MOVE_FALLBACKS: Record<FacilitatorMove, string> = {
  CONTINUE: "Continue",
  END_PHASE: "End the phase early",
  EXTEND_PHASE: "Extend the phase",
  CALL_VOTE: "Call a vote",
  RECRUIT: "Recruit a member",
  ESCALATE_HUMAN: "Escalate to a human",
};

const CHECKPOINT_FALLBACKS: Record<FacilitatorCheckpoint, string> = {
  EACH_PHASE: "After each phase",
  EACH_REPEAT: "After each round within a phase",
};

/** Clamp a typed number into [1, ceiling], falling back when it is not a number at all. */
function boundedInt(raw: number, fallback: number, ceiling?: number): number {
  if (!Number.isFinite(raw)) return fallback;
  const floored = Math.floor(raw);
  if (floored < 1) return fallback;
  return ceiling != null ? Math.min(floored, ceiling) : floored;
}

export function GroupAdvancedEditor({
  config,
  groupId,
  groupVersion,
  onDone,
  onSaved,
}: {
  config: AgentGroupConfiguration;
  groupId: string;
  groupVersion: number;
  onDone: () => void;
  /** The version the save created — the page must move onto it (see `useUpdateGroup`). */
  onSaved?: (version: number) => void;
}) {
  const { t } = useTranslation();
  const update = useUpdateGroup();
  const { data: agentDescriptors } = useAgentDescriptors(200);
  // Descriptors carry a resource URI, not an id, and one agent appears once per
  // version — `groupAgentsByName` is the shared helper that resolves both, same
  // as the create wizard's agent picker.
  const agents = agentDescriptors ? groupAgentsByName(agentDescriptors) : [];
  const uid = useId();

  const isTaskForce = config.style === "TASK_FORCE";

  // --- I9 transcript window ---
  const [windowEnabled, setWindowEnabled] = useState(!!config.contextWindow?.enabled);
  const [maxRecentEntries, setMaxRecentEntries] = useState(
    config.contextWindow?.maxRecentEntries ?? CONTEXT_WINDOW_DEFAULT_MAX_RECENT_ENTRIES,
  );
  // Only a literal `false` disables summarization; null/absent means "on".
  const [summarizeOverflow, setSummarizeOverflow] = useState(
    config.contextWindow?.summarizeOverflow !== false,
  );
  const [summarizerProvider, setSummarizerProvider] = useState(config.contextWindow?.llmProvider ?? "");
  const [summarizerModel, setSummarizerModel] = useState(config.contextWindow?.llmModel ?? "");

  // --- I8 retro lessons ---
  const [retroEnabled, setRetroEnabled] = useState(!!config.retroConfig);
  const [maxLessonsPerRun, setMaxLessonsPerRun] = useState(
    config.retroConfig?.maxLessonsPerRun ?? RETRO_DEFAULT_MAX_PER_RUN,
  );
  const [maxStoredLessons, setMaxStoredLessons] = useState(
    config.retroConfig?.maxStoredLessons ?? RETRO_DEFAULT_MAX_STORED,
  );

  // --- I17 shared artifacts ---
  const [artifactsEnabled, setArtifactsEnabled] = useState(
    !!config.artifactConfig?.allowArtifactTools,
  );
  const [maxArtifacts, setMaxArtifacts] = useState(
    config.artifactConfig?.maxArtifactsPerDiscussion ?? ARTIFACT_DEFAULT_MAX_PER_DISCUSSION,
  );

  // --- evidence sheets --- held as the stored object and replaced only by an
  // edit, so a block authored elsewhere is written back as it was loaded.
  const [evidence, setEvidence] = useState(config.evidenceConfig);

  // --- I12 facilitator ---
  const [facilitatorEnabled, setFacilitatorEnabled] = useState(!!config.facilitator?.enabled);
  const [facilitatorAgentId, setFacilitatorAgentId] = useState(config.facilitator?.agentId ?? "");
  const [allowedMoves, setAllowedMoves] = useState<Set<FacilitatorMove>>(
    new Set(config.facilitator?.allowedMoves ?? ["CONTINUE"]),
  );
  const [checkAfter, setCheckAfter] = useState<FacilitatorCheckpoint>(
    config.facilitator?.checkAfter ?? "EACH_PHASE",
  );
  const [maxMoves, setMaxMoves] = useState(
    config.facilitator?.maxMovesPerDiscussion ?? FACILITATOR_DEFAULT_MAX_MOVES,
  );
  const [escalateTo, setEscalateTo] = useState(config.facilitator?.escalateTo ?? "");

  // --- cross-team handoff ---
  const [handoffConfig, setHandoffConfig] = useState<GroupHandoffConfig | null>(config.handoffConfig ?? null);

  // --- I18 assignment mode ---
  const [assignmentMode, setAssignmentMode] = useState<AssignmentMode>(
    config.taskListConfig?.assignmentMode ?? "ROLE",
  );

  // --- document split (WP-3.5) and member file sharing (WP-3.4) ---
  // Held as the stored objects and replaced only by an edit, so a save of
  // another field writes these blocks back exactly as they were loaded.
  const [documentSplit, setDocumentSplit] = useState(config.documentSplit);
  const [attachmentConfig, setAttachmentConfig] = useState(config.attachmentConfig);
  // --- negotiation ledger limits; shown where a ledger can exist, or to remove a stored block ---
  const [negotiationConfig, setNegotiationConfig] = useState(config.negotiationConfig);
  const showNegotiation = groupNegotiates(config) || config.negotiationConfig != null;

  // --- teams the members may start (delegate_to_group) ---
  // The two switches that make the list work are on the Workforce settings page;
  // here a team without them sees why the list does nothing.
  const canDelegate = delegationEnabled(config.dynamicAgents);
  const storedGroupTargets = config.dynamicAgents?.allowedGroupTargets;
  const [groupTargets, setGroupTargets] = useState<readonly string[] | null | undefined>(storedGroupTargets);
  // The split runs at a PLAN or EXECUTE phase, which only TASK_FORCE and CUSTOM
  // groups have; elsewhere the panel shows only to let a stored block be removed.
  const showDocumentSplit = isTaskForce || config.style === "CUSTOM" || config.documentSplit != null;

  const toggleMove = (move: FacilitatorMove) =>
    setAllowedMoves((prev) => {
      const next = new Set(prev);
      if (next.has(move)) next.delete(move);
      else next.add(move);
      return next;
    });

  // A facilitator with no agent has nothing to ask, and the backend requires the
  // id when enabled — block rather than save a config that cannot run.
  const facilitatorAgentMissing = facilitatorEnabled && !facilitatorAgentId.trim();
  // ESCALATE_HUMAN pauses for a specific principal; without one the pause has
  // nobody to wait on.
  const escalateTargetMissing =
    facilitatorEnabled && allowedMoves.has("ESCALATE_HUMAN") && !escalateTo.trim();
  // END_PHASE/EXTEND_PHASE act mid-phase, so an EACH_PHASE checkpoint — which
  // only runs once the phase is already over — can never actually play them.
  const midPhaseMovesUnreachable =
    facilitatorEnabled &&
    checkAfter === "EACH_PHASE" &&
    MID_PHASE_MOVES.some((m) => allowedMoves.has(m));
  const noMoveSelected = facilitatorEnabled && allowedMoves.size === 0;
  // `AgentGroupStore.validateFacilitator` REJECTS anything over 100 outright —
  // "a bounded intervention mechanism, not an orchestrator". Catch it here rather
  // than letting the save round-trip into a 400.
  const tooManyMoves = facilitatorEnabled && maxMoves > FACILITATOR_MAX_MOVES_CEILING;

  /**
   * Summarization needs a model. Without `llmProvider`/`llmModel` the engine
   * falls back to the plain truncation marker and only says so in a server log —
   * the author sees a window that claims to summarize and silently does not.
   * The backend warns about exactly this at save time (`warnOnSummarizerlessWindow`),
   * so surface it here, where it can still be fixed. A warning, not a block:
   * truncation is well-defined behaviour someone may genuinely want.
   */
  const summarizerIncomplete =
    windowEnabled && summarizeOverflow && (!summarizerProvider.trim() || !summarizerModel.trim());

  const blocked =
    facilitatorAgentMissing ||
    escalateTargetMissing ||
    midPhaseMovesUnreachable ||
    noMoveSelected ||
    tooManyMoves ||
    handoffProblems(handoffConfig).length > 0 ||
    evidenceProblem(evidence) !== null ||
    documentSplitProblems(documentSplit, config).length > 0 ||
    memberSharingProblems(attachmentConfig).length > 0 ||
    negotiationHasProblems(negotiationConfig);

  const save = () => {
    if (blocked) return;

    const next: AgentGroupConfiguration = {
      ...config,
      contextWindow: windowEnabled
        ? {
            ...config.contextWindow,
            enabled: true,
            maxRecentEntries: boundedInt(
              maxRecentEntries,
              CONTEXT_WINDOW_DEFAULT_MAX_RECENT_ENTRIES,
            ),
            summarizeOverflow,
            // The backend coalesces blank identifiers to null anyway ("blank
            // identifiers ARE absent"); send null so the saved document says the
            // same thing the engine will read.
            llmProvider: summarizerProvider.trim() || null,
            llmModel: summarizerModel.trim() || null,
          }
        : undefined,
      // Not an on/off switch, whatever the checkbox looks like: the backend has
      // no "off" for retro. A RETRO phase always harvests lessons, and a null
      // `retroConfig` means "the default caps" (3 per run, 50 stored), not
      // "disabled". Unticking therefore only drops the custom caps. Spread so a
      // field this editor does not show (`maxLessonChars`) survives a save.
      retroConfig: retroEnabled
        ? {
            ...config.retroConfig,
            maxLessonsPerRun: boundedInt(
              maxLessonsPerRun,
              RETRO_DEFAULT_MAX_PER_RUN,
              RETRO_CEILING_MAX_PER_RUN,
            ),
            maxStoredLessons: boundedInt(
              maxStoredLessons,
              RETRO_DEFAULT_MAX_STORED,
              RETRO_CEILING_MAX_STORED,
            ),
          }
        : undefined,
      artifactConfig: artifactsEnabled
        ? {
            ...config.artifactConfig,
            allowArtifactTools: true,
            maxArtifactsPerDiscussion: boundedInt(
              maxArtifacts,
              ARTIFACT_DEFAULT_MAX_PER_DISCUSSION,
            ),
            // Validators are a declarative allow-list this editor does not yet
            // surface; preserve whatever is already saved rather than dropping it.
            validators: config.artifactConfig?.validators ?? [],
          }
        : undefined,
      evidenceConfig: evidence ?? undefined,
      facilitator: facilitatorEnabled
        ? {
            enabled: true,
            agentId: facilitatorAgentId.trim(),
            allowedMoves: [...allowedMoves],
            checkAfter,
            maxMovesPerDiscussion: boundedInt(maxMoves, FACILITATOR_DEFAULT_MAX_MOVES),
            // Only meaningful when ESCALATE_HUMAN is allowed; drop an orphaned
            // draft so we do not persist a target nothing can reach.
            escalateTo: allowedMoves.has("ESCALATE_HUMAN") ? escalateTo.trim() : null,
          }
        : undefined,
      // Absence is off: unticking drops the block. Fields the form does not show
      // ride along because the section edits a copy of the stored object.
      handoffConfig: handoffConfig ?? undefined,
      // Assignment mode lives on taskListConfig and only applies to TASK_FORCE.
      // Leave the block untouched for every other style rather than conjuring one.
      taskListConfig:
        isTaskForce && config.taskListConfig
          ? { ...config.taskListConfig, assignmentMode }
          : config.taskListConfig,
    };
    // Only an edit changes these blocks; an untouched one stays the stored value
    // (null included), so the saved document is byte-identical for it.
    if (documentSplit !== config.documentSplit) {
      if (documentSplit == null) delete next.documentSplit;
      else next.documentSplit = documentSplit;
    }
    if (negotiationConfig !== config.negotiationConfig) {
      if (negotiationConfig == null) delete next.negotiationConfig;
      else next.negotiationConfig = negotiationConfig;
    }
    if (groupTargets !== storedGroupTargets && config.dynamicAgents) {
      next.dynamicAgents = withGroupTargets(config.dynamicAgents, groupTargets ?? []);
    }
    if (attachmentConfig !== config.attachmentConfig) {
      if (attachmentConfig == null) delete next.attachmentConfig;
      else next.attachmentConfig = attachmentConfig;
    }

    update.mutate(
      { id: groupId, version: groupVersion, config: next },
      {
        onSuccess: ({ version }) => {
          if (version !== null) onSaved?.(version);
          toast.success(t("groups.advancedSaved", "Collaboration settings saved"));
          onDone();
        },
        // The backend names the field and the rule it broke; keep its sentence.
        onError: (err) => toast.error(getErrorMessage(err)),
      },
    );
  };

  const inputCls =
    "h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring";
  const numCls = `${inputCls} w-20`;

  return (
    <div
      className="rounded-lg border border-border bg-secondary/30 p-3 space-y-3"
      data-testid="group-advanced-editor"
    >
      {/* ---- I9 transcript window ---- */}
      <section className="space-y-1.5">
        <label className="flex items-center gap-2 text-xs font-medium text-foreground">
          <input
            type="checkbox"
            checked={windowEnabled}
            onChange={(e) => setWindowEnabled(e.target.checked)}
            className="h-3.5 w-3.5 rounded border-input accent-primary"
            data-testid="adv-window-enable"
          />
          {t("groups.contextWindowLabel", "Transcript window")}
        </label>
        <p className="text-[10px] text-muted-foreground">
          {t(
            "groups.contextWindowHint",
            "Keeps each turn's context bounded on long discussions by folding older entries into a rolling summary.",
          )}
        </p>
        {windowEnabled && (
          <div className="space-y-1.5 ps-5">
            <div className="flex items-center gap-2">
              <label htmlFor={`${uid}-recent`} className="text-[10px] text-muted-foreground">
                {t("groups.contextWindowEntries", "Recent entries kept in full")}
              </label>
              <input
                id={`${uid}-recent`}
                type="number"
                min={1}
                value={maxRecentEntries}
                onChange={(e) => setMaxRecentEntries(Number(e.target.value))}
                className={numCls}
                data-testid="adv-window-entries"
              />
            </div>
            <label className="flex items-center gap-2 text-[11px] text-foreground">
              <input
                type="checkbox"
                checked={summarizeOverflow}
                onChange={(e) => setSummarizeOverflow(e.target.checked)}
                className="h-3 w-3 rounded border-input accent-primary"
                data-testid="adv-window-summarize"
              />
              {t("groups.contextWindowSummarize", "Summarize what falls out of the window")}
            </label>
            {!summarizeOverflow && (
              <p className="text-[10px] text-muted-foreground" data-testid="adv-window-truncate-note">
                {t(
                  "groups.contextWindowTruncateNote",
                  "Older entries are replaced with a plain \"N earlier entries omitted\" marker instead.",
                )}
              </p>
            )}
            {summarizeOverflow && (
              <div className="space-y-1.5">
                <div className="flex flex-wrap items-center gap-2">
                  <label htmlFor={`${uid}-sum-provider`} className="text-[10px] text-muted-foreground">
                    {t("groups.contextWindowSummarizer", "Summarizer")}
                  </label>
                  <ProviderSelect
                    id={`${uid}-sum-provider`}
                    value={summarizerProvider}
                    onChange={(next) => {
                      setSummarizerProvider(next);
                      // Seed the provider's default model so picking a provider is
                      // enough to make summarization actually run.
                      const preset = LLM_PROVIDERS.find((p) => p.id === next);
                      if (preset && !summarizerModel.trim()) setSummarizerModel(preset.defaultModel);
                    }}
                    className={`${inputCls} w-40`}
                    testId="adv-window-provider"
                    // No base URL field and no parent task to inherit one from.
                    include={(id) => offeredWithoutBaseUrl(id, summarizerProvider)}
                    leadingOptions={
                      <option value="">{t("groups.contextWindowNoSummarizer", "None")}</option>
                    }
                  />
                  <input
                    value={summarizerModel}
                    onChange={(e) => setSummarizerModel(e.target.value)}
                    placeholder={t("groups.contextWindowModelPlaceholder", "model")}
                    aria-label={t("groups.contextWindowModel", "Summarizer model")}
                    className={`${inputCls} w-44`}
                    data-testid="adv-window-model"
                  />
                </div>
                {summarizerIncomplete && (
                  <p className="text-[10px] text-warn-600 dark:text-warn-400" data-testid="adv-window-summarizer-warning">
                    {t(
                      "groups.contextWindowSummarizerMissing",
                      "Without a summarizer model, overflow silently falls back to the plain truncation marker.",
                    )}
                  </p>
                )}
              </div>
            )}
          </div>
        )}
      </section>

      {/* ---- I8 retro lessons ---- */}
      <section className="space-y-1.5 border-t border-border pt-2.5">
        <label className="flex items-center gap-2 text-xs font-medium text-foreground">
          <input
            type="checkbox"
            checked={retroEnabled}
            onChange={(e) => setRetroEnabled(e.target.checked)}
            className="h-3.5 w-3.5 rounded border-input accent-primary"
            data-testid="adv-retro-enable"
          />
          {t("groups.retroCustomLimits", "Custom retro lesson limits")}
        </label>
        <p className="text-[10px] text-muted-foreground" data-testid="adv-retro-hint">
          {retroEnabled
            ? t(
                "groups.retroCustomHint",
                "A retro phase writes lessons into the team's memory, carried into later discussions. These caps bound how many.",
              )
            : t(
                "groups.retroDefaultHint",
                "A retro phase still writes lessons, with the default caps ({{perRun}} per run, {{stored}} stored). To stop it, remove the RETRO phase.",
                { perRun: RETRO_DEFAULT_MAX_PER_RUN, stored: RETRO_DEFAULT_MAX_STORED },
              )}
        </p>
        {retroEnabled && (
          <div className="flex flex-wrap items-center gap-3 ps-5">
            <div className="flex items-center gap-2">
              <label htmlFor={`${uid}-per-run`} className="text-[10px] text-muted-foreground">
                {t("groups.retroPerRun", "Per run")}
              </label>
              <input
                id={`${uid}-per-run`}
                type="number"
                min={1}
                max={RETRO_CEILING_MAX_PER_RUN}
                value={maxLessonsPerRun}
                onChange={(e) => setMaxLessonsPerRun(Number(e.target.value))}
                className={numCls}
                data-testid="adv-retro-per-run"
              />
            </div>
            <div className="flex items-center gap-2">
              <label htmlFor={`${uid}-stored`} className="text-[10px] text-muted-foreground">
                {t("groups.retroStored", "Stored max")}
              </label>
              <input
                id={`${uid}-stored`}
                type="number"
                min={1}
                max={RETRO_CEILING_MAX_STORED}
                value={maxStoredLessons}
                onChange={(e) => setMaxStoredLessons(Number(e.target.value))}
                className={numCls}
                data-testid="adv-retro-stored"
              />
            </div>
          </div>
        )}
      </section>

      {/* ---- negotiation ledger ---- */}
      {showNegotiation && <GroupNegotiationSection value={negotiationConfig} onChange={setNegotiationConfig} />}

      {/* ---- I17 shared artifacts ---- */}
      <section className="space-y-1.5 border-t border-border pt-2.5">
        <label className="flex items-center gap-2 text-xs font-medium text-foreground">
          <input
            type="checkbox"
            checked={artifactsEnabled}
            onChange={(e) => setArtifactsEnabled(e.target.checked)}
            className="h-3.5 w-3.5 rounded border-input accent-primary"
            data-testid="adv-artifacts-enable"
          />
          {t("groups.artifactConfigLabel", "Shared artifacts")}
        </label>
        <p className="text-[10px] text-muted-foreground">
          {t(
            "groups.artifactConfigHint",
            "Lets members co-author documents that survive the turn they were written in.",
          )}
        </p>
        {artifactsEnabled && (
          <div className="flex items-center gap-2 ps-5">
            <label htmlFor={`${uid}-artifacts`} className="text-[10px] text-muted-foreground">
              {t("groups.artifactsPerDiscussion", "Max per discussion")}
            </label>
            <input
              id={`${uid}-artifacts`}
              type="number"
              min={1}
              value={maxArtifacts}
              onChange={(e) => setMaxArtifacts(Number(e.target.value))}
              className={numCls}
              data-testid="adv-artifacts-max"
            />
          </div>
        )}
      </section>

      {/* ---- evidence sheets ---- */}
      <GroupEvidenceSection value={evidence} onChange={setEvidence} selfGroupId={groupId} />

      {/* ---- I12 facilitator ---- */}
      <section className="space-y-1.5 border-t border-border pt-2.5">
        <label className="flex items-center gap-2 text-xs font-medium text-foreground">
          <input
            type="checkbox"
            checked={facilitatorEnabled}
            onChange={(e) => setFacilitatorEnabled(e.target.checked)}
            className="h-3.5 w-3.5 rounded border-input accent-primary"
            data-testid="adv-facilitator-enable"
          />
          {t("groups.facilitatorLabel", "Facilitator")}
        </label>
        <p className="text-[10px] text-muted-foreground">
          {t(
            "groups.facilitatorHint",
            "An agent that checks in at each checkpoint and picks one move from the list you allow — never a free-form orchestrator.",
          )}
        </p>
        {facilitatorEnabled && (
          <div className="space-y-2 ps-5">
            <div className="space-y-1">
              <label htmlFor={`${uid}-fac-agent`} className="block text-[10px] text-muted-foreground">
                {t("groups.facilitatorAgent", "Facilitator agent")}
              </label>
              <select
                id={`${uid}-fac-agent`}
                value={facilitatorAgentId}
                onChange={(e) => setFacilitatorAgentId(e.target.value)}
                className={inputCls}
                data-testid="adv-facilitator-agent"
              >
                <option value="">{t("groups.facilitatorPickAgent", "Select an agent…")}</option>
                {agents.map((a) => (
                  <option key={a.id} value={a.id}>
                    {a.name || a.id}
                  </option>
                ))}
              </select>
              {facilitatorAgentMissing && (
                <p className="text-[10px] text-destructive" data-testid="adv-facilitator-agent-error">
                  {t("groups.facilitatorAgentRequired", "Pick the agent that will facilitate.")}
                </p>
              )}
            </div>

            <div className="space-y-1">
              <label htmlFor={`${uid}-fac-check`} className="block text-[10px] text-muted-foreground">
                {t("groups.facilitatorCheckAfter", "Check in")}
              </label>
              <select
                id={`${uid}-fac-check`}
                value={checkAfter}
                onChange={(e) => setCheckAfter(e.target.value as FacilitatorCheckpoint)}
                className={inputCls}
                data-testid="adv-facilitator-checkpoint"
              >
                {(Object.keys(CHECKPOINT_FALLBACKS) as FacilitatorCheckpoint[]).map((c) => (
                  <option key={c} value={c}>
                    {t(`groups.facilitatorCheckpoint.${c}`, CHECKPOINT_FALLBACKS[c])}
                  </option>
                ))}
              </select>
            </div>

            <div className="space-y-1">
              <p className="text-[10px] text-muted-foreground">
                {t("groups.facilitatorMoves", "Allowed moves")}
              </p>
              <div className="space-y-1">
                {ALL_MOVES.map((m) => (
                  <label key={m} className="flex items-center gap-2 text-[11px] text-foreground">
                    <input
                      type="checkbox"
                      checked={allowedMoves.has(m)}
                      onChange={() => toggleMove(m)}
                      className="h-3 w-3 rounded border-input accent-primary"
                      data-testid={`adv-facilitator-move-${m}`}
                    />
                    {t(`groups.facilitatorMove.${m}`, MOVE_FALLBACKS[m])}
                  </label>
                ))}
              </div>
              {noMoveSelected && (
                <p className="text-[10px] text-destructive" data-testid="adv-facilitator-no-move">
                  {t("groups.facilitatorNoMove", "Allow at least one move, or turn the facilitator off.")}
                </p>
              )}
              {midPhaseMovesUnreachable && (
                <p className="text-[10px] text-destructive" data-testid="adv-facilitator-midphase-error">
                  {t(
                    "groups.facilitatorMidPhaseNeedsRepeat",
                    "Ending or extending a phase acts mid-phase, so it needs the per-round checkpoint.",
                  )}
                </p>
              )}
            </div>

            {allowedMoves.has("ESCALATE_HUMAN") && (
              <div className="space-y-1">
                <label htmlFor={`${uid}-escalate`} className="block text-[10px] text-muted-foreground">
                  {t("groups.facilitatorEscalateTo", "Escalate to (principal id)")}
                </label>
                <input
                  id={`${uid}-escalate`}
                  value={escalateTo}
                  onChange={(e) => setEscalateTo(e.target.value)}
                  className={inputCls}
                  data-testid="adv-facilitator-escalate"
                />
                {escalateTargetMissing && (
                  <p className="text-[10px] text-destructive" data-testid="adv-facilitator-escalate-error">
                    {t(
                      "groups.facilitatorEscalateRequired",
                      "Escalation pauses the discussion for someone — name who.",
                    )}
                  </p>
                )}
              </div>
            )}

            <div className="space-y-1">
              <div className="flex items-center gap-2">
                <label htmlFor={`${uid}-max-moves`} className="text-[10px] text-muted-foreground">
                  {t("groups.facilitatorMaxMoves", "Max moves per discussion")}
                </label>
                <input
                  id={`${uid}-max-moves`}
                  type="number"
                  min={1}
                  max={FACILITATOR_MAX_MOVES_CEILING}
                  value={maxMoves}
                  onChange={(e) => setMaxMoves(Number(e.target.value))}
                  className={numCls}
                  data-testid="adv-facilitator-max-moves"
                />
              </div>
              {tooManyMoves && (
                <p className="text-[10px] text-destructive" data-testid="adv-facilitator-max-moves-error">
                  {t("groups.facilitatorMaxMovesCeiling", {
                    defaultValue:
                      "At most {{max}} — the facilitator is a bounded intervention, not an orchestrator.",
                    max: FACILITATOR_MAX_MOVES_CEILING,
                  })}
                </p>
              )}
            </div>
          </div>
        )}
      </section>

      {/* ---- I18 assignment mode (TASK_FORCE only) ---- */}
      {isTaskForce && config.taskListConfig && (
        <section className="space-y-1.5 border-t border-border pt-2.5">
          <label htmlFor={`${uid}-assignment`} className="block text-xs font-medium text-foreground">
            {t("groups.assignmentModeLabel", "Task assignment")}
          </label>
          <select
            id={`${uid}-assignment`}
            value={assignmentMode}
            onChange={(e) => setAssignmentMode(e.target.value as AssignmentMode)}
            className={inputCls}
            data-testid="adv-assignment-mode"
          >
            <option value="ROLE">{t("groups.assignmentModeRole", "By role (planner assigns)")}</option>
            <option value="BID">{t("groups.assignmentModeBid", "By bid (members bid, highest confidence wins)")}</option>
          </select>
          <p className="text-[10px] text-muted-foreground">
            {assignmentMode === "BID"
              ? t(
                  "groups.assignmentModeBidHint",
                  "Falls back to role assignment when an auction cannot pay for itself — fewer than two bidders or two open tasks, or too little turn budget.",
                )
              : t("groups.assignmentModeRoleHint", "The planner or config assigns each task, or round-robin.")}
          </p>
        </section>
      )}

      {/* ---- document split (WP-3.5) ---- */}
      {showDocumentSplit && (
        <GroupDocumentSplitSection
          value={documentSplit}
          stored={config.documentSplit}
          onChange={setDocumentSplit}
          config={config}
        />
      )}

      {/* ---- members sharing files (WP-3.4) ---- */}
      <GroupMemberSharingSection
        value={attachmentConfig}
        stored={config.attachmentConfig}
        onChange={setAttachmentConfig}
      />

      {/* ---- starting another team's discussion ---- */}
      <section className="space-y-1.5 border-t border-border pt-2.5" data-testid="adv-group-targets">
        <h5 className="text-xs font-medium text-foreground">
          {t("groups.groupTargets.title", "Start another team's discussion")}
        </h5>
        <p className="text-[10px] text-muted-foreground">
          {t(
            "groups.groupTargets.hint",
            "Members may pass a question to one of these teams. That team discusses it on its own budget and sends its answer back.",
          )}
        </p>
        {!canDelegate && (
          <p className="text-[10px] text-warn-600 dark:text-warn-400" data-testid="adv-group-targets-off">
            {t(
              "groups.groupTargets.off",
              "Has no effect yet: switch on Dynamic Agents and Allow Delegation first, under “Edit name, members and settings”.",
            )}
          </p>
        )}
        {(canDelegate || (storedGroupTargets?.length ?? 0) > 0) && (
          <GroupTargetPicker
            value={groupTargets ?? []}
            onChange={setGroupTargets}
            selfGroupId={groupId}
            waitSeconds={effectiveDelegationTimeout(config.dynamicAgents?.delegationTimeoutSeconds)}
            turnSeconds={config.protocol?.agentTimeoutSeconds || DEFAULT_AGENT_TIMEOUT_SECONDS}
          />
        )}
      </section>

      {/* ---- cross-team handoff ---- */}
      <HandoffConfigSection value={handoffConfig} onChange={setHandoffConfig} selfGroupId={groupId} />

      {/* ---- actions ---- */}
      <div className="flex justify-end gap-2 border-t border-border pt-2.5">
        <Button variant="ghost" size="sm" onClick={onDone} className="h-7 text-xs">
          <X className="me-1 h-3 w-3" />
          {t("common.cancel", "Cancel")}
        </Button>
        <Button
          size="sm"
          onClick={save}
          disabled={blocked || update.isPending}
          className="h-7 text-xs"
          data-testid="adv-save"
        >
          {update.isPending ? (
            <RefreshCw className="me-1 h-3 w-3 animate-spin" />
          ) : (
            <Save className="me-1 h-3 w-3" />
          )}
          {t("common.save", "Save")}
        </Button>
      </div>
    </div>
  );
}
