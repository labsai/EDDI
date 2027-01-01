import { api, ApiClientError } from "../api-client";
import { seg } from "./path-segment";

/**
 * Agent Health — the REST contract in planning/agent-health-api.md, section by
 * section. Field names are the contract's; do not add fields here that it lacks
 * (put the request in that file's "UI requests" section instead).
 */

export type HealthPeriod = "7d" | "30d" | "90d";
export const HEALTH_PERIODS: readonly HealthPeriod[] = ["7d", "30d", "90d"];

export type Band = "GREEN" | "AMBER" | "RED" | "GREY";
export type MeasureKind = "SCORED" | "INFORMATIONAL" | "CHECK";
export type HealthStatus = "HEALTHY" | "WATCH" | "NEEDS_ATTENTION" | "NOT_ENOUGH_DATA";
export type MeasureUnit = "ratio" | "usd" | "ms" | "count" | "tokens" | "score";

/** The origins of H0. Unknown ids render generically. */
export const HEALTH_ORIGINS = [
  "api", "v1", "mcp", "email", "slack", "webhook", "schedule", "a2a", "group-member", "delegated", "agent-test",
] as const;

export const SECTION_IDS = ["reliability", "effectiveness", "quality", "efficiency", "adoption", "business"] as const;
export type SectionId = (typeof SECTION_IDS)[number];

export interface DateRange { from: string; to: string }
export interface Interval { low: number; high: number }
export interface BreakdownEntry { key: string; label: string; value: number | null; n: number }
export interface Thresholds { green: number; red: number; higherIsBetter: boolean }

export interface Measure {
  id: string;
  label: string;
  kind: MeasureKind;
  critical?: boolean;
  unit: MeasureUnit;
  value: number | null;
  n: number;
  interval?: Interval | null;
  baseline?: number | null;
  delta?: number | null;
  significant?: boolean;
  /** Whether the change is tested for significance at all (H4); `false` means never tested. Absent on older backends. */
  tested?: boolean;
  band: Band;
  thresholds?: Thresholds | null;
  breakdown?: BreakdownEntry[] | null;
  /** English; `hintMessages` is what a UI translates it from. */
  hint?: string | null;
  /** The translatable parts of `hint`, in order. Absent on older backends and on owner report links. */
  hintMessages?: HealthMessage[] | null;
}

/** A code (`HealthMessageCode` in the backend) and the raw data of its sentence: ratios 0..1, days `YYYY-MM-DD` UTC. */
export interface HealthMessage {
  code: string;
  params?: Record<string, unknown> | null;
}

export interface Reason {
  measureId: string;
  /** `INFO` is worth knowing and has no effect on the status. */
  severity: Band | "INFO";
  /** English; shown when `code` is absent or unknown to this UI. */
  text: string;
  markerId?: string | null;
  code?: string | null;
  params?: Record<string, unknown> | null;
}

export interface HealthSection {
  restricted: boolean;
  /** Effectiveness only: the share of engaged sessions with an outcome. */
  coverage?: number | null;
  measures: Measure[];
}

export interface HealthCheck {
  id: string;
  label: string;
  state: "PASS" | "FAIL" | "UNKNOWN";
  at: string | null;
  stale: boolean;
  version?: number | null;
}

export interface AgentHealth {
  agentId: string;
  agentName: string;
  period: DateRange & { days: number };
  baseline: DateRange;
  version: number | null;
  origins: string[];
  status: HealthStatus | null;
  reasons: Reason[];
  preset: string;
  generatedAt: string;
  dataThrough: string;
  sections: Partial<Record<SectionId, HealthSection>> & Record<string, HealthSection | undefined>;
  checks: HealthCheck[];
}

export interface SeriesPoint { day: string; value: number | null; n: number }
export interface Series { measure: string; group: string | null; unit: MeasureUnit; points: SeriesPoint[] }
export type MarkerKind =
  | "DEPLOYMENT" | "VERSION_FIRST_TURN" | "SNIPPET_CHANGE" | "GLOBAL_VARIABLE_CHANGE"
  | "MODEL_PRICE_CHANGE" | "PROFILE_CHANGE" | "NOTE";
export interface HealthMarker { id: string; at: string; kind: MarkerKind | string; label: string; version?: number | null }
export interface HealthSeriesResponse {
  agentId: string;
  period: DateRange & { days: number };
  series: Series[];
  markers: HealthMarker[];
}

export interface CompareSide {
  version: number;
  window: DateRange;
  sections: AgentHealth["sections"];
}
export interface CompareDelta {
  measureId: string;
  from: number | null;
  to: number | null;
  delta: number | null;
  significant: boolean;
  better: boolean | null;
}
export interface HealthCompare { agentId: string; from: CompareSide; to: CompareSide; deltas: CompareDelta[] }

export interface PortfolioItem {
  agentId: string;
  /** The descriptor's name, passed through: `null` or empty for an agent saved without one. */
  agentName: string | null;
  status: HealthStatus | null;
  preset: string;
  topReason: Reason | null;
  /** `null` when sessions cannot be counted (the period reaches past the turn-row retention); `hint` then says why. */
  sessions: number | null;
  /** Relative change of `sessions`; `null` when either side is not counted or outcomes are still being evaluated. */
  sessionsDelta: number | null;
  /** Why `sessions` is null (a field the contract's section 4 lacks; see section 12). */
  hint?: string | null;
  /** The translatable parts of `hint`, as on a measure. */
  hintMessages?: HealthMessage[] | null;
  keyMeasures: Measure[];
  platformIncident: boolean;
}
/** `from` and `to` are DAYS (`YYYY-MM-DD`), not instants: incidents are detected per day. */
export interface PlatformIncident { from: string; to: string; failureClass: string; agents: number }
export interface Portfolio {
  items: PortfolioItem[];
  platformIncidents: PlatformIncident[];
  nextCursor: string | null;
  /**
   * The caller may view more agents than one portfolio looks at (the backend's `HealthAccess.MAX_AGENTS`):
   * the agents past that cap are in no page and in no incident count. The backend always sends it.
   */
  agentsTruncated: boolean;
}
export type PortfolioSort = "attention" | "name" | "traffic";

export interface ProfileOverride { measure: string; state: string; reason: string; until: string }
export interface HealthProfile {
  agentId?: string;
  stored?: boolean;
  preset: string;
  critical: string[];
  thresholds: Record<string, { green?: number; red?: number }>;
  budgets: Record<string, number>;
  slo: { agentTurnSuccess?: number; apdexTMs?: number; minTurnsForBurnAlert?: number };
  overrides: ProfileOverride[];
}
/** Fills the optional parts of a stored profile so an editor never reads `undefined`. */
export function normalizeProfile(p: Partial<HealthProfile> & { preset: string }): HealthProfile {
  return {
    ...p,
    preset: p.preset,
    critical: p.critical ?? [],
    thresholds: p.thresholds ?? {},
    budgets: p.budgets ?? {},
    slo: p.slo ?? {},
    overrides: p.overrides ?? [],
  };
}

export interface ProfileViolation { path: string; message: string }
export interface HealthPreset {
  id: string;
  label: string;
  critical: string[];
  thresholds: Record<string, { green?: number; red?: number }>;
}

export type SessionOutcome =
  | "RESOLVED" | "ASSUMED_RESOLVED" | "ESCALATED" | "ABANDONED" | "FAILED" | "DEFLECTED" | "ENDED_QUIETLY" | "OPEN";
export const SESSION_OUTCOMES: readonly SessionOutcome[] = [
  "RESOLVED", "ASSUMED_RESOLVED", "ESCALATED", "ABANDONED", "FAILED", "DEFLECTED", "ENDED_QUIETLY", "OPEN",
];
export type EvidenceSource =
  | "external_event" | "conversation_id_event" | "agent_action" | "agent_closed" | "silence"
  | "self_reported" | "structural" | "inferred" | "judged";
export const EVIDENCE_SOURCES: readonly EvidenceSource[] = [
  "external_event", "conversation_id_event", "agent_action", "agent_closed", "silence",
  "self_reported", "structural", "inferred", "judged",
];
export interface HealthSessionRow {
  conversationId: string;
  /** The step index the session starts at (0 for a conversation's first session), NOT an ordinal. */
  sessionNo: number;
  startedAt: string;
  endedAt: string | null;
  agentVersion: number | null;
  origin: string;
  engaged: boolean;
  /** `null` for origins that are not judged (schedule, webhook, a2a, group-member, delegated, agent-test). */
  outcome: SessionOutcome | string | null;
  /** `null` together with `outcome`. */
  evidence: EvidenceSource | string | null;
  /** True while the session is inside its inactivity window: the outcome is the one known so far and may still change. */
  provisional: boolean;
  turns: number;
  costUsd: number | null;
  failures: number;
}
export interface HealthSessionsPage { items: HealthSessionRow[]; nextCursor: string | null }

export interface OutcomeSuggestion {
  action: string;
  /** `null` when the action name matches no heuristic. */
  suggested: SessionOutcome | string | null;
  sessionsEndingWith: number;
  reason: string;
}

export interface ReportLink {
  id: string;
  /** Present on the create answer only; the token is never listed again. */
  url?: string;
  expiresAt: string;
  sections: string[];
  createdAt?: string;
  createdBy?: string;
}

// ── Query building ────────────────────────────────────────────────

export interface HealthQuery {
  period?: HealthPeriod;
  version?: number | null;
  origins?: readonly string[];
}

/**
 * Builds a query string from name/value pairs. Null, undefined and empty-string values are
 * dropped (an unset filter is not sent); repeated names are appended, which is how multi-value
 * filters such as `origin` and `status` are encoded. Returns `` (empty) when nothing is left,
 * otherwise the string with a leading `?`.
 */
function qs(params: Array<[string, string | number | null | undefined]>): string {
  const sp = new URLSearchParams();
  for (const [k, v] of params) if (v !== undefined && v !== null && v !== "") sp.append(k, String(v));
  const text = sp.toString();
  return text ? `?${text}` : "";
}

/**
 * The query parameters shared by the health endpoints: `period`, `version` and one `origin`
 * entry per selected origin. Unset values are dropped later by {@link qs}.
 */
function baseParams(q: HealthQuery): Array<[string, string | number | null | undefined]> {
  return [["period", q.period], ["version", q.version], ...(q.origins ?? []).map((o): [string, string] => ["origin", o])];
}

/** Base path of one agent's health resource; the agent id is path-segment encoded. */
const health = (agentId: string) => `/agents/${seg(agentId)}/health`;

/**
 * Path builders for every endpoint of the contract (planning/agent-health-api.md), relative
 * to the API client's base URL. Each one only formats the path and query, it performs no request.
 */
export const healthPaths = {
  health: (agentId: string, q: HealthQuery = {}) => `${health(agentId)}${qs(baseParams(q))}`,
  series: (agentId: string, measures: readonly string[], q: HealthQuery = {}, groupBy?: "none" | "version" | "origin") =>
    `${health(agentId)}/series${qs([...measures.map((m): [string, string] => ["measure", m]), ...baseParams(q), ["groupBy", groupBy]])}`,
  compare: (agentId: string, from: number, to: number, days?: number) =>
    `${health(agentId)}/compare${qs([["from", from], ["to", to], ["days", days]])}`,
  portfolio: (o: { period?: HealthPeriod; sort?: PortfolioSort; status?: readonly string[]; limit?: number; cursor?: string } = {}) =>
    `/health/agents${qs([["period", o.period], ["sort", o.sort], ...(o.status ?? []).map((s): [string, string] => ["status", s]), ["limit", o.limit], ["cursor", o.cursor]])}`,
  profile: (agentId: string) => `${health(agentId)}/profile`,
  presets: () => "/health/presets",
  sessions: (agentId: string, q: HealthQuery & { outcome?: readonly string[]; evidence?: readonly string[]; limit?: number; cursor?: string }) =>
    `${health(agentId)}/sessions${qs([
      ...baseParams(q),
      ...(q.outcome ?? []).map((o): [string, string] => ["outcome", o]),
      ...(q.evidence ?? []).map((e): [string, string] => ["evidence", e]),
      ["limit", q.limit], ["cursor", q.cursor],
    ])}`,
  suggestions: (agentId: string) => `${health(agentId)}/outcome-suggestions`,
  export: (agentId: string, o: { format: "json" | "csv"; period?: HealthPeriod; kind?: "daily" | "sessions" }) =>
    `${health(agentId)}/export${qs([["format", o.format], ["period", o.period], ["kind", o.kind]])}`,
  reports: (agentId: string) => `${health(agentId)}/reports`,
  report: (agentId: string, id: string) => `${health(agentId)}/reports/${seg(id)}`,
};

// ── Calls ─────────────────────────────────────────────────────────


/** GET the agent's health summary (contract section 1) for the period, version and origin filter in `q`. */
export const getAgentHealth = (agentId: string, q: HealthQuery = {}) => api.get<AgentHealth>(healthPaths.health(agentId, q));
/**
 * GET daily series for the given measure ids (at most six per call, see `MAX_SERIES_MEASURES`),
 * optionally grouped by version or origin, plus the change markers of the period.
 */
export const getHealthSeries = (agentId: string, measures: readonly string[], q: HealthQuery = {}, groupBy?: "none" | "version" | "origin") =>
  api.get<HealthSeriesResponse>(healthPaths.series(agentId, measures, q, groupBy));
/** GET a side-by-side comparison of two agent versions over `days` days each (contract compare section). */
export const getHealthCompare = (agentId: string, from: number, to: number, days?: number) =>
  api.get<HealthCompare>(healthPaths.compare(agentId, from, to, days));
/** GET one page of the cross-agent portfolio; follow `nextCursor` for the next page. */
export const getPortfolio = (o: Parameters<typeof healthPaths.portfolio>[0] = {}) => api.get<Portfolio>(healthPaths.portfolio(o));
/** GET the agent's health profile; `stored: false` means the preset defaults are in effect. */
export const getHealthProfile = (agentId: string) => api.get<HealthProfile>(healthPaths.profile(agentId));
/** PUT a profile. A 400 carries per-path violations, readable with {@link profileViolations}. */
export const putHealthProfile = (agentId: string, profile: HealthProfile) => api.put<HealthProfile>(healthPaths.profile(agentId), profile);
/** DELETE the stored profile, reverting the agent to its preset defaults. */
export const deleteHealthProfile = (agentId: string) => api.delete<void>(healthPaths.profile(agentId));
/** GET the built-in presets a profile can start from. */
export const getHealthPresets = () => api.get<HealthPreset[]>(healthPaths.presets());
/**
 * GET one page of the sessions behind the numbers (the drill-down). Refused with 403 when review
 * is disabled; see {@link drillDownDenial}.
 */
export const getHealthSessions = (agentId: string, q: Parameters<typeof healthPaths.sessions>[1]) =>
  api.get<HealthSessionsPage>(healthPaths.sessions(agentId, q));
/** GET suggested action-to-outcome mappings derived from how sessions ended. */
export const getOutcomeSuggestions = (agentId: string) =>
  api.get<{ items: OutcomeSuggestion[] }>(healthPaths.suggestions(agentId));
/** POST a new shareable report link. The answer is the only time the link's `url` (token) is returned. */
export const createReportLink = (agentId: string, body: { expiresInDays: number; sections: string[] }) =>
  api.post<ReportLink>(healthPaths.reports(agentId), body);
/**
 * GET the agent's report links, accepting either a bare array or an `{ items }` envelope and
 * always returning an array (an absent `items` becomes empty).
 */
export const listReportLinks = (agentId: string) => api.get<ReportLink[] | { items: ReportLink[] }>(healthPaths.reports(agentId)).then(
  (r) => (Array.isArray(r) ? r : r.items ?? []),
);
/** DELETE a report link by id, invalidating its token. */
export const revokeReportLink = (agentId: string, id: string) => api.delete<void>(healthPaths.report(agentId, id));

/**
 * Download an export through the API client's own request path (token renewal
 * before sending, one retry on a 401, errors built by `apiErrorFromResponse`).
 * The export carries the period only; version and origin filters do not apply.
 */
export async function downloadHealthExport(
  agentId: string,
  o: { format: "json" | "csv"; period?: HealthPeriod; kind?: "daily" | "sessions" },
): Promise<void> {
  const res = await api.getRaw(healthPaths.export(agentId, o), {
    Accept: o.format === "csv" ? "text/csv" : "application/json",
  });
  const blob = await res.blob();
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = `agent-health-${agentId}-${o.period ?? "30d"}-${o.kind ?? "daily"}.${o.format}`;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  // Revoked later: some browsers start the download after the click returns.
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
}

// ── Error helpers ─────────────────────────────────────────────────

export type DrillDownDenial = "REVIEW_DISABLED" | "FORBIDDEN";

/**
 * Why the drill-down refused: the `reason` of the 403 body
 * (`{ error: "forbidden", reason, message }`). `FORBIDDEN` means the caller lacks EDIT on the
 * agent (the conversation-review reader rule); `REVIEW_DISABLED` that review is off on the version.
 */
export function drillDownDenial(error: unknown): DrillDownDenial | null {
  if (!(error instanceof ApiClientError) || error.status !== 403) return null;
  const reason = (error.body as { reason?: unknown } | undefined)?.reason;
  return reason === "REVIEW_DISABLED" ? "REVIEW_DISABLED" : "FORBIDDEN";
}

/** Per-path violations of a refused profile save (400). Empty when there are none. */
export function profileViolations(error: unknown): ProfileViolation[] {
  if (!(error instanceof ApiClientError) || error.status !== 400) return [];
  const list = (error.body as { violations?: unknown } | undefined)?.violations;
  if (!Array.isArray(list)) return [];
  return list.filter(
    (v): v is ProfileViolation =>
      typeof v === "object" && v !== null && typeof (v as ProfileViolation).path === "string" && typeof (v as ProfileViolation).message === "string",
  );
}
