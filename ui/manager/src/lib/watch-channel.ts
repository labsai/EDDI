/**
 * The `watch` block of a `channelType: "watch"` integration, mirrored from the
 * backend's `WatchSettings`: the same field names, limits and defaults. The
 * server validates again; this only spares a round trip and points at the field.
 * Unknown fields are carried through every edit.
 */

import { cronMinIntervalSeconds, DEFAULT_TIME_ZONE, isValidCron } from "@eddi/app-kit/lib/api/schedules";

export const WATCH_LIMITS = {
  minPollSeconds: 300,
  maxPollSeconds: 86_400,
  maxSources: 50,
  maxTags: 10,
  maxTagLength: 50,
  maxLabelLength: 200,
  maxUrlLength: 2048,
  maxTerms: 100,
  maxTermLength: 200,
  maxAgeHours: 8760,
  maxItems: 50,
  maxItemsPerPoll: 200,
  maxDeliveriesPerDay: 1000,
  minCronGapSeconds: 300,
  maxAttempts: 20,
  minWaitingItems: 50,
  maxWaitingItems: 5000,
  maxInputTemplateLength: 4000,
} as const;

export const WATCH_DEFAULTS = {
  pollSeconds: 900,
  maxItems: 20,
  maxItemsPerPoll: 50,
  maxDeliveriesPerDay: 100,
  maxAttempts: 5,
  maxWaitingItems: 1000,
} as const;

export interface WatchSource {
  id: string;
  type?: string;
  url: string;
  label?: string;
  tags?: string[];
  [key: string]: unknown;
}

export interface WatchSettings {
  pollSeconds?: number;
  /** 5-field cron, in `timeZone`; exclusive with `pollSeconds`. */
  cron?: string;
  timeZone?: string;
  sources?: WatchSource[];
  filter?: { includeAny?: string[]; excludeAny?: string[]; maxAgeHours?: number; [key: string]: unknown };
  events?: string[];
  firstRun?: string;
  delivery?: { mode?: string; maxItems?: number; [key: string]: unknown };
  limits?: {
    maxItemsPerPoll?: number;
    maxDeliveriesPerDay?: number;
    dailyCostBudgetUsd?: number;
    maxAttempts?: number;
    maxWaitingItems?: number;
    [key: string]: unknown;
  };
  inputTemplate?: string;
  [key: string]: unknown;
}

/** A new watch: one empty source, every other setting left to the backend's default. */
export function newWatchSettings(): WatchSettings {
  return { sources: [{ id: "source-1", url: "" }] };
}

/** `source-N` with the lowest N not yet taken. */
export function nextSourceId(sources: WatchSource[]): string {
  const taken = new Set(sources.map((s) => s.id));
  let n = sources.length + 1;
  while (taken.has(`source-${n}`)) n += 1;
  return `source-${n}`;
}

/**
 * `patch` applied to `base`; keys patched to `undefined` are removed. Answers
 * `undefined` when nothing is left, so an emptied block is not sent.
 */
export function patchBlock<T extends Record<string, unknown>>(base: T | undefined, patch: Partial<T>): T | undefined {
  const next: Record<string, unknown> = { ...(base ?? {}) };
  for (const [key, value] of Object.entries(patch)) {
    if (value === undefined) delete next[key];
    else next[key] = value;
  }
  return Object.keys(next).length > 0 ? (next as T) : undefined;
}

export function deliversChanges(watch: WatchSettings): boolean {
  return watch.events?.some((e) => e.toUpperCase() === "CHANGED") ?? false;
}

/** Query parameters the backend refuses because they carry a credential. */
const CREDENTIAL_PARAMETERS = new Set([
  "access_token", "api_key", "apikey", "auth", "auth_token", "client_secret", "password", "passwd", "secret", "token",
]);

export type WatchUrlProblem = "required" | "tooLong" | "reference" | "notHttp" | "userInfo" | "credentialQuery";

/** Why a source URL cannot be watched. Private addresses are left to the server. */
export function watchUrlProblem(value: string | undefined): WatchUrlProblem | null {
  const url = value?.trim() ?? "";
  if (!url) return "required";
  if (url.length > WATCH_LIMITS.maxUrlLength) return "tooLong";
  if (url.includes("${")) return "reference";
  if (!/^https?:\/\//i.test(url)) return "notHttp";
  let parsed: URL;
  try {
    parsed = new URL(url);
  } catch {
    return "notHttp";
  }
  if (parsed.username || parsed.password) return "userInfo";
  for (const name of parsed.searchParams.keys()) {
    if (CREDENTIAL_PARAMETERS.has(name.toLowerCase())) return "credentialQuery";
  }
  return null;
}

export type WatchProblem =
  | { code: "noSources" | "tooManySources" | "cronAndPoll" | "cron" | "cronGap" | "events" | "firstRun" | "mode" | "budget" | "templateTooLong" | "backlogDigest" | "backlogTemplate" }
  | { code: "sourceId" | "sourceIdTwice" | "sourceType" | "labelTooLong" | "tags"; source: string }
  | { code: "sourceUrl"; source: string; url: WatchUrlProblem }
  | { code: "terms"; field: string }
  | { code: "range"; field: string; min: number; max: number };

const SOURCE_ID = /^[a-z0-9-]{1,40}$/;

/** What the backend refuses about settings combined with `BACKLOG` targets. */
export function backlogProblems(watch: WatchSettings, targets: readonly { type?: string }[]): WatchProblem[] {
  const problems: WatchProblem[] = [];
  if (!targets.some((target) => target.type === "BACKLOG")) return problems;
  // A backlog target files one task per item, so a digest makes no sense.
  if (watch.delivery?.mode?.toUpperCase() === "DIGEST") problems.push({ code: "backlogDigest" });
  // EDDI writes the task text itself: a template would apply to nothing.
  if (watch.inputTemplate != null && targets.every((target) => target.type === "BACKLOG")) {
    problems.push({ code: "backlogTemplate" });
  }
  return problems;
}

/** Every reason the backend would refuse these settings (private addresses excepted). */
export function watchProblems(watch: WatchSettings): WatchProblem[] {
  const problems: WatchProblem[] = [];
  const range = (field: string, value: unknown, min: number, max: number) => {
    if (value == null) return;
    if (!Number.isInteger(value) || (value as number) < min || (value as number) > max) {
      problems.push({ code: "range", field, min, max });
    }
  };
  range("pollSeconds", watch.pollSeconds, WATCH_LIMITS.minPollSeconds, WATCH_LIMITS.maxPollSeconds);
  if (watch.cron != null) {
    if (watch.pollSeconds != null) problems.push({ code: "cronAndPoll" });
    if (!isValidCron(watch.cron)) problems.push({ code: "cron" });
    else {
      const gap = cronMinIntervalSeconds(watch.cron, watch.timeZone || DEFAULT_TIME_ZONE);
      if (gap != null && gap < WATCH_LIMITS.minCronGapSeconds) problems.push({ code: "cronGap" });
    }
  }

  const sources = watch.sources ?? [];
  if (sources.length === 0) problems.push({ code: "noSources" });
  else if (sources.length > WATCH_LIMITS.maxSources) problems.push({ code: "tooManySources" });
  const ids = new Set<string>();
  sources.forEach((source, index) => {
    const name = source.id || `#${index + 1}`;
    if (!SOURCE_ID.test(source.id ?? "")) problems.push({ code: "sourceId", source: name });
    else if (ids.has(source.id)) problems.push({ code: "sourceIdTwice", source: name });
    ids.add(source.id);
    if (source.type != null && source.type !== "feed") problems.push({ code: "sourceType", source: name });
    const url = watchUrlProblem(source.url);
    if (url) problems.push({ code: "sourceUrl", source: name, url });
    if ((source.label?.length ?? 0) > WATCH_LIMITS.maxLabelLength) problems.push({ code: "labelTooLong", source: name });
    const tags = source.tags ?? [];
    if (tags.length > WATCH_LIMITS.maxTags || tags.some((t) => !t.trim() || t.length > WATCH_LIMITS.maxTagLength)) {
      problems.push({ code: "tags", source: name });
    }
  });

  for (const field of ["includeAny", "excludeAny"] as const) {
    const terms = watch.filter?.[field];
    if (terms && (terms.length > WATCH_LIMITS.maxTerms || terms.some((t) => !t.trim() || t.length > WATCH_LIMITS.maxTermLength))) {
      problems.push({ code: "terms", field });
    }
  }
  range("filter.maxAgeHours", watch.filter?.maxAgeHours, 1, WATCH_LIMITS.maxAgeHours);
  if (watch.events) {
    const events = watch.events.map((e) => e.toUpperCase());
    if (!events.includes("NEW") || events.some((e) => e !== "NEW" && e !== "CHANGED")) problems.push({ code: "events" });
  }
  if (watch.firstRun != null && !["BASELINE", "LATEST"].includes(watch.firstRun.toUpperCase())) {
    problems.push({ code: "firstRun" });
  }
  if (watch.delivery?.mode != null && !["DIGEST", "PER_ITEM"].includes(watch.delivery.mode.toUpperCase())) {
    problems.push({ code: "mode" });
  }
  range("delivery.maxItems", watch.delivery?.maxItems, 1, WATCH_LIMITS.maxItems);
  range("limits.maxItemsPerPoll", watch.limits?.maxItemsPerPoll, 1, WATCH_LIMITS.maxItemsPerPoll);
  range("limits.maxDeliveriesPerDay", watch.limits?.maxDeliveriesPerDay, 1, WATCH_LIMITS.maxDeliveriesPerDay);
  range("limits.maxAttempts", watch.limits?.maxAttempts, 1, WATCH_LIMITS.maxAttempts);
  range("limits.maxWaitingItems", watch.limits?.maxWaitingItems, WATCH_LIMITS.minWaitingItems, WATCH_LIMITS.maxWaitingItems);
  const budget = watch.limits?.dailyCostBudgetUsd;
  if (budget != null && !(Number.isFinite(budget) && budget > 0)) problems.push({ code: "budget" });
  if ((watch.inputTemplate?.length ?? 0) > WATCH_LIMITS.maxInputTemplateLength) problems.push({ code: "templateTooLong" });
  return problems;
}
