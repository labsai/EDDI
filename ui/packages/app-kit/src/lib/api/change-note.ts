import { CHANGE_NOTE_HEADER } from "../api-client";

export const CHANGESET_HEADER = "X-EDDI-Changeset";
export const CHANGE_CLIENT_HEADER = "X-EDDI-Client";

/** The app a write came from, as the change history names it. */
export type ChangeClient = "manager" | "workforce";

/** One save, as the change history records it: why, and which writes belong together. */
export interface ChangeInfo {
  /** The author's reason; blank or absent sends none. */
  note?: string;
  /** The same id on every write of one save. */
  changesetId: string;
}

/** A new save, with its own changeset id. */
export function newChange(note?: string): ChangeInfo {
  return { note, changesetId: newChangesetId() };
}

/**
 * `crypto.randomUUID` exists only in a secure context, and a Manager opened over
 * plain HTTP on a LAN address is not one. The id only groups rows for display.
 */
function newChangesetId(): string {
  if (typeof crypto.randomUUID === "function") return crypto.randomUUID();
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, "0")).join("");
}

/** The headers a configuration write carries for this change; none without one. */
export function changeHeaders(
  change: ChangeInfo | undefined,
  client: ChangeClient = "manager",
): Record<string, string> | undefined {
  if (!change) return undefined;
  const note = change.note?.trim();
  return {
    [CHANGE_CLIENT_HEADER]: client,
    [CHANGESET_HEADER]: change.changesetId,
    // Percent-encoded UTF-8: a header cannot carry it raw. A lone surrogate, which
    // encodeURIComponent throws on, is replaced.
    ...(note ? { [CHANGE_NOTE_HEADER]: encodeURIComponent(note.replace(/\p{Surrogate}/gu, "\uFFFD")) } : {}),
  };
}
