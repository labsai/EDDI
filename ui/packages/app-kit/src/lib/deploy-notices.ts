import { requestPersonalAccountDecision, wasDeployedUnapproved } from "../hooks/use-personal-account-approval";
import type { DeploymentNotice } from "./api/agents";

/**
 * What a deployment's preflight notices lead to. Loaded only when there is a
 * notice, so none of it weighs on first load.
 */

/** Stable code of the notice "this agent acts with people's own accounts and is not approved yet". */
export const PERSONAL_ACCOUNTS_NEED_APPROVAL = "PERSONAL_ACCOUNTS_NEED_APPROVAL";

export interface NoticeTarget {
  agentId: string;
  agentName?: string;
  version: number;
  environment: string;
}

export type NoticeVerdict =
  /** The deploy would be refused: do not start it; `message` says why and what to do. */
  | { kind: "blocked"; message: string }
  | { kind: "cancel" }
  /** Deploy `version` (the approved one, when an approval was just given). `said` was already told to the person. */
  | { kind: "deploy"; version: number; said?: string };

/** The blocking notices' sentences, or `null` when nothing blocks the deploy. */
export function blockingMessage(notices: readonly DeploymentNotice[]): string | null {
  const blocking = notices.filter((notice) => notice.blocking);
  return blocking.length === 0 ? null : blocking.map((notice) => notice.message).join("\n\n");
}

/**
 * Before a deploy: stop on a blocking notice, and ask about an agent that acts
 * with people's own accounts and is not approved. Asked once per version: an
 * answer given for exactly this version stands.
 */
export async function settleNotices(target: NoticeTarget, notices: readonly DeploymentNotice[]): Promise<NoticeVerdict> {
  const blocked = blockingMessage(notices);
  if (blocked) return { kind: "blocked", message: blocked };
  const approval = notices.find((notice) => notice.code === PERSONAL_ACCOUNTS_NEED_APPROVAL);
  if (!approval) return { kind: "deploy", version: target.version };
  const answeredBefore = wasDeployedUnapproved(target.agentId, target.version);
  const decision = await requestPersonalAccountDecision({ ...target, message: approval.message });
  if (decision?.kind === "cancel") return { kind: "cancel" };
  // The approval saved a new version; that one is what gets deployed.
  if (decision?.kind === "approved") return { kind: "deploy", version: decision.approvedVersion };
  // Said in the dialog (now, or earlier for this same version): the deploy's own
  // warning would only repeat it. With no dialog to say it, the warning stays.
  return { kind: "deploy", version: target.version, ...(decision !== null || answeredBefore ? { said: approval.message } : {}) };
}
