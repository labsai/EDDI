import { api } from "@eddi/app-kit/lib/api-client";
import { seg } from "@eddi/app-kit/lib/api/path-segment";

/**
 * The audit ledger's integrity check, as the backend computes it.
 *
 * Kept apart from `audit.ts` (the trail reads) because it answers a different
 * question: the trail says what was recorded, this says whether the record can
 * be trusted. The audit screen used to answer the second question from the
 * first — a green shield whenever every entry merely *had* an `hmac` field —
 * so a forged or edited entry, or a deleted one, looked exactly as intact as a
 * genuine one.
 */

/** Per-entry outcome (`AuditVerificationStatus`). */
export type AuditEntryStatus =
  | "VALID"
  | "VALID_RECOVERED"
  | "INVALID"
  | "UNSIGNED"
  /**
   * No HMAC although this deployment was already signing when the entry was
   * written: the signature was removed, or a node ran without the signing key.
   * Counted in `invalid`.
   */
  | "SIGNATURE_REMOVED"
  | "SIGNING_DISABLED"
  /** An HMAC key this deployment recorded as having signed entries, but no longer holds. */
  | "UNKNOWN_KEY"
  /** The HMAC matches, but the agent's signature on the entry does not verify. */
  | "AGENT_SIGNATURE_INVALID"
  /**
   * The HMAC matches, but the agent signature cannot vouch for the entry: it is
   * missing where the agent version would have signed, its key was revoked
   * since, or its agent was deleted permanently. Counted in
   * `agentSignatureUnproven`, never as tampering.
   */
  | "AGENT_SIGNATURE_MISSING"
  | "AGENT_KEY_REVOKED"
  | "AGENT_KEY_UNAVAILABLE"
  /**
   * The HMAC matches and the agent signature verifies, but its key is a legacy
   * one: the agent superseded it since, or its algorithm is below the minimum
   * now in force. Old evidence, told apart from new: counted in
   * `agentSignatureLegacy`, neither as tampering nor as unproven.
   */
  | "AGENT_KEY_LEGACY";

/** Continuity of the per-conversation sequence chain. */
export type AuditChainStatus = "INTACT" | "BROKEN" | "INCOMPLETE" | "UNAVAILABLE" | "NOT_APPLICABLE";

export interface AuditEntryProblem {
  entryId: string;
  conversationId: string;
  sequence: number;
  timestamp: string;
  status: AuditEntryStatus;
  hmacVersion?: string | null;
}

/** `AuditVerificationReport` — see the Java record for the full semantics. */
export interface AuditVerificationReport {
  /** `task`: records of no conversation, such as administrative actions or the team library's. */
  scope: "conversation" | "agent" | "task";
  scopeId: string;
  /** False: this deployment has no signing key, so nothing was checked. */
  signingEnabled: boolean;
  entriesChecked: number;
  valid: number;
  recovered: number;
  /** Pre-v4 entries counted in `invalid` that were not searched — "not proven", not "disproven". */
  recoverySkipped: number;
  invalid: number;
  unsigned: number;
  /** Content proven by the HMAC, agent signature unable to vouch — "not proven", not "disproven". */
  agentSignatureUnproven: number;
  /**
   * Entries whose agent signature verifies under a legacy key (`AGENT_KEY_LEGACY`).
   * Does not stop a report from being clean. Absent from backends older than the field.
   */
  agentSignatureLegacy?: number;
  chainStatus: AuditChainStatus;
  missingSequences: number[];
  undeliveredSequences: number[];
  duplicateSequences: number[];
  problems: AuditEntryProblem[];
  verifiedAt: string;
}

const BASE = "/auditstore/verify";

/** `GET /auditstore/verify/{conversationId}` — HMACs plus the sequence chain. */
export function verifyConversationAudit(conversationId: string): Promise<AuditVerificationReport> {
  return api.get<AuditVerificationReport>(`${BASE}/${seg(conversationId)}`);
}

/** `GET /auditstore/verify/agent/{agentId}` — HMACs only; the chain is not applicable across conversations. */
export function verifyAgentAudit(agentId: string, agentVersion?: number | null): Promise<AuditVerificationReport> {
  const query = agentVersion != null ? `?agentVersion=${agentVersion}` : "";
  return api.get<AuditVerificationReport>(`${BASE}/agent/${seg(agentId)}${query}`);
}

/**
 * What the screen may claim about a report.
 *
 * - `verified` — every checked entry's signature recomputed and the chain has
 *   no hole: the only state that earns a green shield.
 * - `tampered` — at least one signature is disproven, or the chain is broken
 *   (an entry was removed).
 * - `unverified` — nothing is disproven, but something could not be checked:
 *   unsigned entries, a key this deployment no longer holds, legacy entries the
 *   recovery budget did not reach, agent signatures that cannot vouch,
 *   ledger-side gaps, duplicates.
 * - `signing-disabled` — no signing key, so nothing was checked at all.
 *
 * Mirrors `AuditVerificationReport.intact()` / `tamperingSuspected()`, which the
 * backend does not serialize, with one refinement: an `UNKNOWN_KEY` entry is
 * counted in `invalid` there, but it means "the key to check this is missing",
 * not "this was forged", so it lands in `unverified`.
 */
export type AuditVerdict = "verified" | "tampered" | "unverified" | "signing-disabled";

export function auditVerdict(report: AuditVerificationReport, loadedCount = 0): AuditVerdict {
  if (!report.signingEnabled) return "signing-disabled";
  const unknownKey = unknownKeyCount(report);
  const disproven = Math.max(0, report.invalid - Math.min(report.recoverySkipped, report.invalid) - unknownKey);
  if (disproven > 0 || report.chainStatus === "BROKEN") return "tampered";
  const chainOk = report.chainStatus === "INTACT" || report.chainStatus === "NOT_APPLICABLE";
  const clean =
    report.invalid === 0 &&
    report.unsigned === 0 &&
    report.agentSignatureUnproven === 0 &&
    chainOk &&
    (report.duplicateSequences?.length ?? 0) === 0 &&
    uncoveredCount(report, loadedCount) === 0;
  return clean ? "verified" : "unverified";
}

/**
 * Loaded entries the report did not cover.
 *
 * The verify endpoints check a window of the most recent entries (1,000 unless
 * a `limit` is sent), while the timeline pages in 100 at a time. Both read the
 * same store query newest-first (`IAuditStore.getEntries` /
 * `getEntriesByAgent`), so the checked window is the first `entriesChecked`
 * loaded rows and anything past it — older pages, or rows that arrived after
 * the report — was never looked at. A verdict over the window must not be
 * shown as a verdict over everything on screen.
 *
 * This counts rows only. A refreshed newest page can swap in newer rows while
 * the count stays put, so it cannot see those; the audit page handles them by
 * timing instead (`reportStale` in `pages/audit.tsx`: no verified verdict for a
 * report requested before the newest page was read).
 */
export function uncoveredCount(report: AuditVerificationReport, loadedCount: number): number {
  return Math.max(0, loadedCount - report.entriesChecked);
}

/** Entries signed with a key this deployment no longer holds. */
export function unknownKeyCount(report: AuditVerificationReport): number {
  return (report.problems ?? []).filter((p) => p.status === "UNKNOWN_KEY").length;
}

/** Entries that should carry a signature and carry none. Counted in `invalid`. */
export function signatureRemovedCount(report: AuditVerificationReport): number {
  return (report.problems ?? []).filter((p) => p.status === "SIGNATURE_REMOVED").length;
}

/**
 * Entries whose content is intact but whose agent signature was altered or
 * forged. Counted in `invalid` with the entries whose content was changed, which
 * is the opposite finding, so the screen tells the two apart.
 */
export function agentSignatureInvalidCount(report: AuditVerificationReport): number {
  return (report.problems ?? []).filter((p) => p.status === "AGENT_SIGNATURE_INVALID").length;
}
