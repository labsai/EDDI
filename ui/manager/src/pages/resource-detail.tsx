import { RequestAccessPanel } from "@/components/workspaces/request-access-panel";
import { isForbidden } from "@/lib/access";
import { useState, useCallback, useMemo, useEffect, useRef } from "react";
import { useParams, Link, useSearchParams } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { accessForDetail } from "@/lib/access";
import { useSpaces } from "@/hooks/use-spaces";
import {
  Trash2,
  Copy,
} from "lucide-react";
import { Button } from "@eddi/ui";
import { EditableTitle } from "@/components/shared/editable-title";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { ErrorState } from "@/components/shared/error-state";
import { BackLink } from "@/components/shared/back-link";
import { getResourceType } from "@eddi/app-kit/lib/api/resources";
import {
  useResource,
  useResourceVersions,
  useUpdateResourceDescriptor,
  useDeleteResource,
  useDuplicateResource,
  useCascadeSave,
} from "@/hooks/use-resources";
import { useNavigate } from "react-router-dom";
import { getResourceTypeIcon } from "@eddi/app-kit/lib/resource-type-icons";
import { DOCUMENT_VALIDATORS } from "@/components/editors/document-validators";
import { reportPartialSaveWarnings } from "@/lib/partial-save-warnings";
import { ConfigEditorLayout } from "@/components/editors/config-editor-layout";
import { ChangeHistoryPanel } from "@/components/changes/change-history-panel";
import { EDITOR_MAP } from "@/components/editors/editor-registry";
import { UpdateUsageDialog } from "@/components/editors/update-usage-dialog";
import { CompatibleVersionCheckbox } from "@eddi/app-kit/components/agents/compatible-version-checkbox";
import { useAgent } from "@eddi/app-kit/hooks/use-agents";
import {
  findResourceUsage,
  type ResourceUsage,
} from "@/lib/api/resource-usage";
import { useJsonSchema } from "@/hooks/use-json-schema";
import { useChangeNote } from "@/hooks/use-change-note";
import { newChange, type ChangeInfo } from "@eddi/app-kit/lib/api/change-note";
import type { CascadeContext } from "@eddi/app-kit/lib/api/cascade-save";
import {
  CascadeReferenceError,
  cascadePartialResult,
  cascadeVersionUpdate,
  nextCascadeContext,
} from "@eddi/app-kit/lib/api/cascade-save";
import { describeSaveError } from "@/lib/save-error";
import { RedactedCredentialNotice } from "@/components/shared/redacted-credential-notice";
import { VersionDiffDialog } from "@/components/editors/version-diff-dialog";
import { getResource } from "@eddi/app-kit/lib/api/resources";
import { useAgentContext } from "@/hooks/use-agent-context";
import { useSaveAndDeploy } from "@/hooks/use-save-and-deploy";
import { useDeployWithGrants } from "@eddi/app-kit/hooks/use-deploy-with-grants";
import { reportDeployOutcome } from "@eddi/app-kit/lib/deploy-outcome";
import { OwningAgentContext } from "@/hooks/use-owning-agent";
import { allowNextNavigation } from "@eddi/app-kit/hooks/use-unsaved-changes-guard";

/**
 * One id for the "saved — not yet live" toast, so only the most recent save's
 * Deploy action is ever on screen. See where it is used for why that matters.
 */
const SAVE_NOT_LIVE_TOAST_ID = "resource-save-not-live";

export function ResourceDetailPage() {
  const { type, id } = useParams<{ type: string; id: string }>();
  const [searchParams, setSearchParams] = useSearchParams();
  const { t } = useTranslation();
  const navigate = useNavigate();

  const rt = getResourceType(type ?? "");
  const Icon = getResourceTypeIcon(rt?.slug);
  const typeName = rt ? t(`${rt.labelKey}.name`) : type ?? "";

  // Cascade context from URL search params (set when navigating from agent/workflow)
  // Track in state so versions update after each cascade save
  const initialCascade = useMemo(() => {
    const wfId = searchParams.get("wfId");
    const wfVer = searchParams.get("wfVer");
    const agentId = searchParams.get("agentId");
    const agentVer = searchParams.get("agentVer");
    const agentWfVer = searchParams.get("agentWfVer");
    if (wfId && wfVer && agentId && agentVer) {
      const ctx: CascadeContext = {
        workflowId: wfId,
        workflowVersion: parseInt(wfVer, 10),
        agentId: agentId,
        agentVersion: parseInt(agentVer, 10),
      };
      if (agentWfVer) ctx.agentWorkflowVersion = parseInt(agentWfVer, 10);
      return ctx;
    }
    return undefined;
  }, [searchParams]);

  const [cascadeContext, setCascadeContext] = useState<CascadeContext | undefined>(initialCascade);

  /**
   * Adopt the versions a cascade save created — in state AND in the URL.
   *
   * State alone was not enough: the URL kept the versions the page was opened
   * with, so a reload, a shared link or the "Back to workflow" link (which reads
   * `agentVer` from the URL) addressed versions that were no longer current and
   * the next cascade 409'd. `replace`, so Back does not walk through every save.
   */
  const adoptCascadeContext = useCallback(
    (next: CascadeContext | undefined) => {
      setCascadeContext(next);
      if (!next) return;
      setSearchParams(
        (prev) => {
          const params = new URLSearchParams(prev);
          params.set("wfId", next.workflowId);
          params.set("wfVer", String(next.workflowVersion));
          params.set("agentId", next.agentId);
          params.set("agentVer", String(next.agentVersion));
          if (next.agentWorkflowVersion !== undefined) {
            params.set("agentWfVer", String(next.agentWorkflowVersion));
          } else {
            params.delete("agentWfVer");
          }
          return params;
        },
        { replace: true },
      );
    },
    [setSearchParams],
  );

  // Sync when URL params change (user navigates to a different resource).
  // The compatibility tick (below) belongs to the cascade it was given for.
  useEffect(() => {
    setCascadeContext(initialCascade);
    setCascadeCompatible(false);
  }, [initialCascade]);

  /*
   * Whether the agent version a cascade save writes is compatible with the one
   * it replaces. Unticked by default, and reset after every save that wrote an
   * agent version: each save is its own decision, and a stale tick would let
   * running conversations follow a change nobody judged.
   */
  const [cascadeCompatible, setCascadeCompatible] = useState(false);
  // The agent version the next cascade replaces — only for its generation,
  // which decides whether the checkbox has to warn about a legacy version.
  const { data: cascadeAgent } = useAgent(cascadeContext?.agentId ?? "", cascadeContext?.agentVersion);

  // Version state — default to the version the link named (the one the pipeline
  // shows), else the latest, once descriptors are loaded
  const [currentVersion, setCurrentVersion] = useState<number | undefined>(undefined);
  const urlVersionRaw = parseInt(searchParams.get("version") ?? "", 10);
  const urlVersion = Number.isSafeInteger(urlVersionRaw) && urlVersionRaw > 0 ? urlVersionRaw : undefined;

  // Reset version when navigating to a different resource (React reuses
  // the component for same-type routes, so useState values persist).
  useEffect(() => {
    setCurrentVersion(undefined);
  }, [id, type]);

  // Fetch version descriptors first — needed to resolve the latest version
  const {
    data: versionDescriptors,
    isLoading: isVersionsLoading,
    isError: isVersionsError,
  } = useResourceVersions(type ?? "", id ?? "");
  // Deleting a resource needs OWN; an EDIT grantee may still change it.
  // Only consulted when no descriptor for this id came back — see accessForDetail.
  // `enforcement`, not `enabled`: a failed /workspaces must not read as "off".
  const workspacesEnforced = useSpaces().enforcement;
  const access = accessForDetail(versionDescriptors, id, workspacesEnforced);
  // The store writes against the current version only: a save, delete or
  // rename of an older one is a 409 ("Resource already modified") whatever was
  // changed. So an older version, opened from a workflow that pins it or picked
  // in the version picker, is shown to read, not to edit.
  const newestVersion = (versionDescriptors ?? []).reduce((max, d) => {
    const match = d.resource?.match(/\?version=(\d+)/);
    return match ? Math.max(max, parseInt(match[1] ?? "1", 10)) : max;
  }, 0);
  const viewingOlderVersion = currentVersion !== undefined && newestVersion > 0 && currentVersion < newestVersion;
  // Whether the editor holds edits that are not saved. The version picker is
  // disabled while it does; "Switch to latest" must be too, or the edits made on
  // the old version are carried onto the latest one and saved there.
  const [draftDirty, setDraftDirty] = useState(false);
  // A viewer gets the config to read, not to edit. A newer version that appears
  // while edits are open (the list refetches) leaves the editor as it is: read-only
  // would take Save, Discard and the leave warning away from those edits.
  const readOnly = !access.canEdit || (viewingOlderVersion && !draftDirty);
  const renameMutation = useUpdateResourceDescriptor(type ?? "");

  // Resolve latest version from descriptors
  useEffect(() => {
    if (currentVersion === undefined && versionDescriptors) {
      if (versionDescriptors.length > 0) {
        const latest = versionDescriptors.reduce((max, d) => {
          const match = d.resource?.match(/\?version=(\d+)/);
          const v = match ? parseInt(match[1] ?? "1", 10) : 1;
          return v > max ? v : max;
        }, 1);
        const named =
          urlVersion !== undefined &&
          versionDescriptors.some((d) => {
            const match = d.resource?.match(/\?version=(\d+)/);
            return match ? parseInt(match[1] ?? "1", 10) === urlVersion : false;
          });
        setCurrentVersion(named ? urlVersion : latest);
      } else {
        // Descriptors loaded but empty — default to version 1
        setCurrentVersion(1);
      }
    }
  }, [currentVersion, versionDescriptors, urlVersion]);

  // Data hooks
  const { data, isLoading, isError, error: resourceError, refetch } = useResource(
    type ?? "",
    id ?? "",
    currentVersion ?? 0
  );
  const deleteMutation = useDeleteResource(type ?? "");
  const duplicateMutation = useDuplicateResource(type ?? "");
  const cascadeSave = useCascadeSave(type ?? "");
  const { data: jsonSchema } = useJsonSchema(type);
  const changeNote = useChangeNote(id);
  /** The last save here: updating the agents that use it is part of the same change. */
  const lastChange = useRef<ChangeInfo | null>(null);

  // Save feedback state
  const [saveSuccess, setSaveSuccess] = useState(false);
  // Warnings belong to the save that produced them, and to the resource it saved:
  // another resource opened through the same route must not show them.
  const [warningState, setWarningState] = useState<{ id: string | undefined; list: string[] } | undefined>(undefined);
  const saveWarnings = warningState && warningState.id === id ? warningState.list : undefined;
  const setSaveWarnings = useCallback((list: string[] | undefined) => setWarningState(list ? { id, list } : undefined), [id]);

  // Delete dialog state
  const [showDeleteDialog, setShowDeleteDialog] = useState(false);

  // Usage dialog state (Path B: from resource view, after save)
  const [usages, setUsages] = useState<ResourceUsage[]>([]);
  const [showUsageDialog, setShowUsageDialog] = useState(false);
  const [isCascading, setIsCascading] = useState(false);
  const [newResourceVersion, setNewResourceVersion] = useState<number | null>(null);
  const [previousResourceVersion, setPreviousResourceVersion] = useState<number | null>(null);

  // Agent context for Save & Test
  const agentCtx = useAgentContext();
  const { saveAndDeploy, isRunning: isSaveAndDeploying } = useSaveAndDeploy();
  const { deploy: deployWithGrants } = useDeployWithGrants();

  // Version diff dialog state
  const [showDiff, setShowDiff] = useState(false);

  const handleDraftChange = useCallback((draft: { dirty: boolean }) => setDraftDirty(draft.dirty), []);

  // Build version list from descriptors
  const versions = versionDescriptors
    ? versionDescriptors.map((d) => {
        const match = d.resource?.match(/\?version=(\d+)/);
        return {
          version: match ? parseInt(match[1] ?? "1", 10) : 1,
          lastModifiedOn: d.lastModifiedOn,
        };
      })
    : [{ version: currentVersion ?? 1 }];

  /**
   * After a cascade that failed partway, move this page onto the versions that
   * now exist. The resource (and perhaps the workflow) already carries a new
   * version, so a retry that still addressed the old one 409'd on every attempt
   * until a reload — which discarded the edit being saved.
   */
  const adoptPartialCascade = useCallback((err: unknown) => {
    const partial = cascadePartialResult(err);
    if (!partial) return;
    if (partial.newResourceVersion !== undefined) {
      setCurrentVersion(partial.newResourceVersion);
    }
    if (partial.retryContext) {
      adoptCascadeContext(partial.retryContext);
    }
    // The resource version that exists came with warnings: keep them.
    const warnings = reportPartialSaveWarnings(err, t);
    if (warnings) setSaveWarnings(warnings);
  }, [adoptCascadeContext, setSaveWarnings, t]);

  // All hooks are above — safe to do early returns below

  // A save refused because the agent pins another workflow version, to be run
  // again once the page has adopted the context that repoints the agent.
  const [retryJson, setRetryJson] = useState<string | null>(null);

  /**
   * The agent references this workflow at another version than the one the page
   * was opened with. Say how to fix it, and offer to: point the agent at the new
   * workflow version and save, which is what the user came here to do. Telling
   * them to reload could not help, because the mismatch is in the agent.
   */
  const reportCascadeError = useCallback(
    (err: unknown, jsonString: string, ctx: CascadeContext) => {
      const found =
        err instanceof CascadeReferenceError && err.code === "agentWorkflowMismatch"
          ? Number(err.params.found)
          : NaN;
      if (Number.isSafeInteger(found) && ctx.agentWorkflowVersion === undefined) {
        toast.error(describeSaveError(err, t), {
          duration: 15000,
          action: {
            label: t("editor.updateAgentAndSave", "Update agent and save"),
            onClick: () => {
              setCascadeContext({ ...ctx, agentWorkflowVersion: found });
              setRetryJson(jsonString);
            },
          },
        });
        return;
      }
      toast.error(describeSaveError(err, t));
    },
    [t],
  );

  const handleSave = useCallback(
    async (jsonString: string) => {
      if (currentVersion === undefined) return;
      setSaveSuccess(false);
      setSaveWarnings(undefined);
      const change = changeNote.change();
      try {
        const parsed = JSON.parse(jsonString);

        if (cascadeContext) {
          // Path A: Auto-cascade (navigated from agent/workflow)
          cascadeSave.mutate(
            {
              id: id ?? "",
              version: currentVersion,
              body: parsed,
              context: cascadeContext,
              compatible: cascadeCompatible,
              change,
            },
            {
              onSuccess: (result) => {
                changeNote.clear();
                setSaveWarnings(result.warnings);
                const newAgentVersion = result.newAgentVersion;
                setCascadeCompatible(false);
                /*
                 * "Saved successfully" on its own is misleading here. This path
                 * cascades resource -> workflow -> agent and stops: the running
                 * agent keeps serving the version it was deployed with. Measured
                 * on an eligibility gate with the ceiling lowered from 150,000 to
                 * 50,000 and a case of 85,000 -- after a plain Save the gate still
                 * passed, while the resource/workflow/agent versions had advanced
                 * to v4/v5 with the deployment stuck at v3. Someone who reads
                 * "Saved successfully" at face value has a config that is saved
                 * and not live.
                 *
                 * The toast says so, and offers the one action that closes the
                 * gap, so the fix costs a click rather than a support question.
                 *
                 * The action is offered ONLY when the cascade actually produced a
                 * new agent version. Falling back to the version the URL carried
                 * would deploy a revision that does not contain this edit, while
                 * the toast beside it promises the change will take effect -- a
                 * worse failure than the silence this replaced, because it looks
                 * like it worked.
                 */
                toast.success(t("editor.savedNotLive", "Saved — not yet live"), {
                  /*
                   * A STABLE id, so a second save replaces the first toast rather
                   * than stacking beside it. Each toast's action closes over the
                   * agent version its own save produced, so two live toasts meant
                   * clicking the older one deployed the older configuration --
                   * overwriting the newer one in production, from a control that
                   * looked like it was about the save just made.
                   */
                  id: SAVE_NOT_LIVE_TOAST_ID,
                  description: t(
                    "editor.savedNotLiveDescription",
                    "The running agent still serves the deployed version. Deploy to make this change take effect.",
                  ),
                  action: newAgentVersion
                    ? {
                        label: t("editor.deployNow", "Deploy"),
                        onClick: () => {
                          // Grant-aware and waited: a restricted vault key this
                          // agent is not granted is asked about before the
                          // deploy, and a refusal says why instead of a toast
                          // that reported "started" for a deploy that then failed.
                          // useDeployWithGrants refreshes the agent and chat
                          // caches whatever the outcome.
                          const options = {
                            agentId: cascadeContext.agentId,
                            version: newAgentVersion,
                            environment: "production",
                          };
                          deployWithGrants(options)
                            .then((outcome) =>
                              reportDeployOutcome(outcome, options, t, t("editor.deployDone", "Deployed — the change is live")),
                            )
                            .catch((err) => toast.error(getErrorMessage(err)));
                        },
                      }
                    : undefined,
                });
                setSaveSuccess(true);
                setCurrentVersion(result.newResourceVersion);
                // Update cascade context so next save uses new versions
                adoptCascadeContext(nextCascadeContext(cascadeContext, result));
              },
              onError: (err) => {
                adoptPartialCascade(err);
                reportCascadeError(err, jsonString, cascadeContext);
              },
            }
          );
        } else {
          // Path B: Save config only, then offer usage dialog
          cascadeSave.mutate(
            {
              id: id ?? "",
              version: currentVersion,
              body: parsed,
              change,
            },
            {
              onSuccess: async (result) => {
                lastChange.current = change;
                changeNote.clear();
                setSaveWarnings(result.warnings);
                toast.success(t("editor.saved"));
                setSaveSuccess(true);
                setPreviousResourceVersion(currentVersion);
                setNewResourceVersion(result.newResourceVersion);
                setCurrentVersion(result.newResourceVersion);

                // Check if any agents/workflows reference this
                if (rt) {
                  try {
                    const found = await findResourceUsage(
                      id ?? "",
                      rt.store,
                      rt.plural
                    );
                    if (found.length > 0) {
                      setUsages(found);
                      setShowUsageDialog(true);
                    }
                  } catch {
                    // Silently skip usage lookup failures
                  }
                }
              },
              onError: (err) => toast.error(getErrorMessage(err)),
            }
          );
        }
      } catch {
        // Invalid JSON — shouldn't happen, ConfigEditorLayout validates
      }
    },
    [id, currentVersion, cascadeSave, cascadeContext, cascadeCompatible, rt, t, adoptPartialCascade, adoptCascadeContext, deployWithGrants, reportCascadeError, setSaveWarnings, changeNote]
  );

  useEffect(() => {
    if (retryJson === null) return;
    const json = retryJson;
    setRetryJson(null);
    void handleSave(json);
  }, [retryJson, handleSave]);

  const handleSaveAndDeploy = useCallback(
    async (jsonString: string) => {
      if (!cascadeContext || !agentCtx || currentVersion === undefined) return;
      setSaveWarnings(undefined);
      try {
        const parsed = JSON.parse(jsonString);
        await saveAndDeploy({
          agentId: agentCtx.agentId,
          save: async () => {
            let result;
            try {
              result = await cascadeSave.mutateAsync({
                id: id ?? "",
                version: currentVersion,
                body: parsed,
                context: cascadeContext,
                compatible: cascadeCompatible,
                change: changeNote.change(),
              });
              changeNote.clear();
            } catch (err) {
              adoptPartialCascade(err);
              // Save & Deploy shows the error's message as it stands.
              throw err instanceof CascadeReferenceError ? new Error(describeSaveError(err, t)) : err;
            }
            // Save & Test answers with the same warnings as Save: keep them on screen.
            setSaveWarnings(result.warnings);
            setCurrentVersion(result.newResourceVersion);
            setCascadeCompatible(false);
            // Update cascade context so next Save & Test uses correct versions
            if (cascadeContext) adoptCascadeContext(nextCascadeContext(cascadeContext, result));
            return { newAgentVersion: result.newAgentVersion ?? agentCtx.agentVer };
          },
        });
      } catch {
        // Error handled inside saveAndDeploy
      }
    },
    [id, currentVersion, cascadeSave, cascadeContext, cascadeCompatible, agentCtx, saveAndDeploy, adoptPartialCascade, adoptCascadeContext, t, setSaveWarnings, changeNote]
  );

  const handleCascadeConfirm = useCallback(
    async (selected: ResourceUsage[], { compatible }: { compatible: boolean }) => {
      if (newResourceVersion === null || previousResourceVersion === null || !rt) return;
      setIsCascading(true);

      // Track updated versions across iterations — when the same workflow
      // or agent appears in multiple usages, subsequent cascades must use
      // the version produced by the prior cascade (not the original stale one).
      const updatedWorkflowVersions = new Map<string, number>();
      const updatedAgentVersions = new Map<string, number>();
      let failCount = 0;

      try {
        for (const usage of selected) {
          const workflowVersion =
            updatedWorkflowVersions.get(usage.workflowId) ?? usage.workflowVersion;
          const agentVersion =
            updatedAgentVersions.get(usage.agentId) ?? usage.agentVersion;

          try {
            const result = await cascadeVersionUpdate(
              rt,
              id ?? "",
              previousResourceVersion,
              newResourceVersion,
              {
                workflowId: usage.workflowId,
                workflowVersion,
                agentId: usage.agentId,
                agentVersion,
                /*
                 * A workflow shared by two agents has moved on after the first
                 * one's cascade, but the second agent still references the
                 * version the usage scan found. Say so — the cascade checks the
                 * agent's reference before it writes, and an agent pointing at
                 * a version other than the one it expects is refused.
                 */
                ...(workflowVersion !== usage.workflowVersion
                  ? { agentWorkflowVersion: usage.workflowVersion }
                  : {}),
              },
              { compatible, change: lastChange.current ?? newChange() },
            );

            if (result.newWorkflowVersion) {
              updatedWorkflowVersions.set(usage.workflowId, result.newWorkflowVersion);
            }
            if (result.newAgentVersion) {
              updatedAgentVersions.set(usage.agentId, result.newAgentVersion);
            }
          } catch (err) {
            failCount++;
            // The workflow may already carry the new reference even though the
            // agent hop failed; a later usage of the same workflow must build on
            // that version, not 409 on the one it replaced.
            const partial = cascadePartialResult(err);
            if (partial?.newWorkflowVersion !== undefined) {
              updatedWorkflowVersions.set(usage.workflowId, partial.newWorkflowVersion);
            }
          }
        }
      } finally {
        if (failCount > 0) {
          toast.error(
            t("editor.cascadePartialFailure", {
              count: failCount,
              defaultValue: "{{count}} cascade update failed",
              defaultValue_other: "{{count}} cascade updates failed",
            })
          );
        } else if (selected.length > 0) {
          toast.success(t("editor.cascadeSuccess", "References updated successfully"));
        }
        setIsCascading(false);
        setShowUsageDialog(false);
        setUsages([]);
      }
    },
    [id, previousResourceVersion, newResourceVersion, rt, t]
  );

  if (!rt) {
    return (
      <div className="space-y-4 py-20">
        <ErrorState message={t("resources.unknownType", "Unknown resource type")} />
        <div className="text-center">
          <Link
            to="/manage/resources"
            className="text-sm text-primary hover:underline"
          >
            {t("resources.backToResources", "← Back to Resources")}
          </Link>
        </div>
      </div>
    );
  }



  function handleDelete() {
    deleteMutation.mutate(
      { id: id ?? "", version: currentVersion ?? 1 },
      {
        onSuccess: () => {
          toast.success(t("common.delete") + " ✓");
          setShowDeleteDialog(false);
          // The document is gone — nothing left for the unsaved-changes guard to protect.
          allowNextNavigation();
          navigate(`/manage/resources/${type}`);
        },
        onError: (err) => toast.error(getErrorMessage(err)),
      }
    );
  }

  function handleDuplicate() {
    duplicateMutation.mutate(
      { id: id ?? "", version: currentVersion ?? 1 },
      {
        onSuccess: (result) => {
          toast.success(t("common.duplicate") + " ✓");
          const parts = result.location.split("/");
          const newId = (parts[parts.length - 1] ?? "").split("?")[0];
          if (newId) {
            navigate(`/manage/resources/${type}/${newId}`);
          }
        },
        onError: (err) => toast.error(getErrorMessage(err)),
      }
    );
  }

  const currentDescriptor = versionDescriptors?.find((d) => {
    const match = d.resource?.match(/\?version=(\d+)/);
    return match ? parseInt(match[1]!, 10) === currentVersion : false;
  });
  const latestVersion = versions.reduce((max, v) => Math.max(max, v.version), 1);
  const isOldVersion = currentVersion !== undefined && currentVersion < latestVersion;

  return (
    <div className="space-y-6">
      {/* Back link — context-aware: cascade context → back to workflow, otherwise → back to list */}
      {(() => {
        const wfId = searchParams.get("wfId");
        const agId = searchParams.get("agentId");
        const agVer = searchParams.get("agentVer");
        if (wfId) {
          // Navigated from a workflow — go back to the workflow detail
          const params = new URLSearchParams();
          if (agId) params.set("agentId", agId);
          if (agVer) params.set("agentVer", agVer);
          const qs = params.toString();
          return (
            <BackLink
              to={`/manage/workflowview/${wfId}${qs ? `?${qs}` : ""}`}
              label={t("resources.backToWorkflow", "Back to Workflow")}
            />
          );
        }
        return (
          <BackLink
            to={`/manage/resources/${type}`}
            label={t("resources.backToList", {
              type: typeName,
              defaultValue: `Back to ${typeName}`,
            })}
          />
        );
      })()}

      {/* Header with actions */}
      <div className="flex flex-col gap-4 sm:flex-row sm:items-center sm:justify-between">
        <div>
          <div className="flex items-start gap-2">
            <Icon className="mt-1.5 h-8 w-8 shrink-0 text-primary" />
            <EditableTitle
              name={currentDescriptor?.name}
              description={currentDescriptor?.description}
              fallback={typeName}
              canEdit={access.canEdit && currentVersion !== undefined && !viewingOlderVersion}
              onSave={({ name, description }) =>
                renameMutation.mutateAsync({ id: id ?? "", version: currentVersion ?? 1, name, description })
              }
              data-testid="resource-title"
            />
          </div>
          <p className="mt-1 font-mono text-xs text-muted-foreground">
            {id}
            <span className="ms-2 inline-flex items-center rounded-md bg-primary/10 px-1.5 py-0.5 text-xs font-semibold text-primary">
              v{currentVersion}
            </span>
          </p>
          {cascadeContext && (
            <p className="mt-1 text-xs text-warn-600 dark:text-warn-400">
              {t(
                "editor.cascadeMode",
                "Changes will cascade to parent workflow and agent"
              )}
            </p>
          )}
          {!readOnly && cascadeContext && (
            <CompatibleVersionCheckbox
              checked={cascadeCompatible}
              onChange={setCascadeCompatible}
              disabled={cascadeSave.isPending || isSaveAndDeploying}
              previousGeneration={cascadeAgent ? (cascadeAgent.compatibilityGeneration ?? null) : undefined}
              className="mt-2 max-w-xl"
            />
          )}
        </div>
        <div className="flex gap-2">
          {rt?.duplicable !== false && (
            <Button
              variant="outline"
              onClick={handleDuplicate}
              disabled={duplicateMutation.isPending}
            >
              <Copy className="h-4 w-4" />
              {t("common.duplicate")}
            </Button>
          )}
          {access.canOwn && !viewingOlderVersion && (
            <Button
              variant="destructive"
              onClick={() => setShowDeleteDialog(true)}
              disabled={deleteMutation.isPending}
              data-testid="delete-resource-btn"
            >
              <Trash2 className="h-4 w-4" />
              {t("common.delete")}
            </Button>
          )}
        </div>
      </div>

      {/* Opened at the version a workflow references, which is not the newest */}
      {isOldVersion && (
        <div
          className="flex items-center gap-3 rounded-lg border border-warning/30 bg-warning/5 px-4 py-3"
          data-testid="old-version-notice"
        >
          <p className="flex-1 text-sm text-foreground">
            {t("resources.viewingOldVersion", "You are viewing version {{current}}. The latest is version {{latest}}.", {
              current: currentVersion,
              latest: latestVersion,
            })}{" "}
            {access.canEdit &&
              (draftDirty
                ? t(
                    "resources.newerVersionWhileEditing",
                    "A newer version was saved meanwhile, so these edits cannot be saved over it: discard them to switch to the latest.",
                  )
                : t("resources.oldVersionReadOnly", "An older version cannot be changed: switch to the latest to edit."))}
          </p>
          <Button
            variant="warning"
            size="sm"
            onClick={() => setCurrentVersion(latestVersion)}
            disabled={draftDirty}
            className="shrink-0"
            data-testid="switch-to-latest"
          >
            {t("resources.switchToLatest", "Switch to latest")}
          </Button>
        </div>
      )}

      {/* Content */}
      {(isLoading || isVersionsLoading || (currentVersion === undefined && !isVersionsError)) && (
        <div className="space-y-4">
          <div className="flex gap-4">
            <Skeleton className="h-10 w-32" />
            <Skeleton className="h-10 w-32" />
          </div>
          <Skeleton className="h-[400px] w-full rounded-xl" />
        </div>
      )}

      {isForbidden(resourceError) && !isLoading && (
        <RequestAccessPanel resourceId={id!} />
      )}

      {(isError || isVersionsError) && !isForbidden(resourceError) && !isLoading && !isVersionsLoading && (
        <ErrorState
          error={resourceError}
          message={t("common.error")}
          onRetry={() => refetch()}
          retryLabel={t("common.retry")}
        />
      )}

      {!isLoading && !isError && data !== undefined && (
        <>
          {!readOnly && <RedactedCredentialNotice document={data} />}
          {/* The agent this resource is being edited for, when reached from one —
              so the editors' secret pickers can say whether that agent is on a
              restricted key's grant. */}
          <OwningAgentContext.Provider value={cascadeContext?.agentId}>
          <ConfigEditorLayout
            typeName={typeName}
            typeIcon={Icon}
            resourceId={id ?? ""}
            data={JSON.stringify(data, null, 2)}
            versions={versions}
            currentVersion={currentVersion ?? 1}
            onVersionChange={setCurrentVersion}
            onSave={handleSave}
            onSaveAndDeploy={cascadeContext && agentCtx && !readOnly ? handleSaveAndDeploy : undefined}
            readOnly={readOnly}
            isSaving={cascadeSave.isPending}
            isSaveAndDeploying={isSaveAndDeploying}
            saveSuccess={saveSuccess}
            saveError={
              cascadeSave.isError
                ? t("editor.saveErrorReason", "Not saved: {{reason}}", {
                    reason: describeSaveError(cascadeSave.error, t),
                  })
                : undefined
            }
            saveWarnings={saveWarnings}
            renderFormEditor={EDITOR_MAP[type ?? ""]}
            validateDocument={DOCUMENT_VALIDATORS[type ?? ""]}
            changeNote={changeNote}
            jsonSchema={jsonSchema}
            onCompare={() => setShowDiff(true)}
            onDraftChange={handleDraftChange}
          />
          </OwningAgentContext.Provider>
          <ChangeHistoryPanel
            key={id}
            collection={rt}
            resourceId={id ?? ""}
            currentVersion={currentVersion ?? 1}
            latestVersion={latestVersion}
            onOpenVersion={setCurrentVersion}
            openDisabled={draftDirty || cascadeSave.isPending || isSaveAndDeploying}
          />
          {/* Version diff dialog */}
          {showDiff && (
            <VersionDiffDialog
              open={showDiff}
              onClose={() => setShowDiff(false)}
              typeName={typeName}
              versions={versions}
              currentVersion={currentVersion ?? 1}
              fetchVersion={async (ver: number) => {
                const data = await getResource(rt, id ?? "", ver);
                return JSON.stringify(data, null, 2);
              }}
            />
          )}
          {showUsageDialog && (
            <UpdateUsageDialog
              usages={usages}
              isUpdating={isCascading}
              onConfirm={handleCascadeConfirm}
              onDismiss={() => {
                setShowUsageDialog(false);
                setUsages([]);
              }}
            />
          )}
        </>
      )}

      {/* Delete confirmation */}
      <AlertDialog
        open={showDeleteDialog}
        onOpenChange={setShowDeleteDialog}
        title={t("resources.confirmDelete", { type: typeName })}
        description={t("resources.confirmDeleteDescription", { type: typeName, defaultValue: "This action cannot be undone. The {{type}} will be permanently deleted." })}
        confirmLabel={t("common.delete")}
        cancelLabel={t("common.cancel")}
        onConfirm={handleDelete}
        isPending={deleteMutation.isPending}
      />
    </div>
  );
}
