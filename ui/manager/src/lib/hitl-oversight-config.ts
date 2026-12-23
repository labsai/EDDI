import type {
  AgentHitlConfig,
  AutonomyCategoryPolicy,
  HitlReviewConfig,
  OversightConfig,
} from "@eddi/app-kit/lib/api/hitl";
import { parseIsoDurationMs } from "@eddi/app-kit/lib/hitl-config";
import { validateToolPattern } from "./hitl-tool-approvals";

/**
 * Client-side mirror of the backend's `HitlReviewConfigValidation` (agents) and
 * `OversightConfigValidation`, so the page refuses what the save would.
 */

const HOUR = 3_600_000;
const DAY = 24 * HOUR;

export const REVIEW_LIMITS = {
  defaultMaxEditChars: 16_000,
  maxEditChars: 65_536,
  maxReasonCodes: 30,
  maxReasonLabel: 120,
} as const;

export const OVERSIGHT_CONFIG_LIMITS = {
  maxRules: 50,
  maxCategories: 200,
  maxSamplesPerDay: 1000,
  minPromoteAfter: 5,
  maxPromoteAfter: 10_000,
  maxFlagged: 100,
  /** A promoted category is always sampled, so its rate cannot be 0. */
  minPromotedRate: 0.01,
} as const;

/** What an absent field means (`SampledAuditConfig`, `AutonomyPolicyConfig`). */
export const OVERSIGHT_DEFAULTS = {
  maxSamplesPerCategoryPerDay: 50,
  reviewWithin: "P3D",
  promoteAfter: 30,
  minUneditedRate: 0.9,
  window: "P30D",
  demoteOnFlaggedSamples: 1,
  promotedSampleRate: 0.1,
  cooldownAfterDemotion: "P14D",
  evidenceChannels: ["MANAGER", "REST", "SLACK"],
} as const;

/** Channels whose decisions may count; `TIMEOUT` and `SYSTEM` are decisions nobody made. */
export const EVIDENCE_CHANNELS = ["MANAGER", "REST", "SLACK", "MCP"] as const;

/** `ReasonCodes.BUILT_IN`, in its order. */
export const BUILT_IN_REASON_CODES: Readonly<Record<string, string>> = {
  FALSE_CLAIM: "States something untrue",
  FACTUAL_ERROR: "Factual or calculation error",
  TONE: "Wrong tone or style",
  OFF_POLICY: "Against policy",
  FORMAT: "Wrong format",
  SCOPE: "Out of scope",
  OTHER: "Other",
};

const APPROVAL_CATEGORY = /^[a-z0-9][a-z0-9._:/-]{0,127}$/;
const SAMPLE_CATEGORY = /^[A-Za-z0-9_.:/*{}-]{1,128}$/;
const REASON_CODE = /^[A-Z][A-Z0-9_]{1,39}$/;

/** The vocabulary reviewers choose from: the agent's own, else the built-in one. */
export function effectiveReasonCodes(review: HitlReviewConfig | null | undefined): Record<string, string> {
  const own = review?.reasonCodes;
  return own && Object.keys(own).length > 0 ? own : { ...BUILT_IN_REASON_CODES };
}

export type HitlFieldProblem =
  | { code: "range"; min: number; max: number }
  | { code: "percent"; min: number }
  | { code: "duration"; min: string; max: string }
  | { code: "pattern"; detail: string }
  | { code: "tooMany"; max: number }
  | { code: "label"; max: number }
  | { code: "noPattern" | "duplicate" | "category" | "approvalCategory" | "reasonCode" | "noReasonCodes" | "unknownReason" | "noChannel" };

/** Problems by field path, e.g. `audit.rules.0.match` or `policy.defaults.window`. */
export type HitlFieldProblems = Record<string, HitlFieldProblem>;

const inRange = (n: number, min: number, max: number) => Number.isInteger(n) && n >= min && n <= max;

/** The grammar of Java's `Duration.parse`: signed parts, fractions of a second, no `T` without a time. */
const JAVA_DURATION =
  /^[-+]?P(?!$)(?:([-+]?\d+)D)?(?:T(?=[-+]?\d)(?:([-+]?\d+)H)?(?:([-+]?\d+)M)?(?:([-+]?)(\d+)(?:[.,](\d{0,9}))?S)?)?$/i;

/** Whether the server reads the text as `Duration.ZERO`, however it is spelled. */
function isZeroDuration(value: string): boolean {
  const parts = JAVA_DURATION.exec(value);
  if (!parts) return false;
  const [, days, hours, minutes, sign, seconds, fraction] = parts;
  const direction = sign === "-" ? -1 : 1;
  const total =
    Number(days ?? 0) * 86400 + Number(hours ?? 0) * 3600 + Number(minutes ?? 0) * 60 + direction * Number(seconds ?? 0);
  const nanos = direction * Number((fraction ?? "").padEnd(9, "0"));
  return total * 1e9 + nanos === 0;
}

/** Milliseconds of an ISO-8601 duration, zero included (`P0D`), or null. */
function durationMs(value: string): number | null {
  return isZeroDuration(value.trim()) ? 0 : parseIsoDurationMs(value);
}

function checkDuration(problems: HitlFieldProblems, path: string, value: string | null | undefined, min: [number, string], max: [number, string]) {
  if (value == null) return;
  const ms = durationMs(value);
  if (ms === null || ms < min[0] || ms > max[0]) problems[path] = { code: "duration", min: min[1], max: max[1] };
}

export function reviewProblems(review: HitlReviewConfig | null | undefined): HitlFieldProblems {
  const problems: HitlFieldProblems = {};
  if (!review) return problems;
  if (review.maxEditChars != null && !inRange(review.maxEditChars, 1, REVIEW_LIMITS.maxEditChars)) {
    problems["review.maxEditChars"] = { code: "range", min: 1, max: REVIEW_LIMITS.maxEditChars };
  }
  if (review.approvalCategory != null && !APPROVAL_CATEGORY.test(review.approvalCategory)) {
    problems["review.approvalCategory"] = { code: "approvalCategory" };
  }
  if (review.reasonCodes != null) {
    const codes = Object.entries(review.reasonCodes);
    if (codes.length === 0) problems["review.reasonCodes"] = { code: "noReasonCodes" };
    else if (codes.length > REVIEW_LIMITS.maxReasonCodes) problems["review.reasonCodes"] = { code: "tooMany", max: REVIEW_LIMITS.maxReasonCodes };
    for (const [code, label] of codes) {
      if (!REASON_CODE.test(code)) problems[`review.reasonCodes.${code}`] = { code: "reasonCode" };
      else if (!label?.trim() || label.length > REVIEW_LIMITS.maxReasonLabel) {
        problems[`review.reasonCodes.${code}`] = { code: "label", max: REVIEW_LIMITS.maxReasonLabel };
      }
    }
  }
  return problems;
}

function policyProblems(problems: HitlFieldProblems, path: string, policy: AutonomyCategoryPolicy | null | undefined, reasonCodes: Record<string, string>) {
  if (!policy) return;
  const L = OVERSIGHT_CONFIG_LIMITS;
  if (policy.promoteAfter != null && !inRange(policy.promoteAfter, L.minPromoteAfter, L.maxPromoteAfter)) {
    problems[`${path}.promoteAfter`] = { code: "range", min: L.minPromoteAfter, max: L.maxPromoteAfter };
  }
  if (policy.minUneditedRate != null && !(policy.minUneditedRate >= 0 && policy.minUneditedRate <= 1)) {
    problems[`${path}.minUneditedRate`] = { code: "percent", min: 0 };
  }
  checkDuration(problems, `${path}.window`, policy.window, [DAY, "P1D"], [365 * DAY, "P365D"]);
  if (policy.demoteOnReasonCodes?.some((code) => !Object.keys(reasonCodes).includes(code))) {
    problems[`${path}.demoteOnReasonCodes`] = { code: "unknownReason" };
  }
  if (policy.demoteOnFlaggedSamples != null && !inRange(policy.demoteOnFlaggedSamples, 0, L.maxFlagged)) {
    problems[`${path}.demoteOnFlaggedSamples`] = { code: "range", min: 0, max: L.maxFlagged };
  }
  if (policy.promotedSampleRate != null && !(policy.promotedSampleRate >= L.minPromotedRate && policy.promotedSampleRate <= 1)) {
    problems[`${path}.promotedSampleRate`] = { code: "percent", min: L.minPromotedRate * 100 };
  }
  checkDuration(problems, `${path}.cooldownAfterDemotion`, policy.cooldownAfterDemotion, [0, "P0D"], [365 * DAY, "P365D"]);
  const channels = policy.evidenceChannels;
  if (channels != null) {
    const known: readonly string[] = EVIDENCE_CHANNELS;
    if (channels.length === 0 || channels.some((c) => !known.includes((c ?? "").trim().toUpperCase()))) {
      problems[`${path}.evidenceChannels`] = { code: "noChannel" };
    }
  }
}

export function oversightProblems(oversight: OversightConfig | null | undefined, review?: HitlReviewConfig | null): HitlFieldProblems {
  const problems: HitlFieldProblems = {};
  const L = OVERSIGHT_CONFIG_LIMITS;
  const audit = oversight?.sampledAudit;
  if (audit) {
    const rules = audit.rules ?? [];
    if (rules.length > L.maxRules) problems["audit.rules"] = { code: "tooMany", max: L.maxRules };
    const seen = new Set<string>();
    rules.forEach((rule, i) => {
      const match = rule.match ?? "";
      const detail = validateToolPattern(match);
      if (!match.trim()) problems[`audit.rules.${i}.match`] = { code: "noPattern" };
      else if (detail) problems[`audit.rules.${i}.match`] = { code: "pattern", detail };
      else if (seen.has(match)) problems[`audit.rules.${i}.match`] = { code: "duplicate" };
      seen.add(match);
      if (rule.rate == null || !(rule.rate >= 0 && rule.rate <= 1)) problems[`audit.rules.${i}.rate`] = { code: "percent", min: 0 };
      if (rule.category != null && !SAMPLE_CATEGORY.test(rule.category)) problems[`audit.rules.${i}.category`] = { code: "category" };
    });
    if (audit.maxSamplesPerCategoryPerDay != null && !inRange(audit.maxSamplesPerCategoryPerDay, 1, L.maxSamplesPerDay)) {
      problems["audit.maxSamplesPerCategoryPerDay"] = { code: "range", min: 1, max: L.maxSamplesPerDay };
    }
    checkDuration(problems, "audit.reviewWithin", audit.reviewWithin, [HOUR, "PT1H"], [30 * DAY, "P30D"]);
  }
  const policy = oversight?.autonomyPolicy;
  if (policy) {
    const codes = effectiveReasonCodes(review);
    policyProblems(problems, "policy.defaults", policy.defaults, codes);
    const categories = Object.entries(policy.categories ?? {});
    if (categories.length > L.maxCategories) problems["policy.categories"] = { code: "tooMany", max: L.maxCategories };
    for (const [name, own] of categories) {
      if (!SAMPLE_CATEGORY.test(name)) problems[`policy.categories.${name}`] = { code: "category" };
      policyProblems(problems, `policy.categories.${name}`, own, codes);
    }
  }
  return problems;
}

/** Values the backend writes into every stored `hitlConfig`: they say nothing about whether pauses were set up. */
const SERVER_DEFAULTS: Partial<Record<string, unknown>> = { timeoutPolicy: "WAIT_INDEFINITELY", onRejection: "SKIP" };

/**
 * Whether the pause settings are in use. Next to review or oversight, the
 * defaults the backend adds on save do not count: they would switch
 * Human-in-the-Loop on for an agent that only has spot checks.
 */
export function hasPauseSettings(hitl: AgentHitlConfig | null | undefined): boolean {
  if (!hitl) return false;
  if (!hitl.review && !hitl.oversight) return true;
  return Object.entries(hitl).some(([key, value]) => key !== "review" && key !== "oversight" && value != null && value !== SERVER_DEFAULTS[key]);
}

/** What stays of `hitlConfig` when the pause settings are switched off, or undefined for nothing. */
export function withoutPauseSettings(hitl: AgentHitlConfig | null | undefined): AgentHitlConfig | undefined {
  if (!hitl?.review && !hitl?.oversight) return undefined;
  return { ...(hitl.review && { review: hitl.review }), ...(hitl.oversight && { oversight: hitl.oversight }) };
}

/**
 * The approval categories this agent's gated tool calls are recorded under, as
 * the backend names them: `tool:<pattern>` for each gating pattern, and the
 * category a friction rule assigns. What an autonomy policy can usefully name.
 */
export function gatedToolCategories(hitl: AgentHitlConfig): string[] {
  const gates = hitl.toolApprovals;
  const named = (gates?.rules ?? []).map((rule) => rule.approvalCategory);
  return [...new Set([...(gates?.requireApproval ?? []).map((p) => `tool:${p}`), ...named].filter((c): c is string => !!c && SAMPLE_CATEGORY.test(c)))];
}
