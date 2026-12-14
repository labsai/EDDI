import { useState, useEffect, useCallback, useRef } from "react";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import { useTranslation } from "react-i18next";
import { agentKeys, agentWriteInvalidations } from "@eddi/app-kit/lib/query-keys";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { toast } from "sonner";
import { X, Plus, RefreshCw, Loader2, Brain } from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import { getAgent, getAgentDescriptors, updateAgent } from "@eddi/app-kit/lib/api/agents";
import type { Agent, Capability, AgentDescriptor } from "@eddi/app-kit/lib/api/agents";
import { parseResourceUri } from "@eddi/app-kit/lib/api/agents";
import { useAgentPrompt, useUpdateAgentPrompt } from "@/hooks/use-agent-prompt";
import { AdvisorAvatar } from "@eddi/app-kit/components/workforce/advisor-avatar";
import { Button } from "@eddi/ui";
import { Badge } from "@eddi/ui";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { UnsavedChangesDialog } from "@eddi/app-kit/components/ui/unsaved-changes-dialog";
import { CompatibleVersionCheckbox } from "@eddi/app-kit/components/agents/compatible-version-checkbox";
import { useUnsavedChangesGuard } from "@eddi/app-kit/hooks/use-unsaved-changes-guard";

// ─── Types ───────────────────────────────────────────────────────

interface AgentEditorSheetProps {
  agentId: string | null;
  onClose: () => void;
}

// ─── Confidence helpers ──────────────────────────────────────────

type ConfidenceLevel = "low" | "medium" | "high";

function confidenceBadgeVariant(
  confidence: string | undefined
): "warning" | "secondary" | "success" {
  switch (confidence) {
    case "high":
      return "success";
    case "low":
      return "warning";
    default:
      return "secondary";
  }
}

// ─── Component ───────────────────────────────────────────────────

function AgentEditorSheet({ agentId, onClose }: AgentEditorSheetProps) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();

  // ── Data fetching ────────────────────────────────────────────

  const {
    data: descriptors,
    isLoading: descriptorLoading,
    isError: descriptorError,
    refetch: refetchDescriptor,
  } = useQuery({
    queryKey: agentKeys.descriptor(agentId),
    queryFn: () => getAgentDescriptors(1, 0, agentId!),
    enabled: !!agentId,
  });

  const descriptor: AgentDescriptor | undefined = descriptors?.[0];
  const version = descriptor
    ? parseResourceUri(descriptor.resource).version
    : 1;

  // Read at the version the editor saves against. The version-less
  // GET /agentstore/agents/{id} answers 400 for every agent (the version is a
  // required parameter), so the sheet never opened.
  const {
    data: agent,
    isLoading: agentQueryLoading,
    isError: agentError,
    refetch: refetchAgent,
  } = useQuery({
    queryKey: ["agent", agentId, version],
    queryFn: () => getAgent(agentId!, version),
    enabled: !!agentId && !!descriptor,
  });
  // Waiting for the descriptor is loading too, not "no agent".
  const agentLoading = agentQueryLoading || (!!agentId && !descriptor && descriptorLoading);
  const agentName = descriptor?.name ?? agentId ?? "";

  const isLoading = agentLoading || descriptorLoading;
  // No descriptor for this id: there is no version to read the agent at.
  const notFound = !!descriptors && descriptors.length === 0;
  const isError = agentError || descriptorError || notFound;

  // ── Local edit state ─────────────────────────────────────────

  const [description, setDescription] = useState("");
  const [capabilities, setCapabilities] = useState<Capability[]>([]);
  const [a2aEnabled, setA2aEnabled] = useState(false);
  const [enableMemoryTools, setEnableMemoryTools] = useState(false);
  const [saving, setSaving] = useState(false);
  // Every save writes a new agent version (two, when the prompt changed too).
  // Breaking unless ticked; reset after each save.
  const [compatible, setCompatible] = useState(false);

  // Prompt state
  const [systemPrompt, setSystemPrompt] = useState("");
  const [promptSynced, setPromptSynced] = useState(false);
  // The prompt the textarea was last filled from: while the textarea still equals it, a newer
  // version's prompt replaces it, so an untouched field never becomes a stale "edit" that a
  // save would write over the other writer's prompt.
  const syncedPromptRef = useRef<string | null>(null);

  // Capability inline-add form
  const [addingCapability, setAddingCapability] = useState(false);
  const [newSkill, setNewSkill] = useState("");
  const [newConfidence, setNewConfidence] = useState<ConfidenceLevel>("medium");

  const [discardOpen, setDiscardOpen] = useState(false);

  // Sync from fetched data. `syncedFrom` is the agent the fields hold: in the
  // render where a (re)loaded agent arrives they still hold the previous one,
  // and a click on Close in that moment read as unsaved changes.
  const [syncedFrom, setSyncedFrom] = useState<typeof agent>(undefined);
  useEffect(() => {
    if (agent) {
      setDescription(agent.description ?? "");
      setCapabilities(agent.capabilities ?? []);
      setA2aEnabled(agent.a2aEnabled ?? false);
      setEnableMemoryTools(agent.enableMemoryTools ?? false);
    }
    setSyncedFrom(agent);
  }, [agent]);

  // Prompt fetching
  const {
    data: promptData,
    isLoading: promptLoading,
  } = useAgentPrompt(
    agentId,
    // Not before the descriptor: `version` is a stand-in 1 until it answers, and
    // a prompt resolved at version 1 first was synced and kept as the one shown.
    descriptor ? version : 0,
  );
  // Resolved, and the agent has no LLM step the editor can find: no prompt here.
  const noPromptStep = !!descriptor && !promptLoading && promptData === null;
  const updatePromptMutation = useUpdateAgentPrompt();

  // Reset per-agent state when the agent changes.
  //
  // `if (!agentId) return null` below renders nothing but does not unmount —
  // both call sites keep this component mounted and only flip `agentId` — so
  // anything left set here survives into the next agent's sheet. That is how
  // a confirmed discard used to leave its own dialog open on top of the next
  // agent you edited.
  useEffect(() => {
    setPromptSynced(false);
    syncedPromptRef.current = null;
    // The previous agent's prompt must not stand in for one this agent may not have.
    setSystemPrompt("");
    setDiscardOpen(false);
    // A compatibility choice is about ONE agent's next version: ticked for agent A
    // and closed unsaved, it must not carry over and write B's version as compatible.
    setCompatible(false);
    // The capability draft is pure UI state — unlike description/capabilities
    // there is no effect syncing it from `agent`, so a half-typed skill stayed
    // on screen for the NEXT agent and Add would have written it there.
    setAddingCapability(false);
    setNewSkill("");
    setNewConfidence("medium");
  }, [agentId]);

  // Sync prompt from fetched data. AFTER the per-agent reset above, on purpose:
  // effects run in order and the later state update wins, so with the prompt
  // already cached (an agent closed and reopened) the reset used to blank the
  // field the sync had just filled, and a description-only save then wrote an
  // empty prompt.
  // Sync prompt from fetched data
  useEffect(() => {
    if (!promptData) return;
    const untouched = systemPrompt === syncedPromptRef.current;
    if (!promptSynced || (untouched && promptData.systemMessage !== syncedPromptRef.current)) {
      syncedPromptRef.current = promptData.systemMessage;
      setSystemPrompt(promptData.systemMessage);
      setPromptSynced(true);
    }
  }, [promptData, promptSynced, systemPrompt]);

  // ── Dirty tracking ──────────────────────────────────────────

  const isDirty = (() => {
    if (!agent || syncedFrom !== agent) return false;
    if (description !== (agent.description ?? "")) return true;
    if (a2aEnabled !== (agent.a2aEnabled ?? false)) return true;
    if (enableMemoryTools !== (agent.enableMemoryTools ?? false)) return true;
    if (JSON.stringify(capabilities) !== JSON.stringify(agent.capabilities ?? []))
      return true;
    if (promptSynced && promptData && systemPrompt !== promptData.systemMessage) return true;
    return false;
  })();

  // ── Auto-expanding textarea ─────────────────────────────────

  const textareaRef = useRef<HTMLTextAreaElement>(null);
  useEffect(() => {
    const el = textareaRef.current;
    if (el) {
      el.style.height = "auto";
      el.style.height = `${el.scrollHeight}px`;
    }
  }, [description]);

  // ── Leaving the sheet ───────────────────────────────────────


  // The dialog covers the four in-app exits of the sheet. Reloading or closing
  // the tab is a fifth (the browser asks), and navigating the PAGE away — a
  // sidebar link, Back — a sixth, held by the router's blocker (prompt below).
  useUnsavedChangesGuard(isDirty);

  /**
   * Every exit runs through here.
   *
   * There are four of them — Escape, the backdrop, the X, and Cancel — and
   * only the first two used to check `isDirty` at all. The X and Cancel threw
   * away unsaved edits without a word. The two that did check used
   * window.confirm, which is unstyled, untranslatable beyond the string, and
   * cannot be asserted on; the repo already has UnsavedChangesDialog for
   * exactly this, and config-editor-layout uses it.
   */
  const requestClose = useCallback(() => {
    if (isDirty) {
      setDiscardOpen(true);
      return;
    }
    onClose();
  }, [isDirty, onClose]);

  // ── Escape key ──────────────────────────────────────────────

  const handleEscape = useCallback(
    (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      // UnsavedChangesDialog has its own Escape handler, on `window` where
      // this one is on `document`. Both fire for a single keypress, and it
      // only works out because document bubbles first — reopening what the
      // dialog just closed otherwise. Do not rely on the ordering.
      if (discardOpen) return;
      requestClose();
    },
    [requestClose, discardOpen],
  );

  useEffect(() => {
    if (!agentId) return;
    document.addEventListener("keydown", handleEscape);
    return () => document.removeEventListener("keydown", handleEscape);
  }, [agentId, handleEscape]);

  // ── Capability add / remove ─────────────────────────────────

  const handleAddCapability = useCallback(() => {
    if (!newSkill.trim()) return;
    setCapabilities((prev) => [
      ...prev,
      { skill: newSkill.trim(), confidence: newConfidence },
    ]);
    setNewSkill("");
    setNewConfidence("medium");
    setAddingCapability(false);
  }, [newSkill, newConfidence]);

  const handleRemoveCapability = useCallback((index: number) => {
    setCapabilities((prev) => prev.filter((_, i) => i !== index));
  }, []);

  // ── Save ────────────────────────────────────────────────────

  const handleSave = useCallback(async () => {
    if (!agentId || !agent) return;
    setSaving(true);
    try {
      let agentVersion = version;

      // 1. Save prompt first (cascade bumps agent version)
      if (promptData && systemPrompt !== promptData.systemMessage) {
        const result = await updatePromptMutation.mutateAsync({
          agentId,
          promptData,
          newSystemMessage: systemPrompt,
          ...(compatible ? { compatible: true } : {}),
        });
        // Use the new agent version from the cascade for the next save
        if (result.newAgentVersion) {
          agentVersion = result.newAgentVersion;
        }
      }

      // 2. Save agent-level changes with the (possibly bumped) version
      const freshAgent = agentVersion !== version
        ? await getAgent(agentId, agentVersion)
        : agent;
      const updated: Agent = {
        ...freshAgent,
        description,
        capabilities,
        a2aEnabled,
        enableMemoryTools,
      };
      if (compatible) {
        await updateAgent(agentId, agentVersion, updated, { compatible: true });
      } else {
        await updateAgent(agentId, agentVersion, updated);
      }
      setCompatible(false);

      toast.success(
        t("Workforce.agentEditor.saveSuccess", "Agent updated successfully")
      );
    } catch {
      toast.error(
        t("Workforce.agentEditor.saveError", "Failed to save changes")
      );
    } finally {
      setSaving(false);
      // Always re-sync to pick up version bumps, even on partial failures
      // One list, shared with every other agent writer — see query-keys.ts.
      // In parallel: the prompt re-sync below needs them all in, not in order.
      await Promise.all(
        agentWriteInvalidations(agentId).map((queryKey) => queryClient.invalidateQueries({ queryKey })),
      );
      setPromptSynced(false);
    }
  }, [
    agentId,
    agent,
    description,
    capabilities,
    a2aEnabled,
    enableMemoryTools,
    compatible,
    version,
    queryClient,
    t,
    systemPrompt,
    promptData,
    updatePromptMutation,
  ]);

  // ── Render nothing when closed ──────────────────────────────

  if (!agentId) return null;

  return (
    <>
      {/* Backdrop overlay */}
      <div
        className="fixed inset-0 bg-black/50 z-40 transition-opacity duration-300"
        onClick={requestClose}
        data-testid="agent-editor-backdrop"
        aria-hidden="true"
      />

      {/* Panel */}
      <div
        className={cn(
          "fixed top-0 end-0 bottom-0 w-[480px] max-w-full",
          "bg-background border-s border-border z-50",
          "flex flex-col",
          "transition-transform duration-300",
          "shadow-2xl",
        )}
        role="dialog"
        aria-modal={true}
        aria-label={t("Workforce.agentEditor.title", "Edit Agent")}
      >
        {/* ── Header ──────────────────────────────────────── */}
        <div className="flex items-center gap-3 ps-6 pe-4 py-4 border-b border-border shrink-0">
          {isLoading ? (
            <div className="flex items-center gap-3 flex-1">
              <Skeleton className="h-12 w-12 rounded-full" />
              <Skeleton className="h-5 w-32" />
            </div>
          ) : (
            <div className="flex items-center gap-3 flex-1 min-w-0">
              <AdvisorAvatar
                name={agentName}
                agentId={agentId}
                size="lg"
              />
              <h2 className="text-lg font-semibold text-foreground truncate">
                {agentName}
              </h2>
            </div>
          )}
          <Button
            variant="ghost"
            size="icon"
            onClick={requestClose}
            data-testid="agent-editor-close"
            className="shrink-0"
            aria-label={t("Workforce.agentEditor.close", "Close")}
          >
            <X />
          </Button>
        </div>

        {/* ── Body ────────────────────────────────────────── */}
        <div className="flex-1 overflow-y-auto">
          {isLoading && (
            <div className="p-6 space-y-6">
              <div className="space-y-2">
                <Skeleton className="h-4 w-24" />
                <Skeleton className="h-20 w-full" />
              </div>
              <div className="space-y-2">
                <Skeleton className="h-4 w-28" />
                <Skeleton className="h-8 w-full" />
                <Skeleton className="h-8 w-3/4" />
              </div>
              <div className="space-y-2">
                <Skeleton className="h-4 w-20" />
                <Skeleton className="h-8 w-full" />
              </div>
            </div>
          )}

          {isError && (
            <div className="p-8 text-center space-y-4">
              <p className="text-sm text-muted-foreground">
                {t(
                  "Workforce.agentEditor.loadError",
                  "Failed to load agent data."
                )}
              </p>
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  void refetchAgent();
                  void refetchDescriptor();
                }}
              >
                <RefreshCw className="h-4 w-4" />
                {t("Workforce.agentEditor.retry", "Retry")}
              </Button>
            </div>
          )}

          {!isLoading && !isError && agent && (
            <div className="p-6 space-y-6">
              {/* ── 1. Description ─────────────────────────── */}
              <section>
                <label
                  htmlFor="agent-description"
                  className="block text-sm font-medium text-foreground mb-1.5"
                >
                  {t("Workforce.agentEditor.description", "Description")}
                </label>
                <textarea
                  ref={textareaRef}
                  id="agent-description"
                  className={cn(
                    "w-full rounded-lg border border-border bg-card px-3 py-2",
                    "text-sm text-foreground placeholder:text-muted-foreground",
                    "resize-none overflow-hidden",
                    "focus:outline-none focus:ring-2 focus:ring-ring",
                    "transition-colors"
                  )}
                  rows={3}
                  placeholder={t(
                    "Workforce.agentEditor.descriptionPlaceholder",
                    "Describe this agent's expertise..."
                  )}
                  value={description}
                  onChange={(e) => setDescription(e.target.value)}
                />
              </section>

              {/* ── 1b. System Prompt ──────────────────────── */}
              <section>
                <label
                  htmlFor="agent-system-prompt"
                  className="flex items-center gap-1.5 text-sm font-medium text-foreground mb-1.5"
                >
                  <Brain className="h-3.5 w-3.5 text-primary" aria-hidden="true" />
                  {t("Workforce.agentEditor.systemPrompt", "System Prompt")}
                </label>
                {promptLoading ? (
                  <div className="space-y-2">
                    <Skeleton className="h-4 w-3/4" />
                    <Skeleton className="h-24 w-full" />
                  </div>
                ) : (
                  <textarea
                    id="agent-system-prompt"
                    className={cn(
                      "w-full rounded-lg border border-border bg-card px-3 py-2",
                      "text-sm text-foreground placeholder:text-muted-foreground",
                      "resize-y min-h-[120px]",
                      "focus:outline-none focus:ring-2 focus:ring-ring",
                      "transition-colors text-sm leading-relaxed",
                      "disabled:cursor-not-allowed disabled:opacity-60"
                    )}
                    rows={6}
                    placeholder={t(
                      "Workforce.agentEditor.systemPromptPlaceholder",
                      "Instructions that define this agent's behavior, personality, and expertise..."
                    )}
                    value={systemPrompt}
                    onChange={(e) => setSystemPrompt(e.target.value)}
                    // Nothing typed here could be saved: there is no LLM step to write it to.
                    disabled={noPromptStep}
                    aria-describedby={noPromptStep ? "agent-system-prompt-none" : undefined}
                  />
                )}
                {noPromptStep && (
                  <p id="agent-system-prompt-none" className="mt-1.5 text-xs text-muted-foreground" data-testid="agent-system-prompt-none">
                    {t(
                      "Workforce.agentEditor.noPromptStep",
                      "This agent has no LLM step in its first workflow, so there is no system prompt to edit here.",
                    )}
                  </p>
                )}
              </section>

              {/* ── 2. Capabilities ────────────────────────── */}
              <section>
                <h3 className="text-sm font-medium text-foreground mb-2">
                  {t("Workforce.agentEditor.capabilities", "Capabilities")}
                </h3>

                {capabilities.length === 0 && !addingCapability && (
                  <p className="text-sm text-muted-foreground mb-2">
                    {t(
                      "Workforce.agentEditor.noCapabilities",
                      "No capabilities defined."
                    )}
                  </p>
                )}

                <div className="flex flex-wrap gap-2 mb-3">
                  {capabilities.map((cap, idx) => (
                    <div
                      key={`${cap.skill}-${idx}`}
                      className={cn(
                        "flex items-center gap-1.5 rounded-full border border-border",
                        "bg-card ps-3 pe-1.5 py-1 text-sm"
                      )}
                    >
                      <span className="text-foreground">{cap.skill}</span>
                      {cap.confidence && (
                        <Badge
                          variant={confidenceBadgeVariant(cap.confidence)}
                          className="text-[10px] px-1.5 py-0"
                        >
                          {cap.confidence}
                        </Badge>
                      )}
                      <button
                        type="button"
                        className={cn(
                          "h-5 w-5 rounded-full flex items-center justify-center",
                          "text-muted-foreground hover:text-foreground hover:bg-muted",
                          "transition-colors",
                          "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-1 bg-card"
                        )}
                        onClick={() => handleRemoveCapability(idx)}
                        aria-label={t(
                          "Workforce.agentEditor.removeCapability",
                          "Remove capability"
                        )}
                      >
                        <X className="h-3 w-3" />
                      </button>
                    </div>
                  ))}
                </div>

                {addingCapability ? (
                  <div className="flex items-end gap-2 p-3 rounded-lg border border-border bg-card">
                    <div className="flex-1 min-w-0">
                      <label
                        htmlFor="new-skill"
                        className="block text-xs font-medium text-muted-foreground mb-1"
                      >
                        {t("Workforce.agentEditor.skill", "Skill")}
                      </label>
                      <input
                        id="new-skill"
                        type="text"
                        className={cn(
                          "w-full rounded-md border border-border bg-background px-2.5 py-1.5",
                          "text-sm text-foreground placeholder:text-muted-foreground",
                          "focus:outline-none focus:ring-2 focus:ring-ring"
                        )}
                        placeholder={t(
                          "Workforce.agentEditor.skillPlaceholder",
                          "e.g. summarization"
                        )}
                        value={newSkill}
                        onChange={(e) => setNewSkill(e.target.value)}
                        onKeyDown={(e) => {
                          if (isImeComposing(e)) return;
                          if (e.key === "Enter") handleAddCapability();
                          if (e.key === "Escape") setAddingCapability(false);
                        }}
                        autoFocus
                      />
                    </div>
                    <div>
                      <label
                        htmlFor="new-confidence"
                        className="block text-xs font-medium text-muted-foreground mb-1"
                      >
                        {t("Workforce.agentEditor.confidence", "Confidence")}
                      </label>
                      <select
                        id="new-confidence"
                        className={cn(
                          "rounded-md border border-border bg-background px-2.5 py-1.5",
                          "text-sm text-foreground",
                          "focus:outline-none focus:ring-2 focus:ring-ring"
                        )}
                        value={newConfidence}
                        onChange={(e) =>
                          setNewConfidence(e.target.value as ConfidenceLevel)
                        }
                      >
                        <option value="low">{t("Workforce.agentEditor.confidenceLow", "Low")}</option>
                        <option value="medium">{t("Workforce.agentEditor.confidenceMedium", "Medium")}</option>
                        <option value="high">{t("Workforce.agentEditor.confidenceHigh", "High")}</option>
                      </select>
                    </div>
                    <Button
                      variant="primary"
                      size="sm"
                      onClick={handleAddCapability}
                      disabled={!newSkill.trim()}
                    >
                      {t("Workforce.agentEditor.add", "Add")}
                    </Button>
                  </div>
                ) : (
                  <Button
                    variant="outline"
                    size="sm"
                    onClick={() => setAddingCapability(true)}
                  >
                    <Plus className="h-4 w-4" />
                    {t(
                      "Workforce.agentEditor.addCapability",
                      "Add Capability"
                    )}
                  </Button>
                )}
              </section>

              {/* ── 3. Settings Toggles ────────────────────── */}
              <section>
                <h3 className="text-sm font-medium text-foreground mb-3">
                  {t("Workforce.agentEditor.settings", "Settings")}
                </h3>
                <div className="space-y-2">
                  {/* a2aEnabled toggle */}
                  <button
                    type="button"
                    className={cn(
                      "w-full flex items-center justify-between",
                      "rounded-lg border border-border bg-card px-4 py-3",
                      "hover:bg-muted/50 transition-colors text-start",
                      "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-1"
                    )}
                    onClick={() => setA2aEnabled((v) => !v)}
                    role="switch"
                    aria-checked={a2aEnabled}
                    aria-label={t("Workforce.agentEditor.a2aEnabled", "Agent-to-Agent Communication")}
                  >
                    <span className="text-sm text-foreground">
                      {t(
                        "Workforce.agentEditor.a2aEnabled",
                        "Agent-to-Agent Communication"
                      )}
                    </span>
                    <div
                      className={cn(
                        "relative h-5 w-9 rounded-full transition-colors",
                        a2aEnabled ? "bg-primary" : "bg-muted"
                      )}
                    >
                      <div
                        className={cn(
                          "absolute top-0.5 h-4 w-4 rounded-full bg-background shadow",
                          "transition-all duration-200",
                          a2aEnabled ? "start-[18px]" : "start-0.5"
                        )}
                      />
                    </div>
                  </button>

                  {/* enableMemoryTools toggle */}
                  <button
                    type="button"
                    className={cn(
                      "w-full flex items-center justify-between",
                      "rounded-lg border border-border bg-card px-4 py-3",
                      "hover:bg-muted/50 transition-colors text-start",
                      "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-1"
                    )}
                    onClick={() => setEnableMemoryTools((v) => !v)}
                    role="switch"
                    aria-checked={enableMemoryTools}
                    aria-label={t("Workforce.agentEditor.memoryTools", "Memory Tools")}
                  >
                    <span className="text-sm text-foreground">
                      {t(
                        "Workforce.agentEditor.memoryTools",
                        "Memory Tools"
                      )}
                    </span>
                    <div
                      className={cn(
                        "relative h-5 w-9 rounded-full transition-colors",
                        enableMemoryTools ? "bg-primary" : "bg-muted"
                      )}
                    >
                      <div
                        className={cn(
                          "absolute top-0.5 h-4 w-4 rounded-full bg-background shadow",
                          "transition-all duration-200",
                          enableMemoryTools
                            ? "start-[18px]"
                            : "start-0.5"
                        )}
                      />
                    </div>
                  </button>
                </div>
              </section>
            </div>
          )}
        </div>

        {/* ── Footer (sticky) ─────────────────────────────── */}
        {!isLoading && !isError && agent && (
          <div className="shrink-0 border-t border-border ps-6 pe-6 py-4 space-y-3">
            <CompatibleVersionCheckbox
              checked={compatible}
              onChange={setCompatible}
              disabled={saving}
              previousGeneration={agent.compatibilityGeneration ?? null}
              data-testid="agent-editor-compatible-checkbox"
            />
            <div className="flex items-center justify-end gap-3">
            <Button
              variant="ghost"
              data-testid="agent-editor-cancel"
              onClick={requestClose}
            >
              {t("Workforce.agentEditor.cancel", "Cancel")}
            </Button>
            <Button
              variant="primary"
              onClick={() => void handleSave()}
              disabled={!isDirty || saving}
            >
              {saving && <Loader2 className="h-4 w-4 animate-spin" />}
              {t("Workforce.agentEditor.save", "Save Changes")}
            </Button>
            </div>
          </div>
        )}
      </div>

      <UnsavedChangesDialog
        open={discardOpen}
        onConfirm={() => {
          setDiscardOpen(false);
          onClose();
        }}
        onCancel={() => setDiscardOpen(false)}
        message={t(
          "Workforce.agentEditor.discardChanges",
          "You have unsaved changes. Discard?",
        )}
      />
    </>
  );
}

export { AgentEditorSheet };
export type { AgentEditorSheetProps };
