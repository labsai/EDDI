import { api } from "../api-client";
import { seg } from "./path-segment";

/**
 * Alerts — rules (`/alerts/rules`) and the inbox (`/alerts/events`). See
 * docs/alerts.md.
 *
 * Scoping is the backend's: an administrator sees and writes everything; an
 * editor names an agent they hold EDIT on (400 `AGENT_ID_REQUIRED` otherwise),
 * writes rules for that one agent only (403 `ADMIN_SCOPE_REQUIRED`) and no
 * webhook targets (403 `WEBHOOK_ADMIN_ONLY`); a webhook is shown to them by host.
 */

/**
 * `HEALTH` rules watch an agent's health (status change, burn rate, critical trend); their condition is
 * `healthTriggers` and, for STATUS_CHANGE, `healthStatuses`. `WATCH` rules watch source watches
 * (channelType "watch"); their condition is `watchIds` (empty = every watch) and `watchEvents`, and
 * they are scoped to no agent.
 */
export type AlertSource = "RATING" | "CONVERSATION_ERROR" | "OUTPUT_MATCH" | "HEALTH" | "WATCH";
export type MatchOp = "exists" | "eq" | "neq" | "in" | "gt" | "gte" | "lt" | "lte" | "contains";
export type ErrorKind = "TURN_ERROR" | "TURN_INTERRUPTED" | "TURN_DEADLINE" | "COST_CEILING" | "TENANT_BUDGET";
export type DigestMode = "NONE" | "HOURLY" | "DAILY";
export type DeliveryType = "SLACK" | "WEBHOOK";
export type EventState = "PENDING" | "DELIVERED" | "FAILED" | "INBOX_ONLY" | "DIGEST_PENDING" | "DIGESTED";
export type DeliveryStatus = "PENDING" | "DELIVERED" | "FAILED";

export const ERROR_KINDS: ErrorKind[] = ["TURN_ERROR", "TURN_INTERRUPTED", "TURN_DEADLINE", "COST_CEILING", "TENANT_BUDGET"];

/** HEALTH triggers (docs/alerts.md, Sources and conditions). */
export type HealthTrigger = "STATUS_CHANGE" | "BURN_RATE" | "CRITICAL_TREND";
export const HEALTH_TRIGGERS: HealthTrigger[] = ["STATUS_CHANGE", "BURN_RATE", "CRITICAL_TREND"];
/** The statuses a STATUS_CHANGE trigger can report; none chosen means both. */
export const HEALTH_ALERT_STATUSES = ["WATCH", "NEEDS_ATTENTION"] as const;

/** What a `WATCH` rule can report. */
export type WatchAlertEvent =
  | "DAILY_DELIVERY_LIMIT"
  | "DAILY_COST_BUDGET"
  | "SOURCE_FAILING"
  | "SOURCE_STOPPED"
  | "ITEMS_FAILED"
  | "WAITING_OVERFLOW";
export const WATCH_ALERT_EVENTS: WatchAlertEvent[] = [
  "DAILY_DELIVERY_LIMIT",
  "DAILY_COST_BUDGET",
  "SOURCE_FAILING",
  "SOURCE_STOPPED",
  "ITEMS_FAILED",
  "WAITING_OVERFLOW",
];

/** Mirrors AlertRuleValidator. */
export const ALERT_LIMITS = {
  maxNameLength: 120,
  maxTargets: 5,
  maxTags: 20,
  maxWindowMinutes: 1440,
  maxPerWindow: 1000,
  defaultWindowMinutes: 60,
  defaultMaxPerWindow: 10,
} as const;

export interface AlertScope {
  allAgents: boolean;
  agentIds: string[];
}

/** The scope of a WATCH rule, which covers no agent. */
export const NO_AGENTS: AlertScope = { allAgents: false, agentIds: [] };

export interface AlertCondition {
  maxNormalizedScore?: number | null;
  onComment?: boolean | null;
  tags?: string[] | null;
  errorKinds?: ErrorKind[] | null;
  /** OUTPUT_MATCH: `properties.<name>`, `output.json.<a.b.c>` or `actions`. */
  path?: string | null;
  op?: MatchOp | null;
  /** OUTPUT_MATCH: the rule author's constant (string, number, boolean, or a list for `in`). */
  value?: string | number | boolean | (string | number | boolean)[] | null;
  /** OUTPUT_MATCH: include the matched runtime value — honoured only with conversation review on. */
  includeValue?: boolean | null;
  /** HEALTH: STATUS_CHANGE, BURN_RATE, CRITICAL_TREND (docs/agent-health.md, Health alerts). */
  healthTriggers?: string[] | null;
  /** HEALTH: the statuses a STATUS_CHANGE reports (WATCH and NEEDS_ATTENTION by default). */
  healthStatuses?: string[] | null;
  /** WATCH: the channel integrations watched; empty or absent means every watch. */
  watchIds?: string[] | null;
  /** WATCH: what is reported. */
  watchEvents?: WatchAlertEvent[] | null;
}

export interface DeliveryTarget {
  type: DeliveryType;
  channelId?: string | null;
  /**
   * A webhook URL is a secret and never comes back from a read: reads answer
   * scheme + host + {@link MASKED_URL_SUFFIX}. Sending that value back (or none)
   * keeps the stored URL. May also be a `${vault:…}` reference.
   */
  url?: string | null;
  signingSecret?: string | null;
  /** Read-only: a URL is stored (shown masked). */
  urlConfigured?: boolean | null;
  /**
   * The target's identity, assigned by the server and returned by every read.
   * Send it back unchanged: a masked or empty URL is restored only from the
   * stored target with the same id (never by position), and without it the
   * server refuses the masked URL. A new target has none.
   */
  targetId?: string | null;
}

/** What replaces a webhook URL's path on every read. */
export const MASKED_URL_SUFFIX = "/***";

export interface AlertRule {
  id?: string | null;
  name: string;
  enabled: boolean;
  scope: AlertScope;
  source: AlertSource;
  condition: AlertCondition;
  delivery: DeliveryTarget[];
  throttle?: { windowMinutes: number; maxPerWindow: number } | null;
  digest?: DigestMode | null;
  createdBy?: string | null;
  createdAt?: string | null;
  updatedBy?: string | null;
  updatedAt?: string | null;
  /**
   * Counts the saves; send back the one that was read. An update made from an
   * older one is refused with 409 `RULE_MODIFIED`; without one the stored rule
   * is replaced whatever it holds.
   */
  version?: number | null;
}

export interface RulePage {
  total: number;
  index: number;
  limit: number;
  rules: AlertRule[];
}

export interface TestDelivery {
  type: DeliveryType;
  label: string;
  delivered: boolean;
  error: string | null;
}

export interface AlertDelivery {
  targetKey: string;
  type: DeliveryType;
  label: string;
  status: DeliveryStatus;
  attempts: number;
  lastAttemptAt?: string | null;
  lastError?: string | null;
  nextAttemptAt?: string | null;
}

export interface AlertMatch {
  matched: string[];
  /** OUTPUT_MATCH: the runtime value, only when the rule asked and conversation review is on (≤ 280 chars). */
  value?: string | null;
  errorKind?: ErrorKind | null;
  ratingId?: string | null;
  stepIndex?: number | null;
  scale?: string | null;
  score?: number | null;
  normalizedScore?: number | null;
  tags?: string[] | null;
  commentExcerpt?: string | null;
  /** WATCH: the watch, what happened, the source (for source events) and the count concerned. */
  watchId?: string | null;
  watchEvent?: WatchAlertEvent | null;
  sourceId?: string | null;
  count?: number | null;
}

export interface AlertEvent {
  id: string;
  ruleId: string | null;
  ruleName: string | null;
  source: AlertSource | null;
  kind: "ALERT" | "DIGEST";
  agentId: string | null;
  agentVersion?: number | null;
  conversationId?: string | null;
  firedAt: string;
  summary: string;
  match?: AlertMatch | null;
  deliveries: AlertDelivery[];
  state: EventState;
  nextAttemptAt?: string | null;
  duplicates: number;
  digestCount?: number | null;
  digestItems?: string[] | null;
  acknowledgedBy?: string | null;
  acknowledgedAt?: string | null;
}

export interface EventPage {
  total: number;
  index: number;
  limit: number;
  events: AlertEvent[];
}

export interface AlertEventQuery {
  agentId?: string;
  ruleId?: string;
  source?: AlertSource;
  acknowledged?: boolean;
  state?: EventState;
  conversationId?: string;
  from?: string;
  to?: string;
}

function queryString(query: object, extra: Record<string, string | number | undefined> = {}): string {
  const params = new URLSearchParams();
  for (const [key, value] of Object.entries({ ...query, ...extra })) {
    if (value === undefined || value === null || value === "") continue;
    params.set(key, String(value));
  }
  const text = params.toString();
  return text ? `?${text}` : "";
}

// ── Rules ──────────────────────────────────────────────────────────

export function listAlertRules(agentId?: string, index = 0, limit = 50): Promise<RulePage> {
  return api.get<RulePage>(`/alerts/rules${queryString({ agentId }, { index, limit })}`);
}

export function getAlertRule(id: string): Promise<AlertRule> {
  return api.get<AlertRule>(`/alerts/rules/${seg(id)}`);
}

export function createAlertRule(rule: AlertRule): Promise<AlertRule> {
  return api.post<AlertRule>("/alerts/rules", rule);
}

export function updateAlertRule(id: string, rule: AlertRule): Promise<AlertRule> {
  return api.put<AlertRule>(`/alerts/rules/${seg(id)}`, rule);
}

export async function deleteAlertRule(id: string): Promise<void> {
  await api.delete(`/alerts/rules/${seg(id)}`);
}

/** Validates the rule (saved or not) and sends a marked test alert to each target. */
export async function testAlertRule(rule: AlertRule): Promise<TestDelivery[]> {
  const result = await api.post<{ deliveries: TestDelivery[] }>("/alerts/rules/test", rule);
  return result?.deliveries ?? [];
}

// ── Events ─────────────────────────────────────────────────────────

export function listAlertEvents(query: AlertEventQuery, index = 0, limit = 25): Promise<EventPage> {
  return api.get<EventPage>(`/alerts/events${queryString(query, { index, limit })}`);
}

export async function getUnacknowledgedCount(agentId?: string): Promise<number> {
  const result = await api.get<{ count: number }>(`/alerts/events/unacknowledged-count${queryString({ agentId })}`);
  return result?.count ?? 0;
}

export function acknowledgeAlertEvent(id: string): Promise<AlertEvent> {
  return api.post<AlertEvent>(`/alerts/events/${seg(id)}/acknowledge`);
}

/**
 * The listed ids, or — with `null` — every unacknowledged event matching the
 * filter. An empty list is sent as it is: the server refuses it rather than read it
 * as "everything".
 */
export async function acknowledgeAlertEvents(ids: string[] | null | undefined, query: AlertEventQuery = {}): Promise<number> {
  const result = await api.post<{ acknowledged: number }>(`/alerts/events/acknowledge${queryString(query)}`, ids == null ? {} : { ids });
  return result?.acknowledged ?? 0;
}

export function retryAlertEvent(id: string): Promise<AlertEvent> {
  return api.post<AlertEvent>(`/alerts/events/${seg(id)}/retry`);
}

/** A blank rule of a source, with the defaults the backend applies. */
export function blankRule(source: AlertSource, agentId: string): AlertRule {
  return {
    name: "",
    enabled: true,
    // A watch belongs to no agent: the server refuses a WATCH rule with any scope.
    scope: source === "WATCH" ? NO_AGENTS : agentId ? { allAgents: false, agentIds: [agentId] } : { allAgents: true, agentIds: [] },
    source,
    condition: defaultCondition(source),
    delivery: [],
    throttle: { windowMinutes: ALERT_LIMITS.defaultWindowMinutes, maxPerWindow: ALERT_LIMITS.defaultMaxPerWindow },
    digest: "HOURLY",
  };
}

/** The condition a new rule of a source starts with. */
export function defaultCondition(source: AlertSource): AlertCondition {
  switch (source) {
    case "RATING":
      return { maxNormalizedScore: 0.5, onComment: true };
    case "OUTPUT_MATCH":
      return { path: "properties.escalate", op: "eq", value: true, includeValue: false };
    case "WATCH":
      return { watchIds: [], watchEvents: [...WATCH_ALERT_EVENTS] };
    case "HEALTH":
      // healthStatuses left out: the backend then reports both WATCH and NEEDS_ATTENTION.
      return { healthTriggers: ["STATUS_CHANGE", "BURN_RATE"] };
    default:
      return { errorKinds: ["TURN_ERROR", "TURN_DEADLINE"] };
  }
}
