import type { AgentHealthConfig } from "@eddi/app-kit/lib/api/agents";

/**
 * Client-side mirror of the backend's `HealthConfigValidator`: the same limits
 * and word lists, so an agent is never sent with values the save would refuse.
 */
export const HEALTH_LIMITS = {
  maxOutcomeMappings: 100,
  maxActionLength: 128,
  minWindowHours: 1,
  maxWindowHours: 720,
  maxExternalRefs: 10,
  maxOutcomeEvents: 50,
} as const;

/** `HealthConfig.DECLARABLE_OUTCOMES`. */
export const DECLARABLE_OUTCOMES = ["RESOLVED", "ESCALATED", "DEFLECTED", "FAILED", "ABANDONED"] as const;
/** `HealthConfig.NO_OUTCOME`: count the event type, decide nothing. */
export const NO_OUTCOME = "NONE";

/** `HealthOrigins.INTERACTIVE`: the only origins whose sessions get an outcome. */
export const INTERACTIVE_ORIGINS = ["api", "email", "slack", "v1", "mcp"] as const;
/** `HealthOrigins.ALL`. */
const ALL_ORIGINS: readonly string[] = [...INTERACTIVE_ORIGINS, "agent-test", "group-member", "delegated", "schedule", "a2a", "webhook"];

/** Reserved actions that say nothing about how a conversation went (`UNMAPPABLE_ACTIONS`). */
const UNMAPPABLE_ACTIONS: readonly string[] = ["CONVERSATION_START", "PAUSE_CONVERSATION", "CONTINUE_CONVERSATION"];
const REF_NAME = /^[A-Za-z][A-Za-z0-9_.-]{0,63}$/;
const EVENT_TYPE = /^[A-Za-z0-9][A-Za-z0-9_.:/-]{0,127}$/;

const IDENTIFIER_WORDS = new Set(
  (
    "email mail phone mobile msisdn telephone tel fax ssn iban bic passport address street postcode zip zipcode dob birthday " +
    "birthdate surname firstname lastname fullname username creditcard cardnumber pan taxid nino cardno accountnumber userid"
  ).split(" "),
);
const WHOLE_NAME_WORDS = new Set(["name", "card", "account"]);
const IDENTIFIER_PHRASES = [
  "e mail",
  "first name",
  "last name",
  "full name",
  "user name",
  "credit card",
  "card number",
  "tax id",
  "national id",
  "social security",
  "date of birth",
  "zip code",
  "post code",
  "ip address",
  "user id",
  "customer number",
  "customer no",
  "account no",
  "account number",
  "card no",
  "customer name",
  "contact name",
];
const WORD_BREAK = /[^A-Za-z]+|(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])/;

/** Whether a property name looks like a personal identifier — refused unless `hashRefs` is on. */
export function looksLikeIdentifier(name: string): boolean {
  const words = name
    .split(WORD_BREAK)
    .filter(Boolean)
    .map((w) => w.toLowerCase());
  if (words.length === 1 && WHOLE_NAME_WORDS.has(words[0]!)) return true;
  if (words.some((w) => IDENTIFIER_WORDS.has(w))) return true;
  const joined = ` ${words.join(" ")} `;
  return IDENTIFIER_PHRASES.some((phrase) => joined.includes(` ${phrase} `));
}

export type MappingError = "blank" | "reserved" | "tooLong" | "eventType" | "outcome";
export type RefError = "tooMany" | "name" | "duplicate" | "identifier";
export type WindowError = "origin" | "range";

/** What is wrong with an action name, whatever outcome it maps to. */
export function actionNameError(action: string): MappingError | null {
  if (!action.trim()) return "blank";
  if (action.length > HEALTH_LIMITS.maxActionLength) return "tooLong";
  return UNMAPPABLE_ACTIONS.includes(action) ? "reserved" : null;
}

/** What is wrong with a business event type. */
export function eventTypeError(type: string): MappingError | null {
  return EVENT_TYPE.test(type) ? null : "eventType";
}

/** Whether one reference name can be saved. */
export function refNameError(name: string, hashRefs: boolean): RefError | null {
  if (!REF_NAME.test(name)) return "name";
  return !hashRefs && looksLikeIdentifier(name) ? "identifier" : null;
}

export interface HealthConfigErrors {
  outcomes: Record<string, MappingError>;
  tooManyOutcomes: boolean;
  windows: Record<string, WindowError>;
  /** The first reference that cannot be saved; `name` is absent for `tooMany`. */
  ref: { code: RefError; name?: string } | null;
  events: Record<string, MappingError>;
  tooManyEvents: boolean;
}

export function healthConfigErrors(config: AgentHealthConfig | null | undefined): HealthConfigErrors {
  const errors: HealthConfigErrors = { outcomes: {}, tooManyOutcomes: false, windows: {}, ref: null, events: {}, tooManyEvents: false };
  if (!config) return errors;
  const declarable: readonly string[] = DECLARABLE_OUTCOMES;

  const outcomes = Object.entries(config.outcomes ?? {});
  errors.tooManyOutcomes = outcomes.length > HEALTH_LIMITS.maxOutcomeMappings;
  for (const [action, outcome] of outcomes) {
    const problem = actionNameError(action) ?? (declarable.includes(outcome) ? null : "outcome");
    if (problem) errors.outcomes[action] = problem;
  }

  for (const [origin, hours] of Object.entries(config.inactivityWindowHours ?? {})) {
    if (!ALL_ORIGINS.includes(origin)) errors.windows[origin] = "origin";
    else if (!Number.isInteger(hours) || hours < HEALTH_LIMITS.minWindowHours || hours > HEALTH_LIMITS.maxWindowHours) {
      errors.windows[origin] = "range";
    }
  }

  const refs = config.externalRefs ?? [];
  if (refs.length > HEALTH_LIMITS.maxExternalRefs) {
    errors.ref = { code: "tooMany" };
  } else {
    for (const [i, name] of refs.entries()) {
      const code = refNameError(name, config.hashRefs === true) ?? (refs.indexOf(name) < i ? "duplicate" : null);
      if (code) {
        errors.ref = { code, name };
        break;
      }
    }
  }

  const events = Object.entries(config.outcomeEvents ?? {});
  errors.tooManyEvents = events.length > HEALTH_LIMITS.maxOutcomeEvents;
  for (const [type, outcome] of events) {
    // The backend reads a null outcome as "count only".
    const known = outcome === null || outcome === NO_OUTCOME || declarable.includes(outcome);
    const problem = eventTypeError(type) ?? (known ? null : "outcome");
    if (problem) errors.events[type] = problem;
  }
  return errors;
}

/** Whether the backend would refuse the configuration. */
export function healthConfigInvalid(errors: HealthConfigErrors): boolean {
  return (
    errors.tooManyOutcomes ||
    errors.tooManyEvents ||
    errors.ref !== null ||
    Object.keys(errors.outcomes).length > 0 ||
    Object.keys(errors.windows).length > 0 ||
    Object.keys(errors.events).length > 0
  );
}
