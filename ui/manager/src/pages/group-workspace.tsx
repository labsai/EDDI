import { useCallback, useMemo, useState } from "react";
import { useTranslation } from "react-i18next";
import { Link, useParams, useSearchParams } from "react-router-dom";
import {
  SquareKanban, ClipboardList, Plus, Trash2, RefreshCw, Users, DollarSign, CheckCircle2, Clock,
} from "lucide-react";
import { toast } from "sonner";
import { Badge, Button } from "@eddi/ui";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { ErrorState } from "@/components/shared/error-state";
import { BackLink } from "@/components/shared/back-link";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { HandoffInbox } from "@/components/groups/handoff-inbox";
import { HandoffOriginBadge } from "@/components/groups/handoff-origin-badge";
import { OriginBadge } from "@eddi/conversation/team";
import { useEnrichedChannelDescriptors } from "@/hooks/use-channels";
import { useWorkforceAccess } from "@eddi/app-kit/hooks/use-workforce-access";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { cn, formatUsd } from "@eddi/app-kit/lib/utils";
import { TeamBudgetCard } from "@eddi/app-kit/components/workforce/team-budget-card";
import { useGroup, useGroupDescriptors, useResolvedGroupVersion } from "@eddi/app-kit/hooks/use-groups";
import { EvidenceSheetsCard } from "@eddi/app-kit/components/groups/evidence-sheets";
import { useSpaces } from "@/hooks/use-spaces";
import { accessForDetail } from "@/lib/access";
import { useSchedules } from "@/hooks/use-schedules";
import { useAgentNames } from "@/hooks/use-agent-names";
import { useDeleteWorkspaceBacklogTask } from "@/hooks/use-team-handoffs";
import { BetDetails } from "@/components/groups/bet-details";
import { DueBetReviews } from "@/components/groups/due-bet-reviews";
import { LessonsPanel } from "@/components/groups/lessons-panel";
import { OutcomeAnalyticsPanel } from "@/components/groups/outcome-analytics";
import { TaskOutcomes } from "@/components/groups/task-outcomes";
import { useReviewBet } from "@/hooks/use-group-workspace";
import { BET_MAX_FIELD_CHARS } from "@/lib/api/group-workspace";
import {
  describeCron,
  formatInstantInZone,
  isValidCron,
  listTimeZones,
  type ScheduleConfiguration,
} from "@eddi/app-kit/lib/api/schedules";
import {
  useGroupWorkspace,
  useAddWorkspaceBacklogTask,
  useAddWorkspaceCadence,
  useDeleteWorkspaceCadence,
} from "@/hooks/use-group-workspace";
import {
  WORKSPACE_MAX_TASK_SUBJECT_LENGTH,
  WORKSPACE_MAX_TASK_DESCRIPTION_LENGTH,
  WORKSPACE_MAX_INPUT_TEMPLATE_LENGTH,
  NO_RUNNING_DISCUSSION,
} from "@/lib/api/group-workspace";

/** The backend's own task statuses, as labels a reader can read. */
const STATUS_FALLBACK: Record<string, string> = {
  PENDING: "Pending",
  ASSIGNED: "Assigned",
  IN_PROGRESS: "In progress",
  COMPLETED: "Completed",
  VERIFIED: "Verified",
  FAILED: "Failed",
  BLOCKED: "Blocked",
  AWAITING_APPROVAL: "Awaiting approval",
};

const STATUS_BADGE: Record<string, string> = {
  PENDING: "bg-muted text-muted-foreground",
  ASSIGNED: "bg-blue-500/10 text-blue-600",
  IN_PROGRESS: "bg-warn-500/10 text-warn-600",
  COMPLETED: "bg-sky-500/10 text-sky-600",
  VERIFIED: "bg-emerald-500/10 text-emerald-600",
  FAILED: "bg-destructive/10 text-destructive",
  BLOCKED: "bg-muted text-muted-foreground",
  AWAITING_APPROVAL: "bg-orange-500/10 text-orange-600",
};

/** The viewer's own IANA zone — what "9:00" means to them — or UTC when the runtime will not say. */
function browserTimeZone(): string {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
  } catch {
    return "UTC";
  }
}

/** Every zone the runtime knows, with UTC and the viewer's own always present. */
function timeZoneOptions(current: string): string[] {
  return [...new Set(["UTC", browserTimeZone(), current, ...listTimeZones()])].sort((a, b) =>
    a === "UTC" ? -1 : b === "UTC" ? 1 : a.localeCompare(b),
  );
}

export function GroupWorkspacePage() {
  const { id: groupId } = useParams<{ id: string }>();
  const [searchParams] = useSearchParams();
  const { t, i18n } = useTranslation();
  /**
   * `describeCron`'s own translator. Passing `undefined` localizes only the
   * weekday and month names — the sentences around them ("every Monday at
   * {{time}}") stay English. Same adapter the schedules page uses.
   */
  const describeT = useCallback(
    (key: string, fallback: string, vars?: Record<string, string>) =>
      t(key, { defaultValue: fallback, ...(vars ?? {}) }),
    [t],
  );
  // Same convention as the group detail page: the version rides on the URL.
  // Hardcoding 1 here read the group's FIRST version, so a renamed group showed
  // its original name in this page's header and back-link.
  // A missing ?version resolves to the group's CURRENT version, never to 1 (a
  // bare link then opened the first version and its back-link carried it on).
  const version = useResolvedGroupVersion(groupId, searchParams.get("version"));
  const versionQuery = version !== undefined ? `?version=${version}` : "";
  // For a link with a query of its own. Behind a literal "?" so that
  // route-integrity.test.ts can still resolve the path.
  const versionParam = version !== undefined ? `version=${version}&` : "";
  const { data: groupConfig } = useGroup(version !== undefined ? groupId || "" : "", version);
  // Lessons are read and configured from the group's CURRENT version on the
  // backend, so whether to show them is too: a version-less link (read as
  // version 1) or a link to an older version hid the panel of a group that
  // added lessonConfig later. Same query as above when the URL is current.
  const currentVersion = useResolvedGroupVersion(groupId, null);
  const { data: currentGroupConfig } = useGroup(currentVersion !== undefined ? groupId || "" : "", currentVersion);
  const { data: workspace, isLoading, isError, error, refetch } = useGroupWorkspace(groupId);
  // The handoff inbox decisions and the backlog delete need EDIT on the group; hide them when
  // the caller is known to lack it. While the answer is not in (access.known false) the
  // buttons stay, and the backend still refuses a caller without EDIT.
  const { data: groupDescriptors } = useGroupDescriptors(10, 0, groupId ?? "");
  const workspacesEnforced = useSpaces().enforcement;
  const access = accessForDetail(groupDescriptors, groupId, workspacesEnforced);
  const readOnly = access.known && !access.canEdit;

  /**
   * The schedule rows the cadences point at.
   *
   * `Cadence` carries a `scheduleRef` and nothing about when it runs — the cron
   * expression and time zone live only on the paired row in the schedule store.
   * So a cadence list showed a column of UUIDs: you could not tell which one was
   * the Monday 9am run, or which of three to delete. One list call joins them.
   */
  const { data: schedules } = useSchedules();
  const scheduleById = useMemo(() => {
    const map = new Map<string, ScheduleConfiguration>();
    for (const schedule of schedules ?? []) {
      if (schedule.id) map.set(schedule.id, schedule);
    }
    return map;
  }, [schedules]);

  /** agentId → the name the group calls that member, for the stats table. */
  const memberNames = useMemo(() => {
    const map = new Map<string, string>();
    for (const member of groupConfig?.members ?? []) {
      if (member.displayName) map.set(member.agentId, member.displayName);
    }
    return map;
  }, [groupConfig]);
  const addTask = useAddWorkspaceBacklogTask(groupId);
  const addCadence = useAddWorkspaceCadence(groupId);
  const deleteCadence = useDeleteWorkspaceCadence(groupId);
  const deleteTask = useDeleteWorkspaceBacklogTask(groupId);
  const reviewBet = useReviewBet(groupId);
  const { nameOf: agentName } = useAgentNames();
  // A task a source watch filed names the watch by its integration id: read the watches' names only then.
  const fromWatch = [...(workspace?.handoffs?.inbox ?? []).map((item) => item.origin), ...Object.values(workspace?.handoffs?.origins ?? {})].some(
    (origin) => origin?.sourceKind === "WATCH",
  );
  const { canAuthor } = useWorkforceAccess();
  const watches = useEnrichedChannelDescriptors(100, 0, "", fromWatch && canAuthor);
  const nameOf = (id: string) => watches.data?.find((channel) => channel.id === id)?.name || agentName(id);

  const [subject, setSubject] = useState("");
  const [description, setDescription] = useState("");
  const [priority, setPriority] = useState(0);
  const [taskError, setTaskError] = useState<string | null>(null);
  // A bet is optional: the fields below are sent only when "File as a bet" is open.
  const [asBet, setAsBet] = useState(false);
  const [hypothesis, setHypothesis] = useState("");
  const [metric, setMetric] = useState("");
  const [target, setTarget] = useState("");
  const [reviewDate, setReviewDate] = useState("");

  const [cron, setCron] = useState("");
  // Default to where the viewer is, not UTC: "0 9 * * MON" is read as 9am local.
  const [timeZone, setTimeZone] = useState(browserTimeZone);
  const timeZones = useMemo(() => timeZoneOptions(timeZone), [timeZone]);
  const [inputTemplate, setInputTemplate] = useState("");
  const [maxPerRun, setMaxPerRun] = useState(5);
  const [maxCostPerRun, setMaxCostPerRun] = useState("");
  const [cadenceError, setCadenceError] = useState<string | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<string | null>(null);
  const [deleteTaskTarget, setDeleteTaskTarget] = useState<string | null>(null);

  function handleAddTask() {
    setTaskError(null);
    if (!subject.trim()) return;
    if (asBet && (!hypothesis.trim() || !metric.trim() || !reviewDate)) {
      setTaskError(t("groupLearning.betIncomplete", "A bet needs a hypothesis, a metric and a review date."));
      return;
    }
    addTask.mutate(
      {
        subject: subject.trim(),
        description: description.trim() || undefined,
        priority,
        ...(asBet ? { hypothesis: hypothesis.trim(), metric: metric.trim(), target: target.trim() || undefined, reviewDate } : {}),
      },
      {
        onSuccess: () => {
          toast.success(t("groupWorkspace.taskAdded", "Task added to the backlog"));
          setSubject("");
          setDescription("");
          setPriority(0);
          setAsBet(false);
          setHypothesis("");
          setMetric("");
          setTarget("");
          setReviewDate("");
        },
        onError: (err) => setTaskError(getErrorMessage(err)),
      },
    );
  }

  function handleAddCadence() {
    setCadenceError(null);
    if (!cron.trim()) return;
    // The backend does not validate maxCostPerRun at all (nullable Double, no
    // bounds), so a negative or non-numeric value would be persisted verbatim
    // and then min()'d against the group ceiling — silently capping every run
    // at a nonsense budget. Refuse it here instead.
    // The backend answers a blank or unparseable cron with a 400. Saying so
    // before the round trip is the same information sooner, and the parser is
    // already here for the description below the field.
    if (!isValidCron(cron.trim())) {
      setCadenceError(
        t("groupWorkspace.cronInvalid", "That is not a valid cron expression."),
      );
      return;
    }
    const parsedCost = maxCostPerRun.trim() ? Number(maxCostPerRun) : undefined;
    if (parsedCost !== undefined && (!Number.isFinite(parsedCost) || parsedCost < 0)) {
      setCadenceError(
        t("groupWorkspace.maxCostInvalid", "Max cost per run must be a number of 0 or more."),
      );
      return;
    }
    // The backend rejects an oversized template with a 400 whose message names
    // the cap; saying so before the round trip is the same information sooner.
    if (inputTemplate.trim().length > WORKSPACE_MAX_INPUT_TEMPLATE_LENGTH) {
      setCadenceError(
        t("groupWorkspace.inputTemplateTooLong", "The prompt template is limited to {{max}} characters.", {
          max: WORKSPACE_MAX_INPUT_TEMPLATE_LENGTH,
        }),
      );
      return;
    }
    addCadence.mutate(
      {
        cronExpression: cron.trim(),
        timeZone: timeZone.trim() || "UTC",
        inputTemplate: inputTemplate.trim() || undefined,
        maxBacklogTasksPerRun: maxPerRun,
        maxCostPerRun: parsedCost,
      },
      {
        onSuccess: () => {
          toast.success(t("groupWorkspace.cadenceAdded", "Cadence added"));
          setCron("");
          setInputTemplate("");
        },
        onError: (err) => setCadenceError(getErrorMessage(err)),
      },
    );
  }

  if (isLoading) {
    return (
      <div className="space-y-4">
        <Skeleton className="h-8 w-1/3" />
        <Skeleton className="h-64 w-full" />
      </div>
    );
  }

  if (isError || !workspace) {
    return (
      <div className="space-y-4">
        <BackLink to={`/manage/groups/${groupId}${versionQuery}`} label={t("groupWorkspace.backToGroup", "Back to group")} />
        <ErrorState error={error} message={t("common.error")} onRetry={() => refetch()} retryLabel={t("common.retry")} />
      </div>
    );
  }

  const isRunning = workspace.runningDiscussionId !== NO_RUNNING_DISCUSSION;
  const inputCls =
    "w-full rounded-lg border border-input bg-background px-3 py-2 text-sm placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring";

  return (
    <div className="space-y-6">
      <div className="space-y-2">
        <BackLink to={`/manage/groups/${groupId}${versionQuery}`} label={groupConfig?.name || t("groupWorkspace.backToGroup", "Back to group")} />
        <h1 className="flex items-center gap-2 text-3xl font-bold text-foreground">
          <SquareKanban className="h-8 w-8 text-primary" />
          {t("groupWorkspace.title", "Standing Team Workspace")}
        </h1>
        <p className="text-muted-foreground">
          {t(
            "groupWorkspace.subtitle",
            "A persistent backlog and recurring cadences this group runs unattended, on a schedule.",
          )}
        </p>
      </div>

      {isRunning && (
        <div
          className="flex items-center gap-2 rounded-lg border border-warn-500/30 bg-warn-500/5 p-3 text-sm text-warn-700 dark:text-warn-400"
          data-testid="workspace-running-banner"
        >
          <RefreshCw className="h-4 w-4 animate-spin" aria-hidden="true" />
          {t("groupWorkspace.cadenceRunning", "A cadence-run discussion is currently in progress.")}
        </div>
      )}

      {(workspace.parkedRuns?.length ?? 0) > 0 && (
        <section className="rounded-lg border border-warn-500/30 bg-warn-500/5 p-3" data-testid="workspace-parked-runs">
          <h3 className="flex items-center gap-2 text-sm font-semibold text-foreground">
            <Clock className="h-4 w-4 text-warn-600 dark:text-warn-400" aria-hidden="true" />
            {t("groupWorkspace.parkedRuns.title", "Runs set aside, waiting for a person")}
          </h3>
          <p className="mt-0.5 text-xs text-muted-foreground">
            {t(
              "groupWorkspace.parkedRuns.hint",
              "New runs start in the meantime. Each of these keeps its tasks until somebody decides.",
            )}
          </p>
          <ul className="mt-2 space-y-1.5">
            {workspace.parkedRuns!.map((run) => (
              <li key={run.discussionId} className="flex flex-wrap items-center gap-x-3 gap-y-0.5 text-xs">
                <Link
                  to={`/manage/groups/${groupId}?${versionParam}conversation=${encodeURIComponent(run.discussionId)}`}
                  className="font-medium text-primary hover:underline"
                  data-testid="parked-run-open"
                >
                  {t("groupWorkspace.parkedRuns.open", "Open discussion")}
                </Link>
                {run.claimedAt && (
                  <span className="text-muted-foreground">
                    {t("groupWorkspace.parkedRuns.since", "since {{date}}", { date: new Date(run.claimedAt).toLocaleString(i18n.language) })}
                  </span>
                )}
                {run.pulledTaskIds.length > 0 && (
                  <span className="min-w-0 break-words text-foreground">
                    {t("groupWorkspace.parkedRuns.tasks", "Tasks: {{names}}", {
                      names: run.pulledTaskIds
                        .map((id) => workspace.backlog.tasks.find((task) => task.id === id)?.subject ?? id)
                        .join(", "),
                    })}
                  </span>
                )}
              </li>
            ))}
          </ul>
        </section>
      )}

      {/* Metrics */}
      <div className="grid grid-cols-2 gap-3 sm:grid-cols-4" data-testid="workspace-metrics">
        <MetricCard icon={<ClipboardList className="h-4 w-4" />} label={t("groupWorkspace.discussions", "Discussions")} value={String(workspace.metrics.discussions)} />
        <MetricCard icon={<CheckCircle2 className="h-4 w-4" />} label={t("groupWorkspace.tasksVerified", "Tasks Verified")} value={String(workspace.metrics.tasksVerified)} />
        <MetricCard icon={<DollarSign className="h-4 w-4" />} label={t("groupWorkspace.totalCost", "Total Cost")} value={formatUsd(workspace.metrics.totalCost)} />
        <MetricCard
          icon={<Clock className="h-4 w-4" />}
          label={t("groupWorkspace.lastRun", "Last Run")}
          value={workspace.metrics.lastRunAt ? new Date(workspace.metrics.lastRunAt).toLocaleString() : t("groupWorkspace.never", "Never")}
        />
      </div>

      {groupId && <TeamBudgetCard groupId={groupId} />}

      {Object.keys(workspace.metrics.perMemberStats).length > 0 && (
        <div className="rounded-xl border border-border bg-card p-4">
          <h3 className="mb-2 flex items-center gap-1.5 text-sm font-semibold text-foreground">
            <Users className="h-4 w-4" />
            {t("groupWorkspace.perMemberStats", "Per-member reliability")}
          </h3>
          <div className="overflow-x-auto">
          <table className="w-full text-sm">
            <thead>
              <tr className="text-start text-xs text-muted-foreground">
                <th scope="col" className="py-1 text-start font-medium">{t("groupWorkspace.member", "Member")}</th>
                <th scope="col" className="py-1 text-end font-medium">{t("groupWorkspace.verified", "Verified")}</th>
                <th scope="col" className="py-1 text-end font-medium">{t("groupWorkspace.failed", "Failed")}</th>
              </tr>
            </thead>
            <tbody>
              {Object.entries(workspace.metrics.perMemberStats).map(([agentId, stats]) => (
                <tr key={agentId} className="border-t border-border">
                  {/* The group knows what it calls this member; a raw agent id
                      makes the table unreadable. The id stays as the tooltip,
                      because it is what the API and the logs use. */}
                  <td className="py-1.5 text-xs text-foreground" title={agentId}>
                    {memberNames.get(agentId) ?? agentId}
                  </td>
                  <td className="py-1.5 text-end text-emerald-600">{stats.tasksVerified}</td>
                  <td className="py-1.5 text-end text-destructive">{stats.tasksFailed}</td>
                </tr>
              ))}
            </tbody>
          </table>
          </div>
        </div>
      )}

      {/* Cross-team handoff: work other teams or agents want to hand to this one */}
      <HandoffInbox groupId={groupId!} items={workspace.handoffs?.inbox ?? []} nameOf={nameOf} readOnly={readOnly} />

      <DueBetReviews groupId={groupId!} readOnly={readOnly} />
      {groupConfig?.outcomeConfig && <OutcomeAnalyticsPanel groupId={groupId!} />}
      {currentGroupConfig?.lessonConfig && <LessonsPanel groupId={groupId!} readOnly={readOnly} />}

      {/* Backlog */}
      <div className="rounded-xl border border-border bg-card p-4" data-testid="workspace-backlog">
        <h3 className="mb-3 flex items-center justify-between text-sm font-semibold text-foreground">
          <span>{t("groupWorkspace.backlogTitle", "Backlog ({{count}})", { count: workspace.backlog.tasks.length })}</span>
        </h3>
        <p className="mb-3 text-xs text-muted-foreground" data-testid="workspace-backlog-note">
          {t(
            "groupWorkspace.backlogNote",
            "Each cadence run picks the highest-priority tasks first (P5 before P1). A task cannot be edited once it is added; a run completes it, or you can delete it.",
          )}
        </p>

        <div className="mb-3 space-y-2">
          {workspace.backlog.tasks.length === 0 ? (
            <p className="text-xs text-muted-foreground">{t("groupWorkspace.backlogEmpty", "No backlog tasks yet.")}</p>
          ) : (
            workspace.backlog.tasks.map((task) => (
              <div key={task.id} className="rounded-lg border border-border bg-secondary/20 p-2.5" data-testid={`backlog-task-${task.id}`}>
                <div className="flex items-center gap-2">
                  <span className="flex-1 text-xs font-medium text-foreground">{task.subject}</span>
                  <HandoffOriginBadge origin={workspace.handoffs?.origins?.[task.id]} nameOf={nameOf} />
                  <OriginBadge origin={task.origin} />
                  <span className={cn("rounded-full px-1.5 py-0 text-[9px] font-medium", STATUS_BADGE[task.status] ?? "bg-muted")}>
                    {t(`groups.taskStatus.${task.status}`, STATUS_FALLBACK[task.status] ?? task.status)}
                  </span>
                  <span
                    className="text-[10px] text-muted-foreground"
                    title={t("groupWorkspace.priorityTitle", "Priority {{n}} — higher numbers are picked first", { n: task.priority })}
                    data-testid={`backlog-task-priority-${task.id}`}
                  >
                    P{task.priority}
                  </span>
                  {!readOnly && (
                    <button
                      type="button"
                      className="text-muted-foreground hover:text-destructive"
                      title={t("teamHandoff.deleteTask", "Delete this task")}
                      aria-label={t("teamHandoff.deleteTask", "Delete this task")}
                      onClick={() => setDeleteTaskTarget(task.id)}
                      data-testid={`backlog-task-delete-${task.id}`}
                    >
                      <Trash2 className="h-3 w-3" />
                    </button>
                  )}
                </div>
                {task.description && <p className="mt-1 text-[10px] text-muted-foreground line-clamp-2">{task.description}</p>}
                {(workspace.backlogFeedback ?? [])
                  .filter((f) => f.taskId === task.id)
                  .map((f, i) => (
                    <div
                      key={`${f.runId}-${i}`}
                      className="mt-1 border-s-2 border-border ps-2 text-[10px] text-muted-foreground"
                      data-testid={`backlog-feedback-${task.id}-${i}`}
                    >
                      <div className="flex items-center gap-1.5 font-medium">
                        <span>{t("groupWorkspace.feedbackRun", "Retry feedback, run {{run}}", { run: f.runId })}</span>
                        {f.verified && (
                          <Badge variant="outline" data-testid={`backlog-feedback-verified-${task.id}-${i}`}>
                            {t("groupWorkspace.feedbackVerified", "Verified")}
                          </Badge>
                        )}
                      </div>
                      <p className="whitespace-pre-wrap break-words">{f.text}</p>
                    </div>
                  ))}
                {task.bet && (
                  <BetDetails
                    taskId={task.id}
                    bet={task.bet}
                    readOnly={readOnly}
                    pending={reviewBet.isPending}
                    onReview={(taskId, rescheduleTo) => reviewBet.mutate({ taskId, rescheduleTo })}
                  />
                )}
                {groupConfig?.outcomeConfig && <TaskOutcomes groupId={groupId!} taskId={task.id} />}
              </div>
            ))
          )}
        </div>

        <div className="space-y-2 border-t border-border pt-3">
          <label htmlFor="workspace-task-subject" className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("groupWorkspace.taskSubjectLabel", "Subject")}
          </label>
          <input
            id="workspace-task-subject"
            value={subject}
            onChange={(e) => setSubject(e.target.value)}
            placeholder={t("groupWorkspace.taskSubjectPlaceholder", "Task subject")}
            maxLength={WORKSPACE_MAX_TASK_SUBJECT_LENGTH}
            className={inputCls}
            data-testid="workspace-task-subject"
          />
          <label htmlFor="workspace-task-description" className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("groupWorkspace.taskDescriptionLabel", "Description")}
          </label>
          <textarea
            id="workspace-task-description"
            value={description}
            onChange={(e) => setDescription(e.target.value)}
            placeholder={t("groupWorkspace.taskDescriptionPlaceholder", "Description (optional)")}
            maxLength={WORKSPACE_MAX_TASK_DESCRIPTION_LENGTH}
            rows={2}
            className={cn(inputCls, "resize-none")}
            data-testid="workspace-task-description"
          />
          <label className="flex items-center gap-2 text-xs text-muted-foreground">
            <input type="checkbox" checked={asBet} onChange={(e) => setAsBet(e.target.checked)} data-testid="workspace-task-as-bet" />
            {t("groupLearning.betToggle", "File as a bet")}
          </label>
          {asBet && (
            <div className="space-y-2 rounded-lg border border-dashed border-primary/40 p-2" data-testid="workspace-bet-fields">
              <input
                value={hypothesis}
                onChange={(e) => setHypothesis(e.target.value)}
                aria-label={t("groupLearning.betHypothesis", "Hypothesis")}
                placeholder={t("groupLearning.betHypothesisPlaceholder", "Hypothesis: what do you believe this will achieve?")}
                maxLength={BET_MAX_FIELD_CHARS}
                className={inputCls}
                data-testid="workspace-bet-hypothesis"
              />
              <div className="grid grid-cols-1 gap-2 sm:grid-cols-3">
                <input
                  value={metric}
                  onChange={(e) => setMetric(e.target.value)}
                  aria-label={t("groupLearning.betMetric", "Metric")}
                  placeholder={t("groupLearning.betMetricPlaceholder", "Metric, e.g. replies_received")}
                  maxLength={BET_MAX_FIELD_CHARS}
                  className={inputCls}
                  data-testid="workspace-bet-metric"
                />
                <input
                  value={target}
                  onChange={(e) => setTarget(e.target.value)}
                  aria-label={t("groupLearning.betTarget", "Target")}
                  placeholder={t("groupLearning.betTargetPlaceholder", "Target, e.g. >= 5 (optional)")}
                  maxLength={BET_MAX_FIELD_CHARS}
                  className={inputCls}
                  data-testid="workspace-bet-target"
                />
                <input
                  type="date"
                  value={reviewDate}
                  onChange={(e) => setReviewDate(e.target.value)}
                  aria-label={t("groupLearning.betReviewDate", "Review date")}
                  className={inputCls}
                  data-testid="workspace-bet-review-date"
                />
              </div>
            </div>
          )}
          <div className="flex items-center gap-2">
            <label htmlFor="workspace-task-priority" className="text-xs text-muted-foreground">
              {t("groupWorkspace.priority", "Priority")}
            </label>
            <input
              id="workspace-task-priority"
              type="number"
              value={priority}
              onChange={(e) => setPriority(Number(e.target.value) || 0)}
              aria-describedby="workspace-task-priority-hint"
              className="w-20 rounded-lg border border-input bg-background px-2 py-1 text-sm"
              data-testid="workspace-task-priority"
            />
            <Button
              size="sm"
              className="ms-auto"
              onClick={handleAddTask}
              disabled={!subject.trim() || addTask.isPending}
              data-testid="workspace-add-task"
            >
              <Plus className="h-3.5 w-3.5" />
              {t("groupWorkspace.addTask", "Add Task")}
            </Button>
          </div>
          <p id="workspace-task-priority-hint" className="text-[10px] text-muted-foreground">
            {t("groupWorkspace.priorityHint", "Higher numbers are picked first by a cadence run. 0 is the default.")}
          </p>
          {taskError && <p className="text-xs text-destructive" data-testid="workspace-task-error">{taskError}</p>}
        </div>
      </div>

      <EvidenceSheetsCard groupId={groupId || ""} />

      {/* Cadences */}
      <div className="rounded-xl border border-border bg-card p-4" data-testid="workspace-cadences">
        <h3 className="mb-3 text-sm font-semibold text-foreground">
          {t("groupWorkspace.cadencesTitle", "Cadences ({{count}})", { count: workspace.cadences.length })}
        </h3>

        <div className="mb-3 space-y-2">
          {workspace.cadences.length === 0 ? (
            <p className="text-xs text-muted-foreground">{t("groupWorkspace.cadencesEmpty", "No recurring cadences configured yet.")}</p>
          ) : (
            workspace.cadences.map((cadence) => (
              <div
                key={cadence.cadenceId}
                className="flex items-center gap-2 rounded-lg border border-border bg-secondary/20 p-2.5"
                data-testid={`cadence-${cadence.cadenceId}`}
              >
                <div className="min-w-0 flex-1 text-xs">
                  {(() => {
                    const schedule = scheduleById.get(cadence.scheduleRef);
                    const cron = schedule?.cronExpression;
                    const zone = schedule?.timeZone || "UTC";
                    const described = cron
                      ? describeCron(cron, describeT, i18n.language)
                      : null;
                    return (
                      <>
                        <p className="font-medium text-foreground" data-testid={`cadence-when-${cadence.cadenceId}`}>
                          {described ?? cron ?? t("groupWorkspace.scheduleUnknown", "Schedule unavailable")}
                        </p>
                        <p className="text-[10px] text-muted-foreground">
                          {cron && <span className="font-mono me-1.5">{cron}</span>}
                          {/* Only when the schedule was actually read: "Schedule
                              unavailable / UTC" states a zone we do not know. */}
                          {schedule && <span>{zone}</span>}
                          {schedule?.nextFire != null && (
                            <span className="ms-1.5">
                              {t("groupWorkspace.nextRun", "next {{when}}", {
                                when: formatInstantInZone(schedule.nextFire, zone),
                              })}
                            </span>
                          )}
                        </p>
                      </>
                    );
                  })()}
                  <p className="text-muted-foreground">
                    {t("groupWorkspace.cadenceSummary", {
                      defaultValue: "up to {{max}} task/run",
                      defaultValue_other: "up to {{max}} tasks/run",
                      // `count` picks the form, `max` fills the placeholder.
                      count: cadence.maxBacklogTasksPerRun,
                      max: cadence.maxBacklogTasksPerRun,
                    })}
                    {cadence.maxCostPerRun != null && ` · ${formatUsd(cadence.maxCostPerRun)}/run`}
                    {` · ${t("groupWorkspace.createdBy", "by {{who}}", { who: cadence.createdBy })}`}
                  </p>
                </div>
                <button
                  type="button"
                  onClick={() => setDeleteTarget(cadence.cadenceId)}
                  className="rounded-md p-1.5 text-muted-foreground hover:text-destructive hover:bg-destructive/10 transition-colors"
                  title={t("common.delete")}
                  aria-label={t("common.delete")}
                  data-testid={`delete-cadence-${cadence.cadenceId}`}
                >
                  <Trash2 className="h-3.5 w-3.5" />
                </button>
              </div>
            ))
          )}
        </div>

        <div className="space-y-2 border-t border-border pt-3">
          <div className="grid grid-cols-2 gap-2">
            <div>
              <label htmlFor="workspace-cron" className="mb-0.5 block text-[10px] text-muted-foreground">
                {t("groupWorkspace.cronLabel", "Cron expression")}
              </label>
              <input
                id="workspace-cron"
                value={cron}
                onChange={(e) => setCron(e.target.value)}
                placeholder={t("groupWorkspace.cronPlaceholder", "e.g. 0 9 * * MON")}
                className={inputCls}
                aria-describedby="workspace-cron-hint"
                data-testid="workspace-cron-input"
              />
              {/* What the expression means, while it is being typed — five
                  numbers are not something to have to decode after saving. */}
              <p
                id="workspace-cron-hint"
                className="mt-0.5 text-[10px] text-muted-foreground"
                data-testid="workspace-cron-hint"
              >
                {cron.trim()
                  ? (describeCron(cron.trim(), describeT, i18n.language) ??
                    t("groupWorkspace.cronInvalid", "That is not a valid cron expression."))
                  : "\u00a0"}
              </p>
            </div>
            <div>
              <label htmlFor="workspace-timezone" className="mb-0.5 block text-[10px] text-muted-foreground">
                {t("groupWorkspace.timeZoneLabel", "Time zone")}
              </label>
              <select
                id="workspace-timezone"
                value={timeZone}
                onChange={(e) => setTimeZone(e.target.value)}
                className={inputCls}
                data-testid="workspace-timezone-input"
              >
                {timeZones.map((zone) => (
                  <option key={zone} value={zone}>
                    {zone}
                  </option>
                ))}
              </select>
            </div>
          </div>
          <label htmlFor="workspace-input-template" className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("groupWorkspace.inputTemplateLabel", "Prompt template")}
          </label>
          <textarea
            id="workspace-input-template"
            value={inputTemplate}
            onChange={(e) => setInputTemplate(e.target.value)}
            placeholder={t("groupWorkspace.inputTemplatePlaceholder", "Prompt template for each run (optional — a plain backlog listing is used otherwise)")}
            maxLength={WORKSPACE_MAX_INPUT_TEMPLATE_LENGTH}
            rows={2}
            className={cn(inputCls, "resize-none")}
            data-testid="workspace-input-template"
          />
          <div className="grid grid-cols-2 gap-2">
            <div>
              <label htmlFor="workspace-max-per-run" className="mb-0.5 block text-[10px] text-muted-foreground">
                {t("groupWorkspace.maxPerRunLabel", "Max tasks / run")}
              </label>
              <input
                id="workspace-max-per-run"
                type="number"
                min={1}
                value={maxPerRun}
                onChange={(e) => {
                  const v = Math.trunc(Number(e.target.value));
                  setMaxPerRun(Number.isFinite(v) && v > 0 ? v : 1);
                }}
                className={inputCls}
                data-testid="workspace-max-per-run"
              />
            </div>
            <div>
              <label htmlFor="workspace-max-cost" className="mb-0.5 block text-[10px] text-muted-foreground">
                {t("groupWorkspace.maxCostLabel", "Max cost / run ($, optional)")}
              </label>
              <input
                id="workspace-max-cost"
                type="number"
                min={0}
                step="0.01"
                value={maxCostPerRun}
                onChange={(e) => setMaxCostPerRun(e.target.value)}
                placeholder={t("groupWorkspace.maxCostPlaceholder", "group default")}
                className={inputCls}
                data-testid="workspace-max-cost"
              />
            </div>
          </div>
          <Button
            size="sm"
            onClick={handleAddCadence}
            disabled={!cron.trim() || addCadence.isPending}
            data-testid="workspace-add-cadence"
          >
            <Plus className="h-3.5 w-3.5" />
            {t("groupWorkspace.addCadence", "Add Cadence")}
          </Button>
          {cadenceError && <p className="text-xs text-destructive" data-testid="workspace-cadence-error">{cadenceError}</p>}
        </div>
      </div>

      <AlertDialog
        open={deleteTaskTarget !== null}
        onOpenChange={(open) => !open && setDeleteTaskTarget(null)}
        title={t("teamHandoff.deleteTaskTitle", "Delete this task?")}
        description={t(
          "teamHandoff.deleteTaskDesc",
          "It leaves the backlog for good. A task a cadence run is working right now cannot be deleted.",
        )}
        confirmLabel={t("common.delete")}
        cancelLabel={t("common.cancel")}
        variant="destructive"
        isPending={deleteTask.isPending}
        onConfirm={() => {
          if (deleteTaskTarget) {
            deleteTask.mutate(deleteTaskTarget, {
              onSuccess: () => toast.success(t("teamHandoff.taskDeleted", "Task deleted")),
              onError: (err) => toast.error(getErrorMessage(err)),
            });
          }
          setDeleteTaskTarget(null);
        }}
      />

      <AlertDialog
        open={deleteTarget !== null}
        onOpenChange={(open) => !open && setDeleteTarget(null)}
        title={t("groupWorkspace.confirmDeleteCadenceTitle", "Delete this cadence?")}
        description={t("groupWorkspace.confirmDeleteCadenceDesc", "This stops its scheduled runs. Already-run discussions are not affected.")}
        confirmLabel={t("common.delete")}
        cancelLabel={t("common.cancel")}
        variant="destructive"
        isPending={deleteCadence.isPending}
        onConfirm={() => {
          if (deleteTarget) {
            deleteCadence.mutate(deleteTarget, {
              onSuccess: () => toast.success(t("groupWorkspace.cadenceDeleted", "Cadence deleted")),
              onError: (err) => toast.error(getErrorMessage(err)),
            });
          }
          setDeleteTarget(null);
        }}
      />
    </div>
  );
}

function MetricCard({ icon, label, value }: { icon: React.ReactNode; label: string; value: string }) {
  return (
    <div className="rounded-xl border border-border bg-card p-3">
      <div className="flex items-center gap-1.5 text-[10px] font-medium uppercase tracking-wider text-muted-foreground">
        {icon}
        {label}
      </div>
      <p className="mt-1 text-lg font-bold text-foreground">{value}</p>
    </div>
  );
}
