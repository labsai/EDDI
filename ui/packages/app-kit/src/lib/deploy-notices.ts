import { toast } from "sonner";
import { requestPersonalAccountDecision, wasDeployedUnapproved } from "../hooks/use-personal-account-approval";
import type { DeploymentNotice, DeployResult } from "./api/agents";

/**
 * What a deployment's preflight notices and a deploy's warnings lead to. Loaded
 * only when there is a notice or a warning, so none of it weighs on first load.
 */

/** Stable code of the notice "this agent acts with people's own accounts and is not approved yet". */
export const PERSONAL_ACCOUNTS_NEED_APPROVAL = "PERSONAL_ACCOUNTS_NEED_APPROVAL";
/** Stable code of the notice "a personal knowledge base is not searched until its owner approves". */
export const KNOWLEDGE_BASE_NEEDS_APPROVAL = "KNOWLEDGE_BASE_NEEDS_APPROVAL";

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
  | { kind: "deploy"; version: number; said?: string[] };

/** The blocking notices' sentences, or `null` when nothing blocks the deploy. */
export function blockingMessage(notices: readonly DeploymentNotice[]): string | null {
  const blocking = notices.filter((notice) => notice.blocking);
  return blocking.length === 0 ? null : blocking.map((notice) => notice.message).join("\n\n");
}

/**
 * Before a deploy: stop on a blocking notice, and ask about what the agent is
 * not approved for: people's own accounts, and the person's own knowledge bases.
 * Each is asked once per version: an answer given for exactly this version
 * stands. A knowledge base of somebody else is not asked about, because only its
 * owner can answer; the deploy's warning says whom to ask.
 */
export async function settleNotices(target: NoticeTarget, notices: readonly DeploymentNotice[]): Promise<NoticeVerdict> {
  const blocked = blockingMessage(notices);
  if (blocked) return { kind: "blocked", message: blocked };
  let version = target.version;
  const said: string[] = [];
  const approval = notices.find((notice) => notice.code === PERSONAL_ACCOUNTS_NEED_APPROVAL);
  if (approval) {
    const answeredBefore = wasDeployedUnapproved(target.agentId, version);
    const decision = await requestPersonalAccountDecision({ ...target, message: approval.message });
    if (decision?.kind === "cancel") return { kind: "cancel" };
    // The approval saved a new version; that one is what gets deployed.
    if (decision?.kind === "approved") version = decision.approvedVersion;
    // Said in the dialog (now, or earlier for this same version): the deploy's own
    // warning would only repeat it. With no dialog to say it, the warning stays.
    else if (decision !== null || answeredBefore) said.push(approval.message);
  }
  const mine = notices.filter((notice) => notice.code === KNOWLEDGE_BASE_NEEDS_APPROVAL && notice.knowledgeBase?.mine);
  if (mine.length > 0) {
    const messages = mine.map((notice) => notice.message);
    const answeredBefore = wasDeployedUnapproved(target.agentId, version, "knowledge-base");
    const decision = await requestPersonalAccountDecision({
      ...target,
      version,
      message: messages.join("\n\n"),
      knowledgeBases: mine,
    });
    if (decision?.kind === "cancel") return { kind: "cancel" };
    // One that cannot be approved as it is was explained in the dialog too.
    if (decision !== null || answeredBefore) said.push(...messages);
  }
  return { kind: "deploy", version, ...(said.length > 0 ? { said } : {}) };
}

/**
 * Show what a deployment went through with. One toast per sentence, kept until
 * dismissed: each names a next step, and a toast that leaves by itself takes
 * the step with it.
 */
export function toastDeployWarnings(result: DeployResult): void {
  for (const warning of result.warnings ?? []) {
    toast.warning(warning, { id: `deploy-warning-${warning.slice(0, 80)}`, duration: Infinity, closeButton: true });
  }
}
