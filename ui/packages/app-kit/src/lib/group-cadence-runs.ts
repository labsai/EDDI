import type { GroupHitlConfig } from "./api/hitl";

/**
 * The two settings of `hitlConfig` that concern a standing team's scheduled
 * runs, not approval: they apply to a team that gates no phase as well (a run
 * can also wait for a human member, fail, or be cancelled).
 */
export interface CadenceRunSettings {
  /** Paused runs set aside while new ones start; absent = 0. */
  maxPausedCadenceRuns?: number;
  /** Absent = false: a stopped run returns all its tasks to the backlog. */
  stoppedRunKeepsFinishedTasks: boolean;
}

/** Backend `HitlConfig.MAX_PAUSED_CADENCE_RUNS`; a number outside 0 to 10 is refused at save. */
export const MAX_PAUSED_CADENCE_RUNS = 10;

export function cadenceRunSettings(hitl: GroupHitlConfig | null | undefined): CadenceRunSettings {
  return {
    maxPausedCadenceRuns: hitl?.maxPausedCadenceRuns ?? undefined,
    stoppedRunKeepsFinishedTasks: hitl?.stoppedRunKeepsFinishedTasks === true,
  };
}

/** Whether either setting changes anything. */
export function hasCadenceRunSettings(s: CadenceRunSettings): boolean {
  return (s.maxPausedCadenceRuns ?? 0) !== 0 || s.stoppedRunKeepsFinishedTasks;
}

export function maxPausedRunsInvalid(s: CadenceRunSettings): boolean {
  const n = s.maxPausedCadenceRuns;
  return n !== undefined && (!Number.isInteger(n) || n < 0 || n > MAX_PAUSED_CADENCE_RUNS);
}

/** The block with these settings; a default is left out instead of written. */
export function withCadenceRunSettings(hitl: GroupHitlConfig | null | undefined, s: CadenceRunSettings): GroupHitlConfig {
  const next: GroupHitlConfig = { ...hitl };
  if (s.maxPausedCadenceRuns === undefined) delete next.maxPausedCadenceRuns;
  else next.maxPausedCadenceRuns = s.maxPausedCadenceRuns;
  if (s.stoppedRunKeepsFinishedTasks) next.stoppedRunKeepsFinishedTasks = true;
  else delete next.stoppedRunKeepsFinishedTasks;
  return next;
}
