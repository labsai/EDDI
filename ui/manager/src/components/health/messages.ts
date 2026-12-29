import type { TFunction } from "i18next";
import type { HealthMessage, MeasureUnit, Reason } from "@eddi/app-kit/lib/api/health";
import { activeLocale, isRtlLanguage } from "./deps";
import { formatDelta, formatMeasureValue, formatShortDate, measureLabel } from "./format";

/**
 * The server's reasons and hints in the app's language. The backend sends each as English text plus a
 * stable code and raw parameters (`HealthMessageCode`); the sentence is built here, with numbers and
 * days formatted for the locale. A code this UI does not know, or one whose parameters are missing,
 * shows the server's English, so an older or newer backend still says something.
 *
 * Every key is a literal `t()` call so `npm run i18n:check` sees it.
 */

type Params = Record<string, unknown>;

const rtl = () => isRtlLanguage(activeLocale() ?? "en");

/** Isolates a value inside a right-to-left sentence, so "v8" or "41%" keeps its own order. */
function isolate(value: string): string {
  return rtl() ? `\u2068${value}\u2069` : value;
}

const num = (p: Params, key: string): number | undefined =>
  typeof p[key] === "number" && Number.isFinite(p[key]) ? (p[key] as number) : undefined;
const str = (p: Params, key: string): string | undefined => (typeof p[key] === "string" && p[key] ? (p[key] as string) : undefined);

/**
 * A measure's value in its unit. Just under 100 % a ratio keeps up to two decimals, cut and never
 * rounded up: a target of 99.5 % must not read "100 %" (the backend's English does the same).
 */
function value(v: number, unit: MeasureUnit): string {
  if (unit === "ratio" && Math.abs(v) > 0.99 && Math.abs(v) < 1) {
    const cut = Math.trunc(Number((v * 10_000).toFixed(4))) / 10_000;
    return new Intl.NumberFormat(activeLocale(), { style: "percent", maximumFractionDigits: 2 }).format(cut);
  }
  return formatMeasureValue(v, unit);
}

/**
 * Outcome coverage and the share it falls short of. The server sends both unrounded, so 49.9 % against
 * 50 % would both read "50%": then they get decimals until they differ, the coverage cut, never rounded up.
 */
function shortfall(coverage: number, required: number): [string, string] {
  let pair: [string, string] = [value(coverage, "ratio"), value(required, "ratio")];
  for (let digits = 1; pair[0] === pair[1] && digits <= 6; digits++) {
    const scale = 10 ** (digits + 2);
    const percent = new Intl.NumberFormat(activeLocale(), { style: "percent", maximumFractionDigits: digits });
    pair = [percent.format(Math.floor(coverage * scale) / scale), percent.format(required)];
  }
  return pair;
}

/** A reason about one measure's value: band, target or change. Null when a needed parameter is missing. */
function measureReason(t: TFunction, reason: Reason, p: Params): string | null {
  const unit = str(p, "unit") as MeasureUnit | undefined;
  if (!unit || !reason.measureId) return null;
  const v = num(p, "value");
  const name = measureLabel(t, { id: reason.measureId, label: str(p, "label") ?? reason.measureId });
  if (v === undefined) return null;
  const base = { measure: isolate(name), value: isolate(value(v, unit)) };
  switch (reason.code) {
    case "MEASURE_BAND":
      return t("health.reason.band", { ...base, defaultValue: "{{measure}} {{value}}" });
    case "MEASURE_TARGET": {
      const target = num(p, "target");
      if (target === undefined || typeof p.higherIsBetter !== "boolean") return null;
      const options = { ...base, target: isolate(value(target, unit)) };
      return p.higherIsBetter
        ? t("health.reason.targetAtLeast", { ...options, defaultValue: "{{measure}} {{value}} (target ≥ {{target}})" })
        : t("health.reason.targetAtMost", { ...options, defaultValue: "{{measure}} {{value}} (target ≤ {{target}})" });
    }
    case "MEASURE_CHANGE_SINCE":
    case "MEASURE_CHANGE_PREVIOUS": {
      const delta = num(p, "delta");
      if (delta === undefined) return null;
      const options = { ...base, delta: formatDelta(delta, unit, t("health.unit.pp", "pp")) };
      if (reason.code === "MEASURE_CHANGE_PREVIOUS") {
        return t("health.reason.changePrevious", { ...options, defaultValue: "{{measure}} {{value}} ({{delta}} vs. the previous period)" });
      }
      const version = num(p, "sinceVersion");
      const since = version !== undefined ? `v${version}` : str(p, "sinceLabel");
      if (!since) return null;
      const day = str(p, "sinceDay");
      return day
        ? t("health.reason.changeSince", { ...options, since: isolate(since), day: isolate(formatShortDate(day)), defaultValue: "{{measure}} {{value}} ({{delta}} since {{since}} on {{day}})" })
        : t("health.reason.changeSinceNoDay", { ...options, since: isolate(since), defaultValue: "{{measure}} {{value}} ({{delta}} since {{since}})" });
    }
    default:
      return null;
  }
}

/** One part of a hint, or null when this UI cannot say it. */
function hintPart(t: TFunction, message: HealthMessage): string | null {
  const p: Params = message.params ?? {};
  switch (message.code) {
    case "NO_DATA":
      return t("health.hint.noData", "No data in this period");
    case "NO_TURNS_IN_WINDOW":
      return t("health.hint.noTurnsInWindow", "This version has no turns in this window");
    case "FEW_SAMPLES": {
      const count = num(p, "minimum");
      if (count === undefined) return null;
      switch (p.sample) {
        case "turns":
          return t("health.hint.fewTurns", { count, defaultValue: "Fewer than {{count}} turns in this period" });
        case "timedTurns":
          return t("health.hint.fewTimedTurns", { count, defaultValue: "Fewer than {{count}} timed turns in this period" });
        case "sessions":
          return t("health.hint.fewSessions", { count, defaultValue: "Fewer than {{count}} sessions in this period" });
        case "engagedSessions":
          return t("health.hint.fewEngagedSessions", { count, defaultValue: "Fewer than {{count}} engaged sessions in this period" });
        case "resolvedSessions":
          return t("health.hint.fewResolvedSessions", { count, defaultValue: "Fewer than {{count}} resolved sessions in this period" });
        case "conversationRatings":
          return t("health.hint.fewConversationRatings", { count, defaultValue: "Fewer than {{count}} conversation ratings in this period" });
        case "ratedReplies":
          return t("health.hint.fewRatedReplies", { count, defaultValue: "Fewer than {{count}} rated replies in this period" });
        case "users":
          return t("health.hint.fewUsers", { count, defaultValue: "Fewer than {{count}} users in this period" });
        default:
          return null;
      }
    }
    case "OUTCOMES_UNAVAILABLE":
      return t("health.hint.outcomesUnavailable", "Older than the turn-row retention, or the session outcomes could not be read");
    case "NO_CLOSED_SESSIONS":
      return t("health.hint.noClosedSessions", "No engaged session closed in this period");
    case "LOW_OUTCOME_COVERAGE": {
      const coverage = num(p, "coverage");
      const required = num(p, "required");
      if (coverage === undefined || required === undefined) return null;
      const [covered, needed] = shortfall(coverage, required);
      return t("health.hint.lowOutcomeCoverage", {
        coverage: isolate(covered),
        required: isolate(needed),
        defaultValue:
          "Outcome coverage {{coverage}} is below the {{required}} this rate needs: map the actions that end sessions (healthConfig.outcomes, see outcome-suggestions)",
      });
    }
    case "RATINGS_UNAVAILABLE":
      return t("health.hint.ratingsUnavailable", "Ratings could not be read");
    case "MIXED_APDEX_THRESHOLDS":
      return t("health.hint.mixedApdexThresholds", "Days of this period were rolled up with different Apdex thresholds (eddi.health.apdex-t)");
    case "APDEX_THRESHOLD_CHANGED":
      return t("health.hint.apdexThresholdChanged", "Not compared: the two periods were rolled up with different Apdex thresholds (eddi.health.apdex-t)");
    case "USAGE_UNAVAILABLE":
      return t("health.hint.usageUnavailable", "Older than the turn-row retention: people and sessions are not counted");
    case "NOT_ROLLED_UP":
      return t("health.hint.notRolledUp", "Not rolled up yet: the sessions are counted, their spend is not");
    case "OUTCOMES_PENDING":
      return t("health.hint.outcomesPending", "Outcomes are still being evaluated");
    case "OUTCOMES_PENDING_THROUGH": {
      const through = str(p, "through");
      return through
        ? t("health.hint.outcomesPendingThrough", { date: isolate(formatShortDate(through)), defaultValue: "Outcomes are still being evaluated (through {{date}})" })
        : null;
    }
    case "OUTCOMES_PROGRESS_UNREADABLE":
      return t("health.hint.outcomesProgressUnreadable", "Outcome evaluation progress could not be read");
    case "IGNORED_IN_STATUS": {
      const until = str(p, "until");
      const reason = str(p, "reason");
      // The reason is the administrator's own note: shown as written.
      return until && reason
        ? t("health.hint.ignoredInStatus", { date: isolate(formatShortDate(until)), reason: isolate(reason), defaultValue: "Ignored in the status until {{date}}: {{reason}}" })
        : null;
    }
    case "BUSINESS_NO_EVENTS":
      return t("health.hint.businessNoEvents", "No event of this type matched a session in this period");
    case "BUSINESS_EVENTS_UNAVAILABLE":
      return t("health.hint.businessEventsUnavailable", "Business events could not be read");
    case "BUSINESS_EVENTS_RETENTION":
      return t("health.hint.businessEventsRetention", "Business events are kept as long as turn rows (eddi.health.facts-retention)");
    default:
      return null;
  }
}

/** All the parts in the app's language, or null when any of them cannot be said (never half a hint). */
function hintParts(t: TFunction, messages: unknown): string | null {
  if (!Array.isArray(messages) || messages.length === 0) return null;
  const parts = (messages as HealthMessage[]).map((m) => hintPart(t, m));
  return parts.every((part): part is string => part !== null) ? parts.join(" · ") : null;
}

/** A measure's or a portfolio row's hint; the server's English when it cannot be translated. */
export function hintText(t: TFunction, hint: string | null | undefined, messages: HealthMessage[] | null | undefined): string | null {
  if (!hint) return null;
  return hintParts(t, messages) ?? hint;
}

/** Why an agent has its status, in the app's language; the server's English for an unknown code. */
export function reasonText(t: TFunction, reason: Reason): string {
  const p: Params = reason.params ?? {};
  switch (reason.code) {
    case "RESOLUTION_MOSTLY_SILENCE": {
      const share = num(p, "share");
      return share === undefined
        ? reason.text
        : t("health.reason.mostlySilence", {
            share: isolate(value(share, "ratio")),
            defaultValue: "Resolution rests mostly on silence: {{share}} of resolved sessions are assumed because people went quiet",
          });
    }
    case "NOT_ENOUGH_DATA": {
      if (p.hints === undefined) return t("health.reason.notEnoughData", "Not enough data in this period");
      const hints = hintParts(t, p.hints);
      return hints === null ? reason.text : t("health.reason.notEnoughDataBecause", { hints, defaultValue: "Not enough data: {{hints}}" });
    }
    case "MEASURE_BAND":
    case "MEASURE_TARGET":
    case "MEASURE_CHANGE_SINCE":
    case "MEASURE_CHANGE_PREVIOUS":
      return measureReason(t, reason, p) ?? reason.text;
    default:
      return reason.text;
  }
}
