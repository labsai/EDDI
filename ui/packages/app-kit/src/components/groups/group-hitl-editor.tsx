import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { Save, X, RefreshCw } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@eddi/ui";
import { ApprovalContextEditor } from "../editors/approval-context-editor";
import { approvalContextHasErrors } from "../../lib/hitl-approval-context";
import { mergeNotify } from "../../lib/hitl-notify";
import { SlackNotifyField } from "../hitl/slack-notify-field";
import { NumberInput } from "../editors/number-input";
import {
  cadenceRunSettings,
  hasCadenceRunSettings,
  maxPausedRunsInvalid,
  MAX_PAUSED_CADENCE_RUNS,
  withCadenceRunSettings,
} from "../../lib/group-cadence-runs";
import { GroupHitlReviewFields } from "./group-hitl-review-fields";
import { groupReviewHasErrors, savedGroupReview } from "../../lib/hitl-group-review";
import { useUpdateGroup } from "../../hooks/use-groups";
import { getErrorMessage } from "../../lib/api-client";
import type { AgentGroupConfiguration } from "../../lib/api/groups";
import type { GroupHitlConfig } from "../../lib/api/hitl";
import {
  getStylePhases,
  applyApprovalPhases,
  DEFAULT_GROUP_HITL_CONFIG,
  requiresApprovalTimeout,
  isValidIsoDuration,
} from "../../lib/hitl-config";

/**
 * Inline editor for a group's Human-in-the-Loop approval settings — the config
 * that could previously only be set in the create wizard. Edits `hitlConfig`
 * (timeout policy/duration, granularity, on-rejection) and per-phase
 * `requiresApproval`, then saves via {@link useUpdateGroup}.
 *
 * Preset-style groups store `phases: null` (the engine expands them at runtime);
 * to let a user mark which phases gate approval we materialize the phase list on
 * save — the same behavior-preserving expansion the wizard uses.
 */
export function GroupHitlEditor({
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

  const basePhases = config.phases ?? getStylePhases(config.style, config.maxRounds);
  const isTaskForce = config.style === "TASK_FORCE";

  // A block that only carries the scheduled-run settings gates nothing, so it does
  // not count as "approval is on" — which would demand a phase to approve.
  const [cadence, setCadence] = useState(() => cadenceRunSettings(config.hitlConfig));
  const [startedEnabled] = useState(
    basePhases.some((p) => p.requiresApproval) ||
      (!!config.hitlConfig && !hasCadenceRunSettings(cadenceRunSettings(config.hitlConfig))),
  );
  const [enabled, setEnabled] = useState(startedEnabled);
  const cadenceInvalid = maxPausedRunsInvalid(cadence);
  const uid = useId();
  const [hitl, setHitl] = useState<GroupHitlConfig>(
    config.hitlConfig ?? DEFAULT_GROUP_HITL_CONFIG,
  );
  const [approvalPhases, setApprovalPhases] = useState<Set<string>>(
    new Set(basePhases.filter((p) => p.requiresApproval).map((p) => p.name)),
  );
  const [timeoutDraft, setTimeoutDraft] = useState(config.hitlConfig?.approvalTimeout ?? "");

  const finite = requiresApprovalTimeout(hitl.timeoutPolicy);
  const timeoutInvalid =
    enabled && finite && (!timeoutDraft.trim() || !isValidIsoDuration(timeoutDraft.trim()));
  // Enabling approval without gating any phase would save a hitlConfig that
  // looks configured but never pauses (phase.requiresApproval is the sole group
  // pause trigger), so block save until at least one phase is selected.
  const noPhaseSelected =
    enabled && basePhases.length > 0 && approvalPhases.size === 0;
  const contextInvalid = enabled && approvalContextHasErrors(hitl.approvalContext, "group");
  const reviewInvalid = enabled && groupReviewHasErrors(hitl.review);
  const [slackIntegration, setSlackIntegration] = useState<string | null>(config.hitlConfig?.notify?.slack?.integration ?? null);
  const [slackInvalidState, setSlackInvalid] = useState(false);
  const slackInvalid = enabled && slackInvalidState;

  const togglePhase = (name: string) =>
    setApprovalPhases((prev) => {
      const next = new Set(prev);
      if (next.has(name)) next.delete(name);
      else next.add(name);
      return next;
    });

  const patchHitl = (u: Partial<GroupHitlConfig>) => setHitl((h) => ({ ...h, ...u }));

  const save = () => {
    if (timeoutInvalid || noPhaseSelected || contextInvalid || reviewInvalid || slackInvalid || cadenceInvalid) return;
    let phases: AgentGroupConfiguration["phases"];
    let hitlConfig: GroupHitlConfig | undefined;
    if (enabled) {
      phases = applyApprovalPhases(basePhases, [...approvalPhases]);
      hitlConfig = {
        // keep every field this editor has no control for
        ...config.hitlConfig,
        // Only a finite timeout policy needs a duration — drop any leftover draft
        // when the policy was switched back to WAIT_INDEFINITELY (the field hides
        // but its draft state persists), so we don't persist an unused timeout.
        approvalTimeout: finite ? timeoutDraft.trim() || null : null,
        timeoutPolicy: hitl.timeoutPolicy,
        // TASK granularity only applies to TASK_FORCE (the only EXECUTE style).
        granularity: isTaskForce ? hitl.granularity : "PHASE",
        onTaskRejection: hitl.onTaskRejection,
        // Only meaningful at TASK granularity, where approval is per task; undefined
        // (dropped from the JSON) reads as the backend default, false.
        approvalCompletesBacklogTask:
          isTaskForce && hitl.granularity === "TASK" && hitl.approvalCompletesBacklogTask ? true : undefined,
        approvalContext: hitl.approvalContext ?? null,
        review: savedGroupReview(hitl.review),
        notify: mergeNotify(config.hitlConfig?.notify, { slack: slackIntegration ? { integration: slackIntegration } : null }),
      };
      hitlConfig = withCadenceRunSettings(hitlConfig, cadence);
    } else {
      // Disable: clear every approval gate and drop the approval settings. The
      // scheduled-run settings are not about approval and stay.
      phases = config.phases
        ? config.phases.map((p) => ({ ...p, requiresApproval: false }))
        : null;
      hitlConfig = hasCadenceRunSettings(cadence)
        ? withCadenceRunSettings(startedEnabled ? undefined : config.hitlConfig, cadence)
        : undefined;
    }
    const next: AgentGroupConfiguration = { ...config, phases, hitlConfig };
    update.mutate(
      { id: groupId, version: groupVersion, config: next },
      {
        onSuccess: ({ version }) => {
          if (version !== null) onSaved?.(version);
          toast.success(t("groups.hitlSaved", "Approval settings saved"));
          onDone();
        },
        // The backend names the field and the rule it broke; keep its sentence.
        onError: (err) => toast.error(getErrorMessage(err)),
      },
    );
  };

  const inputCls =
    "h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring";

  return (
    <div className="rounded-lg border border-warn-500/30 bg-warn-500/5 p-3 space-y-2.5" data-testid="group-hitl-editor">
      <label className="flex items-center gap-2 text-xs font-medium text-foreground">
        <input
          type="checkbox"
          checked={enabled}
          onChange={(e) => setEnabled(e.target.checked)}
          className="h-3.5 w-3.5 rounded border-input accent-primary"
          data-testid="group-hitl-enable"
        />
        {t("groups.hitlEnable", "Require human approval")}
      </label>

      {enabled && (
        <div className="space-y-2.5">
          {/* Approval phases */}
          {basePhases.length > 0 && (
            <div>
              <p className="mb-1 text-[10px] text-muted-foreground">
                {t("groups.hitlApprovalPhases", "Phases requiring approval")}
              </p>
              <div className="space-y-1">
                {basePhases.map((p) => (
                  <label key={p.name} className="flex items-center gap-2 text-xs text-foreground">
                    <input
                      type="checkbox"
                      checked={approvalPhases.has(p.name)}
                      onChange={() => togglePhase(p.name)}
                      className="h-3 w-3 rounded border-input accent-primary"
                      data-testid={`group-hitl-phase-${p.name}`}
                    />
                    {p.name}
                  </label>
                ))}
              </div>
              {noPhaseSelected && (
                <p className="mt-1 text-[10px] text-destructive" data-testid="group-hitl-no-phase">
                  {t("groups.hitlSelectPhase", "Select at least one phase to require approval.")}
                </p>
              )}
            </div>
          )}

          {/* Timeout policy */}
          <div>
            <p className="mb-1 text-[10px] text-muted-foreground">{t("hitl.timeoutPolicy", "Timeout")}</p>
            <select
              value={hitl.timeoutPolicy ?? "WAIT_INDEFINITELY"}
              onChange={(e) => {
                const policy = e.target.value as GroupHitlConfig["timeoutPolicy"];
                patchHitl({ timeoutPolicy: policy });
                if (
                  requiresApprovalTimeout(policy) &&
                  !(timeoutDraft && isValidIsoDuration(timeoutDraft))
                ) {
                  setTimeoutDraft("PT15M");
                }
              }}
              className={inputCls}
              data-testid="group-hitl-timeout-policy"
            >
              <option value="WAIT_INDEFINITELY">{t("hitl.timeoutWaitIndefinitely", "Wait Indefinitely")}</option>
              <option value="AUTO_APPROVE">{t("hitl.timeoutAutoApprove", "Auto-Approve")}</option>
              <option value="AUTO_REJECT">{t("hitl.timeoutAutoReject", "Auto-Reject")}</option>
              <option value="ABORT">{t("hitl.timeoutAbort", "Abort")}</option>
            </select>
          </div>

          {/* Approval timeout (finite policies) */}
          {finite && (
            <div>
              <p className="mb-1 text-[10px] text-muted-foreground">{t("agentDetail.hitlApprovalTimeout", "Approval timeout (ISO-8601)")}</p>
              <input
                type="text"
                value={timeoutDraft}
                onChange={(e) => setTimeoutDraft(e.target.value)}
                placeholder="PT15M"
                className={`${inputCls} font-mono ${timeoutInvalid ? "border-destructive" : ""}`}
                data-testid="group-hitl-approval-timeout"
              />
              {timeoutInvalid && (
                <p className="mt-1 text-[10px] text-destructive">
                  {t("agentDetail.hitlTimeoutInvalid", "A finite policy needs a positive ISO-8601 duration, e.g. PT15M.")}
                </p>
              )}
            </div>
          )}

          <ApprovalContextEditor
            value={hitl.approvalContext}
            scope="group"
            onChange={(approvalContext) => patchHitl({ approvalContext })}
            idPrefix="group-approval-context"
          />

          <GroupHitlReviewFields
            value={hitl.review}
            phases={[...new Set(basePhases.filter((p) => approvalPhases.has(p.name)).map((p) => p.name))]}
            onChange={(review) => patchHitl({ review })}
          />

          <SlackNotifyField
            value={slackIntegration}
            onChange={setSlackIntegration}
            onInvalidChange={setSlackInvalid}
            subject="group"
          />

          {/* Granularity + on-rejection (TASK_FORCE only) */}
          {isTaskForce && (
            <>
              <div>
                <p className="mb-1 text-[10px] text-muted-foreground">{t("hitl.granularity", "Granularity")}</p>
                <select
                  value={hitl.granularity ?? "PHASE"}
                  onChange={(e) => patchHitl({ granularity: e.target.value as GroupHitlConfig["granularity"] })}
                  className={inputCls}
                  data-testid="group-hitl-granularity"
                >
                  <option value="PHASE">{t("hitl.granularityPhase", "Phase")}</option>
                  <option value="TASK">{t("hitl.granularityTask", "Task")}</option>
                </select>
              </div>
              {hitl.granularity === "TASK" && (
                <div>
                  <p className="mb-1 text-[10px] text-muted-foreground">{t("groups.hitlOnTaskRejection", "On rejection")}</p>
                  <select
                    value={hitl.onTaskRejection ?? "FAIL"}
                    onChange={(e) => patchHitl({ onTaskRejection: e.target.value as GroupHitlConfig["onTaskRejection"] })}
                    className={inputCls}
                    data-testid="group-hitl-on-rejection"
                  >
                    <option value="FAIL">{t("hitl.rejectionFail", "Fail the task")}</option>
                    <option value="RETRY">{t("hitl.rejectionRetry", "Retry the task")}</option>
                  </select>
                </div>
              )}
              {hitl.granularity === "TASK" && (
                <div>
                  <label className="flex items-center gap-2 text-xs text-foreground">
                    <input
                      type="checkbox"
                      checked={!!hitl.approvalCompletesBacklogTask}
                      onChange={(e) => patchHitl({ approvalCompletesBacklogTask: e.target.checked })}
                      className="h-3 w-3 rounded border-input accent-primary"
                      data-testid="group-hitl-approval-completes-backlog"
                    />
                    {t("groups.hitlApprovalCompletesBacklogTask", "Approval counts as done for the backlog")}
                  </label>
                  <p className="mt-0.5 text-[10px] text-muted-foreground">
                    {t(
                      "groups.hitlApprovalCompletesBacklogTaskHelp",
                      "Standing teams: a task a person approves stays done when the cadence run is written back, instead of returning to the backlog and running again. Timeout auto-approvals do not count.",
                    )}
                  </p>
                </div>
              )}
            </>
          )}
        </div>
      )}

      <section className="space-y-1.5 border-t border-border pt-2.5" data-testid="group-hitl-cadence">
        <h5 className="text-xs font-medium text-foreground">
          {t("groups.hitlCadence.title", "Standing team: scheduled runs")}
        </h5>
        <p className="text-[10px] text-muted-foreground">
          {t("groups.hitlCadence.hint", "Only for a team that works through a backlog on a schedule.")}
        </p>
        <div className="flex flex-wrap items-center gap-2">
          <label htmlFor={`${uid}-paused`} className="min-w-0 flex-1 text-xs text-foreground">
            {t("groups.hitlCadence.paused", "Paused runs that may wait while new ones start")}
          </label>
          <NumberInput
            id={`${uid}-paused`}
            integer
            min={0}
            max={MAX_PAUSED_CADENCE_RUNS}
            value={cadence.maxPausedCadenceRuns}
            onChange={(v) => setCadence((c) => ({ ...c, maxPausedCadenceRuns: v }))}
            placeholder="0"
            aria-describedby={`${uid}-paused-help`}
            className="h-8 w-20 rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            data-testid="group-hitl-max-paused"
          />
        </div>
        {cadenceInvalid && (
          <p role="alert" className="text-[10px] text-destructive" data-testid="group-hitl-max-paused-error">
            {t("groups.hitlCadence.pausedRange", "A whole number from 0 to {{max}}.", { max: MAX_PAUSED_CADENCE_RUNS })}
          </p>
        )}
        <p id={`${uid}-paused-help`} className="text-[10px] text-muted-foreground">
          {t(
            "groups.hitlCadence.pausedHelp",
            "0 (default): a run waiting for a person holds up every later run of this team. With a higher number the waiting run is set aside and the next run takes the remaining tasks. Every run set aside can still continue and cost money.",
          )}
        </p>
        <label className="flex items-center gap-2 text-xs text-foreground">
          <input
            type="checkbox"
            checked={cadence.stoppedRunKeepsFinishedTasks}
            onChange={(e) => setCadence((c) => ({ ...c, stoppedRunKeepsFinishedTasks: e.target.checked }))}
            aria-describedby={`${uid}-keep-help`}
            className="h-3 w-3 rounded border-input accent-primary"
            data-testid="group-hitl-keep-finished"
          />
          {t("groups.hitlCadence.keep", "A stopped run keeps the tasks it finished")}
        </label>
        <p id={`${uid}-keep-help`} className="text-[10px] text-muted-foreground">
          {t(
            "groups.hitlCadence.keepHelp",
            "Off (default): when a run is cancelled, times out or fails, all its tasks go back to the backlog. On: tasks that passed verification stay done and only the rest go back. Tasks a person approved stay done too if “Approval counts as done for the backlog” is on. If a person rejects a whole phase, everything goes back either way.",
          )}
        </p>
      </section>

      <div className="flex gap-2 pt-1">
        <Button
          size="sm"
          className="h-7 flex-1 text-xs"
          onClick={save}
          disabled={update.isPending || timeoutInvalid || noPhaseSelected || contextInvalid || reviewInvalid || slackInvalid || cadenceInvalid}
          data-testid="group-hitl-save"
        >
          {update.isPending ? <RefreshCw className="h-3 w-3 animate-spin me-1" /> : <Save className="h-3 w-3 me-1" />}
          {t("common.save", "Save")}
        </Button>
        <Button
          variant="outline"
          size="sm"
          className="h-7 text-xs"
          onClick={onDone}
          disabled={update.isPending}
          data-testid="group-hitl-cancel"
        >
          <X className="h-3 w-3 me-1" />
          {t("common.cancel", "Cancel")}
        </Button>
      </div>
    </div>
  );
}
