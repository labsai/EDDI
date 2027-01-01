import { api } from "@eddi/app-kit/lib/api-client";
import { nameSeg, userIdNeedsBodyRoute } from "@eddi/app-kit/lib/api/path-segment";

/* ─── Types ─── */

/**
 * What the erasure cascade actually did.
 *
 * Every counter is named as EDDI names it. `logsPseudonymized` in particular:
 * this module called it `logEntriesPseudonymized`, a name the backend has never
 * sent, so the "Logs Pseudonymized" tile rendered `undefined` on every run.
 */
export interface GdprDeletionResult {
  userId: string;
  memoriesDeleted: number;
  conversationsDeleted: number;
  conversationMappingsDeleted: number;
  logsPseudonymized: number;
  auditEntriesPseudonymized: number;
  /**
   * Audit ledger rows whose recorded content (prompt, response, LLM detail, tool
   * calls) was replaced by a `gdprRedaction` marker (EDDI 6.6+). The rows
   * themselves are kept — sequence, time, actions and cost — so the chain stays
   * gap-free. `0` under `eddi.audit.erasure-mode=pseudonymize`, which keeps the
   * content (a legal hold); absent on an older EDDI, which never redacted it.
   */
  auditEntriesRedacted?: number;
  attachmentsDeleted: number;
  journalEntriesDeleted: number;
  checkpointsDeleted: number;
  groupConversationsDeleted: number;
  sharedArtifactsDeleted: number;
  schedulesDeleted: number;
  /** Further counters by step name, such as `teamDocumentsDeleted`. */
  additionalDeleted?: Record<string, number>;
  /**
   * Cascade steps that failed. Non-empty means some of the user's data may
   * still exist, and the erasure must NOT be reported to the data subject as
   * fulfilled.
   */
  failedSteps: string[];
  /**
   * What was kept and needs a human look, one display string per item (EDDI
   * 6.8+): documents the person added to a team's library, which can themselves
   * contain the person's data. Absent on an older EDDI.
   */
  reviewItems?: string[];
  /**
   * Data of this user that is still stored although no step failed, one display
   * string per item: its removal is on record, and the item says what has to be
   * done, by EDDI's own retry or by an administrator. Non-empty means not
   * `complete`. Absent on an older EDDI.
   */
  outstanding?: string[];
  completedAt?: string;
  /** Derived by EDDI: `failedSteps` and `outstanding` are empty. */
  complete: boolean;
}

/** One conversation in an export bundle. */
export interface UserDataExport {
  userId: string;
  exportedAt?: string;
  memories: unknown[];
  conversations: unknown[];
  managedConversations: unknown[];
  auditEntries: unknown[];
  attachments: unknown[];
  /** How many conversations exist, which `conversations.length` may undercut. */
  totalConversations: number;
  /** Whether the per-request conversation cap bit. */
  conversationsTruncated: boolean;
  /** Conversations the exporter could not load, and which are therefore absent. */
  failedConversationIds: string[];
  /** Sections a database error left empty or incomplete; a new export may fill them. */
  failedCategories: string[];
  /** Whether the user has more audit entries than the bundle may hold. */
  auditEntriesTruncated: boolean;
  /**
   * Personal-data categories this exporter does not reach yet.
   *
   * Always non-empty today: EDDI erases schedules and HITL journal entries as
   * this user's personal data and does not export them, and documents the user
   * added to a team's library (`teamDocuments`) are not listed either.
   */
  omittedCategories: string[];
  /**
   * Whether this bundle covers everything EDDI holds on the user. False today
   * on every call, because `omittedCategories` is never empty.
   */
  complete: boolean;
}

/* ─── API Functions ─── */

const BASE = "/admin/gdpr";

/**
 * The same operations with the user id in the body, for an id that cannot be a
 * URL path segment (`userIdNeedsBodyRoute`: a backslash, say). Same role, same
 * statuses, same result bodies.
 */
const SUBJECT_BASE = "/admin/gdpr-subject";

/**
 * HTTP 207 Multi-Status, which erasure and export both answer when the result
 * is partial.
 *
 * 207 is inside the 2xx range, so `response.ok` is true and the plain
 * `api.delete` / `api.get` could not tell it from a 200. That is why both calls
 * below take the envelope: reporting a partial erasure as fulfilled, or an
 * incomplete bundle as a complete Article 15 answer, is the one failure mode
 * these endpoints exist to prevent — and the data subject is the one reader who
 * cannot check it.
 */
export const MULTI_STATUS = 207;

/**
 * GDPR Art. 17 — Cascade erasure of all user data.
 *
 * Trust `complete` over the status where they disagree: the status is derived
 * from it, and an older backend sends neither.
 */
export async function deleteUserData(
  userId: string,
): Promise<GdprDeletionResult> {
  const response = userIdNeedsBodyRoute(userId)
    ? await api.postWithResponse<GdprDeletionResult>(`${SUBJECT_BASE}/erase`, { userId })
    : await api.deleteWithResponse<GdprDeletionResult>(`${BASE}/${nameSeg(userId)}`);
  return normaliseDeletion(response.data, response.status);
}

/** GDPR Art. 15/20 — Export all user data as JSON. */
export async function exportUserData(
  userId: string,
): Promise<UserDataExport> {
  const response = userIdNeedsBodyRoute(userId)
    ? await api.postWithResponse<UserDataExport>(`${SUBJECT_BASE}/export`, { userId })
    : await api.getWithResponse<UserDataExport>(`${BASE}/${nameSeg(userId)}/export`);
  return normaliseExport(response.data, response.status);
}

/**
 * Fill in `complete` when the backend did not send it.
 *
 * An EDDI predating the 207 work sends neither `complete` nor `failedSteps`,
 * and answers 200. Defaulting the field to `false` there would tell a DPO that
 * a clean erasure had failed; defaulting to `true` on a 207 would undo the
 * whole point. So the status decides when the field is absent, and the field
 * decides when it is present.
 */
function normaliseDeletion(
  data: GdprDeletionResult,
  status: number,
): GdprDeletionResult {
  const failedSteps = data?.failedSteps ?? [];
  const outstanding = data?.outstanding?.length ?? 0;
  return {
    ...data,
    failedSteps,
    complete: data?.complete ?? (status !== MULTI_STATUS && failedSteps.length === 0 && outstanding === 0),
  };
}

function normaliseExport(data: UserDataExport, status: number): UserDataExport {
  const omittedCategories = data?.omittedCategories ?? [];
  const failedConversationIds = data?.failedConversationIds ?? [];
  const failedCategories = data?.failedCategories ?? [];
  const auditEntriesTruncated = data?.auditEntriesTruncated ?? false;
  const truncated = data?.conversationsTruncated ?? false;
  return {
    ...data,
    omittedCategories,
    failedConversationIds,
    failedCategories,
    auditEntriesTruncated,
    conversationsTruncated: truncated,
    complete:
      data?.complete ??
      (status !== MULTI_STATUS &&
        !truncated &&
        !auditEntriesTruncated &&
        failedCategories.length === 0 &&
        omittedCategories.length === 0 &&
        failedConversationIds.length === 0),
  };
}

/** GDPR Art. 18 — Restrict processing for a user. */
export async function restrictProcessing(userId: string): Promise<void> {
  if (userIdNeedsBodyRoute(userId)) return api.post(`${SUBJECT_BASE}/restrict`, { userId });
  return api.post(`${BASE}/${nameSeg(userId)}/restrict`);
}

/** GDPR Art. 18 — Remove processing restriction. */
export async function unrestrictProcessing(userId: string): Promise<void> {
  if (userIdNeedsBodyRoute(userId)) return api.post(`${SUBJECT_BASE}/unrestrict`, { userId });
  return api.delete(`${BASE}/${nameSeg(userId)}/restrict`);
}

/** GDPR Art. 18 — Check processing restriction status. */
export async function isProcessingRestricted(
  userId: string,
): Promise<boolean> {
  if (userIdNeedsBodyRoute(userId)) {
    return api.post<boolean>(`${SUBJECT_BASE}/restriction`, { userId });
  }
  return api.get<boolean>(`${BASE}/${nameSeg(userId)}/restrict`);
}
