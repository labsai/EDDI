import type { AgentGroupConfiguration, NegotiationConfig } from "./api/groups";

/**
 * Defaults and ceilings of the backend's `AgentGroupConfiguration.NegotiationConfig`.
 * The block is a DEFAULT, not a switch: without it a negotiation runs with these
 * defaults. The backend cuts a number above its ceiling without saying so, which
 * is why the form refuses one instead.
 */
export const NEGOTIATION_LIMITS = {
  maxConcessionsPerMove: { fallback: 5, max: 20 },
  maxLedgerConcessions: { fallback: 50, max: 500 },
  maxRenderedConcessions: { fallback: 20, max: 100 },
} as const satisfies Record<keyof NegotiationConfig, { fallback: number; max: number }>;

export type NegotiationLimit = keyof typeof NEGOTIATION_LIMITS;

/** The number that applies: the stored one, else the default (0 and below read as unset). */
export function effectiveNegotiationLimit(block: NegotiationConfig | null | undefined, key: NegotiationLimit): number {
  const v = block?.[key];
  return typeof v === "number" && v > 0 ? v : NEGOTIATION_LIMITS[key].fallback;
}

/** What is wrong with one limit; `undefined` when it may be saved. */
export function negotiationLimitProblem(
  block: NegotiationConfig | null | undefined,
  key: NegotiationLimit,
): "atLeast" | "atMost" | undefined {
  const v = block?.[key];
  if (v == null) return undefined;
  if (!Number.isInteger(v) || v < 1) return "atLeast";
  return v > NEGOTIATION_LIMITS[key].max ? "atMost" : undefined;
}

export function negotiationHasProblems(block: NegotiationConfig | null | undefined): boolean {
  return (Object.keys(NEGOTIATION_LIMITS) as NegotiationLimit[]).some((k) => negotiationLimitProblem(block, k) !== undefined);
}

/** Whether the group can write to the concession ledger: only a BARGAIN phase does. */
export function groupNegotiates(config: Pick<AgentGroupConfiguration, "style" | "phases">): boolean {
  if (config.phases && config.phases.length > 0) return config.phases.some((p) => p.type === "BARGAIN");
  return config.style === "NEGOTIATION";
}
