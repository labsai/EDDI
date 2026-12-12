import { useState, useCallback } from "react";
import { useTranslation } from "react-i18next";
import { X, ArrowLeft, ArrowRight, AlertTriangle } from "lucide-react";
import {
  useImportAgent,
  usePreviewImport,
  useImportAgentMerge,
  usePreviewUpgrade,
  useImportUpgrade,
  useExecuteSync,
  usePreviewSync,
} from "@/hooks/use-backup";
import type { ImportPreview, DocumentDescriptor, SyncExecution } from "@/lib/api/backup";
import { Button } from "@eddi/ui";
import { useAllAgentDescriptors, groupAgentsByName } from "@eddi/app-kit/hooks/use-agents";
import { SyncConfigPanel } from "@/components/agents/sync-config-panel";
import { ResultWarnings } from "@/components/agents/result-warnings";
import { parseResourceUri } from "@/lib/api/backup";
import { UploadStep, StrategyStep, PreviewStep } from "@/components/agents/import-steps";

interface ImportAgentDialogProps {
  open: boolean;
  onClose: () => void;
  onSuccess: () => void;
}

/**
 * `outcome` is the step a partial result lands on.
 *
 * EDDI answers 201 wrote-something, 200 already-identical and 207
 * some-resources-failed — all 2xx. Closing the dialog on every one of them, as
 * this did, reported a half-applied sync exactly like a clean one, and the only
 * record of what was left behind was the response body nobody read.
 */
type Step = "upload" | "strategy" | "target" | "preview" | "importing" | "outcome";
type Strategy = "create" | "merge" | "upgrade" | "sync";

/**
 * Every row starts ticked except a CONFLICT: that one was changed on this
 * instance since the last sync, and overwriting it has to be a choice the
 * operator makes, never the default.
 */
function defaultSelection(preview: ImportPreview): Set<string> {
  return new Set(preview.resources.filter((r) => r.action !== "CONFLICT").map((r) => r.sourceId));
}

export function ImportAgentDialog({ open, onClose, onSuccess }: ImportAgentDialogProps) {
  const { t } = useTranslation();

  const [step, setStep] = useState<Step>("upload");
  const [file, setFile] = useState<File | null>(null);
  const [strategy, setStrategy] = useState<Strategy>("create");
  const [preview, setPreview] = useState<ImportPreview | null>(null);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [error, setError] = useState<string | null>(null);
  const [expandedDiff, setExpandedDiff] = useState<string | null>(null);
  const [workflowOrder, setWorkflowOrder] = useState<string[]>([]);
  const [dragging, setDragging] = useState(false);
  const [outcome, setOutcome] = useState<SyncExecution | null>(null);
  const [schedulesSkipped, setSchedulesSkipped] = useState<number | null>(null);
  /** What the write did differently from the archive or source (see ResultWarnings). */
  const [warnings, setWarnings] = useState<string[]>([]);
  /**
   * The operator declared the agent version this writes compatible with the one it
   * replaces, so running conversations follow it. Unticked by default, always, and
   * cleared with everything else when the dialog closes.
   */
  const [compatible, setCompatible] = useState(false);

  // Target state for upgrade
  const [targetAgentId, setTargetAgentId] = useState<string | null>(null);

  // Target state for sync
  const [syncUrl, setSyncUrl] = useState("");
  const [syncAuth, setSyncAuth] = useState("");
  const [remoteAgents, setRemoteAgents] = useState<DocumentDescriptor[]>([]);
  const [sourceAgent, setSourceAgent] = useState<string | null>(null);
  const [sourceVersion, setSourceVersion] = useState<number | null>(null);
  const [syncTargetId, setSyncTargetId] = useState<string | null>(null);
  /**
   * The operator picked "Create new agent" themselves. Only then is a copy
   * forced; otherwise the backend syncs onto the agent promoted from this source
   * earlier, and the picker pre-selects it so that is visible before the preview.
   */
  const [syncCreateNew, setSyncCreateNew] = useState(false);

  const importMutation = useImportAgent();
  const previewMutation = usePreviewImport();
  const mergeMutation = useImportAgentMerge();
  const previewUpgradeMutation = usePreviewUpgrade();
  const importUpgradeMutation = useImportUpgrade();
  const previewSyncMutation = usePreviewSync();
  const executeSyncMutation = useExecuteSync();

  const reset = useCallback(() => {
    setStep("upload");
    setFile(null);
    setStrategy("create");
    setPreview(null);
    setSelected(new Set());
    setError(null);
    setExpandedDiff(null);
    setWorkflowOrder([]);
    setDragging(false);
    setOutcome(null);
    setSchedulesSkipped(null);
    setWarnings([]);
    setCompatible(false);
    setTargetAgentId(null);
    setSyncUrl("");
    setSyncAuth("");
    setRemoteAgents([]);
    setSourceAgent(null);
    setSourceVersion(null);
    setSyncTargetId(null);
    setSyncCreateNew(false);
  }, []);

  function handleClose() {
    reset();
    onClose();
  }

  // The remote agent list, the source and target picked from it and any preview
  // built on them all belong to the instance they were fetched from. Editing the
  // URL or the token used to keep them, so instance A's agents could be
  // previewed and synced against instance B. Mirrors the Sync page. Resetting
  // the preview mutation also detaches a preview still in flight, so its reply
  // can no longer land on the new source.
  function handleSyncSourceChange(apply: () => void) {
    apply();
    setCompatible(false);
    if (
      remoteAgents.length > 0 ||
      sourceAgent !== null ||
      syncTargetId !== null ||
      preview !== null ||
      !previewSyncMutation.isIdle ||
      !executeSyncMutation.isIdle
    ) {
      setRemoteAgents([]);
      setSourceAgent(null);
      setSourceVersion(null);
      setSyncTargetId(null);
      setPreview(null);
      setSelected(new Set());
      setExpandedDiff(null);
      setWorkflowOrder([]);
      setError(null);
      previewSyncMutation.reset();
      executeSyncMutation.reset();
    }
  }

  function handleFileAccepted(f: File) {
    setFile(f);
    setStep("strategy");
  }

  function handleStrategyNext() {
    setError(null);
    if (strategy === "create" && file) {
      // Direct import
      setStep("importing");
      importMutation.mutate(file, {
        onSuccess: (result) => {
          onSuccess();
          // Signing turned off and the import's findings are stated nowhere else.
          const notes = [...(result.signingTurnedOff !== null ? [result.signingTurnedOff] : []), ...result.warnings];
          if (notes.length > 0) {
            setWarnings(notes);
            setStep("outcome");
            return;
          }
          handleClose();
        },
        onError: (err) => { setError(err.message); setStep("strategy"); },
      });
    } else if (strategy === "merge" && file) {
      // Merge — get preview
      previewMutation.mutate(file, {
        onSuccess: (data) => {
          setPreview(data);
          // The declaration is about one specific change: a new preview needs a new one.
          setCompatible(false);
          const allIds = new Set(data.resources.map((r) => r.sourceId));
          setSelected(allIds);
          setStep("preview");
        },
        onError: (err) => setError(err.message),
      });
    } else if (strategy === "upgrade" || strategy === "sync") {
      setStep("target");
    }
  }

  function handleTargetNext() {
    setError(null);

    if (strategy === "upgrade" && file && targetAgentId) {
      previewUpgradeMutation.mutate(
        { file, targetAgentId },
        {
          onSuccess: (data) => {
            setPreview(data);
            // The declaration is about one specific change: a new preview needs a new one.
            setCompatible(false);
            setSelected(defaultSelection(data));
            // Initialize workflow order from CREATE workflow resources
            const wfIds = data.resources
              .filter((r) => r.resourceType === "workflow" && r.action === "CREATE")
              .sort((a, b) => a.workflowIndex - b.workflowIndex)
              .map((r) => r.sourceId);
            setWorkflowOrder(wfIds);
            setStep("preview");
          },
          onError: (err) => setError(err.message),
        }
      );
    } else if (strategy === "sync" && sourceAgent && syncUrl) {
      previewSyncMutation.mutate(
        {
          sourceUrl: syncUrl,
          sourceAgentId: sourceAgent,
          sourceVersion,
          targetAgentId: syncTargetId,
          sourceAuth: syncAuth,
          createNew: syncCreateNew,
        },
        {
          onSuccess: (data) => {
            setPreview(data);
            // The declaration is about one specific change: a new preview needs a new one.
            setCompatible(false);
            setSelected(defaultSelection(data));
            // With no target chosen, the backend syncs onto the agent an earlier
            // sync promoted from this source, when there is one. Adopting it here
            // makes the picker say so, and the execute names the same agent.
            if (!syncTargetId && !syncCreateNew && data.targetAgentId) setSyncTargetId(data.targetAgentId);
            setStep("preview");
          },
          onError: (err) => setError(err.message),
        }
      );
    }
  }

  function handleExecuteImport() {
    setError(null);
    setStep("importing");

    const selectedIds = Array.from(selected);

    /**
     * The data changed either way, so the list behind the dialog is refreshed
     * on every outcome. What changes is whether the dialog may close: a partial
     * result has to stay on screen, because it names resources the operator now
     * has to go and fix by hand and nothing else in the product records them.
     */
    function settle(execution: SyncExecution) {
      onSuccess();
      const written = execution.result?.warnings ?? [];
      if (execution.outcome === "partial" || written.length > 0) {
        setOutcome(execution);
        setWarnings(written);
        setStep("outcome");
        return;
      }
      handleClose();
    }

    if (strategy === "merge" && file) {
      mergeMutation.mutate(
        { file, selectedSourceIds: selectedIds, compatible },
        {
          onSuccess: (result) => {
            onSuccess();
            const notes = [...(result.signingTurnedOff !== null ? [result.signingTurnedOff] : []), ...result.warnings];
            if (result.schedulesSkipped !== null || notes.length > 0) {
              // `selectedResources` is one flat list over every preview row, so
              // selecting extensions alone drops every schedule in the archive.
              // The answer is the only place that, signing turned off, or the
              // import's findings are stated.
              setSchedulesSkipped(result.schedulesSkipped);
              setWarnings(notes);
              setStep("outcome");
              return;
            }
            handleClose();
          },
          onError: (err) => { setError(err.message); setStep("preview"); },
        }
      );
    } else if (strategy === "upgrade" && file && targetAgentId) {
      importUpgradeMutation.mutate(
        { file, targetAgentId, selectedSourceIds: selectedIds, workflowOrder, compatible },
        {
          onSuccess: settle,
          onError: (err) => { setError(err.message); setStep("preview"); },
        }
      );
    } else if (strategy === "sync" && sourceAgent && syncUrl) {
      executeSyncMutation.mutate(
        {
          sourceUrl: syncUrl,
          sourceAgentId: sourceAgent,
          sourceVersion,
          targetAgentId: syncTargetId,
          selectedResources: selectedIds,
          workflowOrder: workflowOrder.length > 0 ? workflowOrder : null,
          sourceAuth: syncAuth,
          createNew: syncCreateNew,
          compatible,
        },
        {
          onSuccess: settle,
          onError: (err) => { setError(err.message); setStep("preview"); },
        }
      );
    }
  }

  function toggleResource(sourceId: string) {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(sourceId)) next.delete(sourceId);
      else next.add(sourceId);
      return next;
    });
  }

  /**
   * The header checkbox manages every row except CONFLICT ones: "select all" must
   * not overwrite a local change behind the operator's back. A conflict ticked on
   * its own row stays as the operator left it either way.
   */
  function toggleAll() {
    if (!preview) return;
    const defaults = defaultSelection(preview);
    const conflictsChosen = [...selected].filter((id) => !defaults.has(id));
    if ([...defaults].every((id) => selected.has(id))) {
      setSelected(new Set(conflictsChosen));
    } else {
      setSelected(new Set([...defaults, ...conflictsChosen]));
    }
  }

  function moveWorkflow(id: string, dir: -1 | 1) {
    setWorkflowOrder((prev) => {
      const idx = prev.indexOf(id);
      if (idx < 0) return prev;
      const newIdx = idx + dir;
      if (newIdx < 0 || newIdx >= prev.length) return prev;
      const next = [...prev];
      [next[idx], next[newIdx]] = [next[newIdx]!, next[idx]!];
      return next;
    });
  }

  if (!open) return null;

  const isLoading =
    importMutation.isPending ||
    previewMutation.isPending ||
    mergeMutation.isPending ||
    previewUpgradeMutation.isPending ||
    importUpgradeMutation.isPending ||
    previewSyncMutation.isPending ||
    executeSyncMutation.isPending;

  const canTargetNext =
    (strategy === "upgrade" && !!targetAgentId) ||
    (strategy === "sync" && !!sourceAgent);

  return (
    <>
      <div
        className="fixed inset-0 z-50 bg-black/50 backdrop-blur-sm"
        onClick={!isLoading ? handleClose : undefined}
      />
      <div className="fixed inset-0 z-50 flex items-center justify-center p-4">
        <div
          className="w-full max-w-2xl rounded-xl border bg-card p-6 shadow-2xl max-h-[85dvh] flex flex-col"
          onClick={(e) => e.stopPropagation()}
          data-testid="import-agent-dialog"
        >
          {/* Header */}
          <div className="flex items-center justify-between mb-6">
            <h2 className="text-lg font-semibold text-foreground">
              {t("importDialog.title", "Import Agent")}
            </h2>
            <button
              aria-label={t("common.close", "Close")}
              onClick={handleClose}
              disabled={isLoading}
              className="rounded-md p-1 text-muted-foreground hover:bg-secondary hover:text-foreground disabled:opacity-50"
            >
              <X className="h-5 w-5" />
            </button>
          </div>

          {/* === Step: Upload === */}
          {step === "upload" && (
            <UploadStep
              dragging={dragging}
              onDragging={setDragging}
              onFile={handleFileAccepted}
            />
          )}

          {/* === Step: Strategy === */}
          {step === "strategy" && file && (
            <StrategyStep
              file={file}
              strategy={strategy}
              onStrategyChange={setStrategy}
              onBack={() => { setFile(null); setStep("upload"); }}
              onNext={handleStrategyNext}
              isLoading={isLoading}
              isPreviewing={previewMutation.isPending}
              error={error}
            />
          )}

          {/* === Step: Target === */}
          {step === "target" && (
            <TargetStep
              strategy={strategy}
              targetAgentId={targetAgentId}
              onSelectTarget={setTargetAgentId}
              syncUrl={syncUrl}
              syncAuth={syncAuth}
              remoteAgents={remoteAgents}
              sourceAgent={sourceAgent}
              syncTargetId={syncTargetId}
              onSyncUrlChange={(v) => handleSyncSourceChange(() => setSyncUrl(v))}
              onSyncAuthChange={(v) => handleSyncSourceChange(() => setSyncAuth(v))}
              onRemoteAgents={setRemoteAgents}
              onSourceAgent={(id, version) => { setSourceAgent(id); setSourceVersion(version); }}
              onSyncTarget={(id, createNew) => { setSyncTargetId(id); setSyncCreateNew(createNew); }}
              error={error}
              isLoading={isLoading}
              isPreviewing={previewUpgradeMutation.isPending || previewSyncMutation.isPending}
              canNext={canTargetNext}
              onBack={() => setStep("strategy")}
              onNext={handleTargetNext}
            />
          )}

          {/* === Step: Preview === */}
          {step === "preview" && preview && (
            <PreviewStep
              preview={preview}
              strategy={strategy}
              selected={selected}
              expandedDiff={expandedDiff}
              workflowOrder={workflowOrder}
              isLoading={isLoading}
              error={error}
              compatible={compatible}
              onCompatibleChange={setCompatible}
              onToggleResource={toggleResource}
              onToggleAll={toggleAll}
              onExpandDiff={setExpandedDiff}
              onMoveWorkflow={moveWorkflow}
              onBack={() => setStep(strategy === "merge" ? "strategy" : "target")}
              onExecute={handleExecuteImport}
            />
          )}

          {/* === Step: Importing === */}
          {step === "importing" && (
            <div className="flex-1 flex flex-col items-center justify-center gap-4 py-8">
              <div className="h-8 w-8 animate-spin rounded-full border-2 border-muted-foreground border-t-primary" />
              <p className="text-sm text-muted-foreground">
                {t("importDialog.importing", "Importing agent...")}
              </p>
            </div>
          )}

          {/* === Step: Outcome ===
              Only reached when something needs saying. A clean import still
              closes straight away. */}
          {step === "outcome" && (
            <div className="flex-1 space-y-4 overflow-y-auto py-4" data-testid="import-outcome">
              {outcome?.outcome === "partial" && (
                <>
                  <div className="flex items-start gap-2 rounded-lg border border-destructive/30 bg-destructive/5 p-3">
                    <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-destructive" />
                    <div className="space-y-1">
                      <p className="text-sm font-medium text-destructive">
                        {t("importDialog.partialTitle", "Some resources were not imported")}
                      </p>
                      <p className="text-xs text-muted-foreground">
                        {t(
                          "importDialog.partialBody",
                          "The rest of the agent was written. These resources were left as they were and need attention.",
                        )}
                      </p>
                    </div>
                  </div>
                  <ul className="space-y-2" data-testid="import-failures">
                    {(outcome.result?.failures ?? []).map((failure) => (
                      <li
                        key={`${failure.resourceType}:${failure.sourceId}`}
                        className="rounded-md border border-border bg-card p-2.5"
                      >
                        <p className="text-xs font-medium text-foreground">
                          {failure.name || failure.sourceId}{" "}
                          <span className="font-normal text-muted-foreground">
                            ({failure.resourceType})
                          </span>
                        </p>
                        <p className="mt-0.5 text-xs text-destructive">{failure.reason}</p>
                      </li>
                    ))}
                  </ul>
                  <p className="text-xs text-muted-foreground" data-testid="import-counts">
                    {t("importDialog.partialCounts", {
                      created: outcome.result?.created ?? 0,
                      updated: outcome.result?.updated ?? 0,
                      failed: outcome.result?.failures?.length ?? 0,
                      defaultValue:
                        "{{created}} created, {{updated}} updated, {{failed}} failed.",
                    })}
                  </p>
                </>
              )}

              <ResultWarnings warnings={warnings} />

              {schedulesSkipped !== null && (
                <div
                  className="flex items-start gap-2 rounded-lg border border-warning/30 bg-warning/5 p-3"
                  data-testid="import-schedules-skipped"
                >
                  <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" />
                  <p className="text-xs text-foreground">
                    {t("importDialog.schedulesSkipped", {
                      count: schedulesSkipped,
                      defaultValue:
                        "{{count}} schedule(s) in the archive were not imported, because the selection did not include them.",
                    })}
                  </p>
                </div>
              )}

              <div className="flex justify-end">
                <Button onClick={handleClose} data-testid="import-outcome-close">
                  {t("common.close", "Close")}
                </Button>
              </div>
            </div>
          )}
        </div>
      </div>
    </>
  );
}

/* ─── Target Step (kept inline — tightly coupled to both upgrade and sync state) ─── */

function TargetStep({
  strategy,
  targetAgentId,
  onSelectTarget,
  syncUrl,
  syncAuth,
  remoteAgents,
  sourceAgent,
  syncTargetId,
  onSyncUrlChange,
  onSyncAuthChange,
  onRemoteAgents,
  onSourceAgent,
  onSyncTarget,
  error,
  isLoading,
  isPreviewing,
  canNext,
  onBack,
  onNext,
}: {
  strategy: Strategy;
  targetAgentId: string | null;
  onSelectTarget: (id: string) => void;
  syncUrl: string;
  syncAuth: string;
  remoteAgents: DocumentDescriptor[];
  sourceAgent: string | null;
  syncTargetId: string | null;
  onSyncUrlChange: (url: string) => void;
  onSyncAuthChange: (auth: string) => void;
  onRemoteAgents: (agents: DocumentDescriptor[]) => void;
  onSourceAgent: (id: string, version: number | null) => void;
  onSyncTarget: (id: string | null, createNew: boolean) => void;
  error: string | null;
  isLoading: boolean;
  isPreviewing: boolean;
  canNext: boolean;
  onBack: () => void;
  onNext: () => void;
}) {
  const { t } = useTranslation();

  return (
    <div className="flex-1 space-y-4">
      {strategy === "upgrade" && (
        <UpgradeTargetPicker
          targetAgentId={targetAgentId}
          onSelect={onSelectTarget}
        />
      )}

      {strategy === "sync" && (
        <SyncTargetPicker
          syncUrl={syncUrl}
          syncAuth={syncAuth}
          remoteAgents={remoteAgents}
          sourceAgent={sourceAgent}
          syncTargetId={syncTargetId}
          onUrlChange={onSyncUrlChange}
          onAuthChange={onSyncAuthChange}
          onRemoteAgents={onRemoteAgents}
          onSourceAgent={onSourceAgent}
          onSyncTarget={onSyncTarget}
        />
      )}

      {error && <p className="text-sm text-destructive">{error}</p>}

      <div className="flex justify-between pt-2">
        <Button variant="ghost" onClick={onBack} disabled={isLoading}>
          <ArrowLeft className="h-4 w-4 rtl:rotate-180" />
          {t("common.back", "Back")}
        </Button>
        <Button
          onClick={onNext}
          disabled={isLoading || !canNext}
          data-testid="import-target-next"
        >
          {isPreviewing
            ? t("common.loading", "Loading...")
            : t("importDialog.previewChanges", "Preview Changes")}
          <ArrowRight className="h-4 w-4 rtl:rotate-180" />
        </Button>
      </div>
    </div>
  );
}

/* ─── Target Picker Sub-components ─── */

function UpgradeTargetPicker({
  targetAgentId,
  onSelect,
}: {
  targetAgentId: string | null;
  onSelect: (id: string) => void;
}) {
  const { t } = useTranslation();
  const { data } = useAllAgentDescriptors();
  const agents = groupAgentsByName(data?.pages.flat() ?? []);

  return (
    <div className="space-y-2">
      <label className="text-sm font-medium text-foreground">
        {t("importDialog.selectTargetAgent", "Select target agent")}
      </label>
      <p className="text-xs text-muted-foreground">
        {t("importDialog.upgradeTargetHint", "The imported resources will be structurally matched against this agent.")}
      </p>
      <select
        value={targetAgentId || ""}
        onChange={(e) => onSelect(e.target.value)}
        className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
        data-testid="upgrade-target-select"
      >
        <option value="">{t("importDialog.chooseAgent", "— Choose an agent —")}</option>
        {agents.map((a) => (
          <option key={a.id} value={a.id}>
            {a.name || a.id} (v{a.version})
          </option>
        ))}
      </select>
    </div>
  );
}

function SyncTargetPicker({
  syncUrl,
  syncAuth,
  remoteAgents,
  sourceAgent,
  syncTargetId,
  onUrlChange,
  onAuthChange,
  onRemoteAgents,
  onSourceAgent,
  onSyncTarget,
}: {
  syncUrl: string;
  syncAuth: string;
  remoteAgents: DocumentDescriptor[];
  sourceAgent: string | null;
  syncTargetId: string | null;
  onUrlChange: (url: string) => void;
  onAuthChange: (auth: string) => void;
  onRemoteAgents: (agents: DocumentDescriptor[]) => void;
  onSourceAgent: (id: string, version: number | null) => void;
  onSyncTarget: (id: string | null, createNew: boolean) => void;
}) {
  const { t } = useTranslation();
  const { data } = useAllAgentDescriptors();
  const localAgents = groupAgentsByName(data?.pages.flat() ?? []);

  return (
    <div className="space-y-4">
      <SyncConfigPanel
        url={syncUrl}
        auth={syncAuth}
        onUrlChange={onUrlChange}
        onAuthChange={onAuthChange}
        onConnected={onRemoteAgents}
      />

      {remoteAgents.length > 0 && (
        <>
          <div className="space-y-2">
            <label className="text-sm font-medium text-foreground">
              {t("importDialog.sourceAgent", "Source agent (remote)")}
            </label>
            <select
              value={sourceAgent || ""}
              onChange={(e) => {
                const remote = remoteAgents.find((a) => {
                  const { id } = parseResourceUri(a.resource);
                  return id === e.target.value;
                });
                if (remote) {
                  const { id, version } = parseResourceUri(remote.resource);
                  onSourceAgent(id, version);
                  // The local copy an earlier sync promoted from this agent, if
                  // any: syncing onto it is what the operator almost always means.
                  const promoted = localAgents.find((a) => a.originId === id);
                  onSyncTarget(promoted?.id ?? null, false);
                }
              }}
              className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
              data-testid="sync-source-select"
            >
              <option value="">{t("importDialog.chooseAgent", "— Choose an agent —")}</option>
              {remoteAgents.map((a) => {
                const { id } = parseResourceUri(a.resource);
                return (
                  <option key={id} value={id}>
                    {a.name || id}
                  </option>
                );
              })}
            </select>
          </div>

          <div className="space-y-2">
            <label className="text-sm font-medium text-foreground">
              {t("importDialog.targetAgent", "Target agent (local)")}
            </label>
            <select
              value={syncTargetId || ""}
              onChange={(e) => onSyncTarget(e.target.value || null, !e.target.value)}
              className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
              data-testid="sync-target-select"
            >
              <option value="">{t("importDialog.createNewTarget", "Create new agent")}</option>
              {localAgents.map((a) => (
                <option key={a.id} value={a.id}>
                  {a.name || a.id} (v{a.version})
                </option>
              ))}
            </select>
          </div>
        </>
      )}
    </div>
  );
}
