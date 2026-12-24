import { api } from "@eddi/app-kit/lib/api-client";
import type { SharedTaskList, TaskItem } from "@eddi/app-kit/lib/api/groups";
import { seg } from "@eddi/app-kit/lib/api/path-segment";
import type { WorkspaceHandoffs } from "@eddi/app-kit/lib/api/team-handoffs";

// ─────────────────────────────────────────────────────────────────
// I13 — standing teams: a persistent workspace (backlog + metrics +
// cadences) bolted onto a group, run unattended by a scheduler.
// ─────────────────────────────────────────────────────────────────

// Backend caps the UI does not enforce itself (the server rejects past them):
// `GroupWorkspace.MAX_BACKLOG_SIZE` = 200, `RestGroupWorkspace.MAX_CADENCES_PER_WORKSPACE`
// = 20, and `GroupWorkspace.DEFAULT_MAX_BACKLOG_TASKS_PER_RUN` = 5 (used when a
// cadence's own value is non-positive).

/** Backend `RestGroupWorkspace.MAX_INPUT_TEMPLATE_LENGTH`. */
export const WORKSPACE_MAX_INPUT_TEMPLATE_LENGTH = 4000;
/** Backend `SharedTaskList.MAX_AGENT_TASK_SUBJECT_LENGTH` — same cap the addBacklogTask endpoint enforces. */
export const WORKSPACE_MAX_TASK_SUBJECT_LENGTH = 200;
/** Backend `SharedTaskList.MAX_AGENT_TASK_DESCRIPTION_LENGTH`. */
export const WORKSPACE_MAX_TASK_DESCRIPTION_LENGTH = 4000;

/** Sentinel `runningDiscussionId` value meaning "no cadence run is currently in flight" — backend `GroupWorkspace.NO_RUNNING_DISCUSSION`. */
export const NO_RUNNING_DISCUSSION = "";

/**
 * A recurring, scheduled discussion that pulls from the team's own backlog
 * (I13). Its fire-time state (next/last fire, enabled) lives on a PAIRED
 * `ScheduleConfiguration` row in the SAME generic schedule store used by Dream
 * consolidation and plain cron triggers — discriminated by
 * `metadata.teamCadenceType === "team_cadence"` — never a bespoke schedule type.
 * That row is read-only observability for this UI; every mutation must go
 * through `addWorkspaceCadence`/`deleteWorkspaceCadence` below, never the
 * generic `/schedulestore/schedules` endpoints, or `GroupWorkspace.cadences` and
 * the schedule store fall out of sync.
 */
export interface Cadence {
  cadenceId: string;
  /** Id of the paired row in the generic `/schedulestore/schedules` collection. */
  scheduleRef: string;
  /** Qute template rendered over the pulled backlog tasks at fire time. `null` falls back to a plain task listing. */
  inputTemplate: string | null;
  /** Top-N backlog tasks (by priority, descending) pulled per fire. Non-positive falls back to the default (5). */
  maxBacklogTasksPerRun: number;
  /** Dollar ceiling for one fire's discussion. `null` defers entirely to the group's own `protocol.maxCostPerDiscussion` — when both are set, the tighter of the two wins. */
  maxCostPerRun: number | null;
  /** The principal every fire of this cadence runs the discussion as — fixed at cadence-creation time, not the identity of whoever is currently viewing the workspace. */
  createdBy: string;
}

/** Per-member reliability counters (I13) — RECORDING only; nothing in v1 routes, weights, or filters assignment on these numbers. */
export interface MemberStats {
  tasksVerified: number;
  /** Kept done because a person approved them (`hitlConfig.approvalCompletesBacklogTask`); absent on older documents. */
  tasksApproved?: number;
  tasksFailed: number;
}

/** Aggregate stats for a standing team's workspace (I13), updated after every cadence fire settles (success or failure). */
export interface WorkspaceMetrics {
  discussions: number;
  tasksVerified: number;
  /** Kept done because a person approved them (`hitlConfig.approvalCompletesBacklogTask`); absent on older documents. */
  tasksApproved?: number;
  totalCost: number;
  lastRunAt: string | null;
  perMemberStats: Record<string, MemberStats>;
}

/**
 * One cadence run's retry feedback on a backlog task (backend
 * `GroupWorkspace.BacklogFeedback`), kept beside the task's description. The text
 * is model-written: render it as plain text only.
 */
export interface BacklogFeedback {
  taskId: string;
  /** The cadence discussion that left it. */
  runId: string;
  text: string;
  /** The agent whose text it is, or `null` when none wrote it (a person, an approver's edit, the engine). */
  authorAgentId: string | null;
  /** Whether a reader required peer verification when it was written. */
  verified: boolean;
}

/** Backend `GroupWorkspace.ParkedRun`: a paused cadence run that keeps the backlog tasks it pulled. */
export interface ParkedRun {
  discussionId: string;
  claimedAt?: string | null;
  pulledTaskIds: string[];
}

/**
 * A group's standing-team workspace (I13): a persistent backlog + metrics +
 * cadence list, auto-created empty on first `GET` if the group has none yet.
 * `backlog` here is the FULL `SharedTaskList` shape (`{tasks, awardedBids}`) —
 * contrast with {@link getGroupWorkspaceBacklog}, which returns a bare array.
 */
export interface GroupWorkspace {
  id: string;
  schemaVersion: number;
  groupId: string;
  backlog: SharedTaskList;
  metrics: WorkspaceMetrics;
  cadences: Cadence[];
  /** Id of the discussion a cadence fire currently has claimed, or `""` (see {@link NO_RUNNING_DISCUSSION}) when idle. At most one cadence run in flight per workspace, even with multiple cadences. */
  runningDiscussionId: string;
  /** Backlog task ids the in-flight claim pulled — cleared when the run settles. */
  pulledTaskIds: string[];
  /** Paused runs set aside so that new ones could start (`hitlConfig.maxPausedCadenceRuns`). Absent on older workspaces. */
  parkedRuns?: ParkedRun[];
  /** Cross-team handoff state: the intake inbox and the origin of handed-off tasks. Absent on a backend that predates handoff. */
  handoffs?: WorkspaceHandoffs;
  /** Retry feedback of the backlog tasks, oldest first, at most 8 per task. Absent on older workspaces. */
  backlogFeedback?: BacklogFeedback[];
  created: string;
  lastModified: string;
  revision: string;
}

/** Body of `addWorkspaceBacklogTask`. */
export interface AddBacklogTaskRequest {
  subject: string;
  description?: string;
  /** Higher runs earlier when a cadence pulls — NOT the "0 = highest" convention `TaskItem`'s general Javadoc describes elsewhere. */
  priority?: number;
  /** Set all of hypothesis, metric and reviewDate to file the task as a bet; target is optional. The server answers 400 for a partial set. */
  hypothesis?: string;
  metric?: string;
  target?: string;
  /** ISO date (`2026-12-01`, UTC midnight) or instant. */
  reviewDate?: string;
}

/** Backend `Bet.MAX_FIELD_CHARS`. */
export const BET_MAX_FIELD_CHARS = 500;

/** Body of `addWorkspaceCadence`. */
export interface AddCadenceRequest {
  cronExpression: string;
  /** IANA zone id. Blank/absent defaults to `"UTC"`. */
  timeZone?: string;
  inputTemplate?: string;
  maxBacklogTasksPerRun?: number;
  maxCostPerRun?: number;
}

/**
 * Read a group's standing-team workspace, auto-creating an empty one if none
 * exists yet. Read-repairs first: if a previously claimed cadence discussion has
 * since finished (COMPLETED/FAILED/CANCELLED), its outcome is written back to
 * the backlog before the response is built — so this call can itself mutate
 * task statuses and metrics as a side effect of reading them.
 * GET /groupstore/groups/{groupId}/workspace
 */
export function getGroupWorkspace(groupId: string): Promise<GroupWorkspace> {
  return api.get<GroupWorkspace>(
    `/groupstore/groups/${seg(groupId)}/workspace`,
  );
}

/**
 * Read just the backlog task array (same read-repair as {@link getGroupWorkspace}).
 * NOTE the shape difference: this returns a bare `TaskItem[]`, not the
 * `{tasks, awardedBids}` envelope `workspace.backlog` carries.
 * GET /groupstore/groups/{groupId}/workspace/backlog
 */
export function getGroupWorkspaceBacklog(groupId: string): Promise<TaskItem[]> {
  return api.get<TaskItem[]>(
    `/groupstore/groups/${seg(groupId)}/workspace/backlog`,
  );
}

/**
 * File a new backlog task. Subject must be non-blank, unique (case-insensitive)
 * within the backlog, and the backlog must be under its 200-task cap.
 * POST /groupstore/groups/{groupId}/workspace/backlog
 * Failures: 400 (blank/oversized subject or description), 409 (backlog full,
 * duplicate subject, or lost a concurrent-write retry — the thrown ApiError's
 * `message` names which).
 *
 * NOTE: there is no update endpoint for a single backlog task. A task leaves
 * PENDING when a cadence run pulls and completes it, and can be removed with
 * `deleteWorkspaceBacklogTask` (team-handoffs.ts).
 */
export function addWorkspaceBacklogTask(
  groupId: string,
  request: AddBacklogTaskRequest,
): Promise<TaskItem> {
  return api.post<TaskItem>(
    `/groupstore/groups/${seg(groupId)}/workspace/backlog`,
    request,
  );
}

/**
 * Bets whose review date has arrived and that have no verdict yet, earliest first.
 * `asOf` (ISO date or instant) asks what will be due by then.
 * GET /groupstore/groups/{groupId}/workspace/backlog/due-reviews
 */
export function getDueBetReviews(groupId: string, asOf?: string): Promise<TaskItem[]> {
  const query = asOf ? `?asOf=${encodeURIComponent(asOf)}` : "";
  return api.get<TaskItem[]>(`/groupstore/groups/${seg(groupId)}/workspace/backlog/due-reviews${query}`);
}

/**
 * Close a bet's review (it stops being due), or reopen it for a later date with
 * `rescheduleTo`. Failures: 404 (no such task), 409 (the task is not a bet).
 * POST /groupstore/groups/{groupId}/workspace/backlog/{taskId}/bet/review
 */
export function reviewBet(groupId: string, taskId: string, rescheduleTo?: string): Promise<TaskItem> {
  return api.post<TaskItem>(`/groupstore/groups/${seg(groupId)}/workspace/backlog/${seg(taskId)}/bet/review`, {
    rescheduleTo: rescheduleTo || null,
  });
}

/**
 * Add a recurring cadence. Creates the paired `ScheduleConfiguration` row first;
 * if appending the `Cadence` to the workspace then fails, the just-created
 * schedule is deleted as compensation (server-side — nothing for a caller to
 * clean up either way).
 * POST /groupstore/groups/{groupId}/workspace/cadences
 * Failures: 400 (blank/unparseable cron, oversized inputTemplate), 409 (already
 * at the 20-cadence cap).
 */
export function addWorkspaceCadence(
  groupId: string,
  request: AddCadenceRequest,
): Promise<Cadence> {
  return api.post<Cadence>(
    `/groupstore/groups/${seg(groupId)}/workspace/cadences`,
    request,
  );
}

/**
 * Delete a cadence — removes its paired schedule row first (best-effort; a
 * schedule-delete failure does not block the cadence removal), then the
 * `Cadence` entry itself.
 * DELETE /groupstore/groups/{groupId}/workspace/cadences/{cadenceId}
 * 204 on success. Failures: 404 (no workspace, or no such cadence).
 */
export function deleteWorkspaceCadence(
  groupId: string,
  cadenceId: string,
): Promise<void> {
  return api.delete(
    `/groupstore/groups/${seg(groupId)}/workspace/cadences/${seg(cadenceId)}`,
  );
}
