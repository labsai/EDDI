/**
 * May the Manager open a chat with the agent `platform.operator` names?
 *
 * The Manager takes the operator's agent id from that global variable. The
 * backend lets only `eddi-admin` write `platform.*` keys while authorization is
 * on, but a value can be older than that rule, or name the wrong agent by
 * mistake, and an admin types questions about the deployment into that agent and
 * approves the tool calls it proposes under their own identity.
 *
 * The check is two facts the Manager itself established when it provisioned the
 * operator, both read back from the agent store rather than from the variable:
 *
 * - **The marker.** Provisioning stamps `[eddi-platform-operator]` on the agent's
 *   descriptor (see `operator-marker.ts`). An agent without it was not set up by
 *   this screen.
 * - **The gate.** `verifyGateInstalled` reads every version of the agent document
 *   and refuses unless the per-tool-call approval gate is installed and sane.
 *
 * An operator set up before EDDI 6.6 never got the marker. Such an agent stays
 * `untrusted` — no chat, no history, no redeploy — but when it is recognisably one
 * (`isPreMarkerOperator` in `operator-discovery.ts`: a revision from before the
 * marker, an operator's name, the verified gate, and tools aimed at this very
 * instance) it is reported as `preMarker`, and the operator page then offers the
 * upgrade. That replaces it with an agent carrying the marker, so the exception
 * ends with the first upgrade.
 *
 * Neither is a signature: an editor can write a descriptor description too. Nor
 * do the checks notice a new version of the operator agent with another prompt.
 * The backend decides who may save one: an agent whose tools use
 * `${caller:token}` is saved only by the roles in
 * `eddi.caller-identity.author-roles` (`eddi-admin` unless widened). What this does is stop the Manager from walking an admin into
 * an agent that fails the checks the Manager's own provisioning always passes,
 * and it fails closed: a check that could not be completed is not a pass.
 */

export type OperatorTrustReason = "marker" | "gate" | "unreadable";

export interface OperatorTrust {
  /**
   * - `idle`: no live operator is configured, so there is nothing to check.
   * - `checking`: at least one check has not answered yet.
   * - `trusted`: both checks passed.
   * - `untrusted`: a check failed or could not be completed; chat stays off.
   */
  state: "idle" | "checking" | "trusted" | "untrusted";
  reasons: OperatorTrustReason[];
  /** The gate verifier's own explanation, when the gate is why it is untrusted. */
  gateDetail?: string;
  /** What went wrong when a check could not be completed. */
  errorDetail?: string;
  /**
   * Set on an `untrusted` operator whose only failing is that it was set up
   * before the marker existed. It may be upgraded, which replaces and retires
   * it; it may not be chatted with, redeployed or probed.
   */
  preMarker?: true;
}

/** One check's outcome, flattened from a query so this stays a pure function. */
export type CheckOutcome<T> =
  | { status: "pending" }
  | { status: "error"; error: unknown }
  | { status: "success"; value: T };

export interface TrustInputs {
  /** Whether there is an enabled operator with an agent id to check at all. */
  live: boolean;
  marker: CheckOutcome<boolean>;
  gate: CheckOutcome<{ verified: boolean; reason?: string }>;
  /**
   * Whether the agent is recognisably an operator from before the marker. Read
   * only when the marker is the sole failure; left out, the answer is no.
   */
  preMarker?: CheckOutcome<boolean>;
}

function describeError(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

export function assessOperatorTrust({ live, marker, gate, preMarker }: TrustInputs): OperatorTrust {
  if (!live) return { state: "idle", reasons: [] };

  const reasons: OperatorTrustReason[] = [];
  let gateDetail: string | undefined;
  let errorDetail: string | undefined;
  let pending = false;

  if (marker.status === "pending") pending = true;
  else if (marker.status === "error") {
    reasons.push("unreadable");
    errorDetail = describeError(marker.error);
  } else if (!marker.value) reasons.push("marker");

  if (gate.status === "pending") pending = true;
  else if (gate.status === "error") {
    if (!reasons.includes("unreadable")) reasons.push("unreadable");
    errorDetail ??= describeError(gate.error);
  } else if (!gate.value.verified) {
    reasons.push("gate");
    gateDetail = gate.value.reason;
  }

  // The one failure with a way forward. Only with the gate verified, and a check
  // that errored counts as a no, like every other check here.
  if (!pending && reasons.length === 1 && reasons[0] === "marker") {
    if (preMarker?.status === "pending") return { state: "checking", reasons: [] };
    if (preMarker?.status === "success" && preMarker.value) {
      return { state: "untrusted", reasons, preMarker: true };
    }
  }

  // A failure is final the moment one check reports it; waiting for the other
  // would only delay saying so.
  if (reasons.length > 0) return { state: "untrusted", reasons, gateDetail, errorDetail };
  if (pending) return { state: "checking", reasons: [] };
  return { state: "trusted", reasons: [] };
}
