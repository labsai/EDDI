/**
 * The pending edits of an email integration's sender allowlist and blocklist:
 * entries marked to be added or removed and not yet applied. Held by the channel
 * page and edited by `EmailSenderListsEditor`; kept out of the component module so
 * that it exports components only.
 */
export type ListName = "allow" | "block";

/** Entries marked to be added or removed, not yet applied. */
export interface SenderEdits {
  add: Record<ListName, string[]>;
  remove: Record<ListName, string[]>;
}

export const NO_SENDER_EDITS: SenderEdits = { add: { allow: [], block: [] }, remove: { allow: [], block: [] } };

export function hasSenderEdits(edits: SenderEdits): boolean {
  return (["allow", "block"] as const).some((l) => edits.add[l].length > 0 || edits.remove[l].length > 0);
}

/** The pending edits that a stored change did not carry. */
export function withoutSent(pending: SenderEdits, sent: SenderEdits): SenderEdits {
  const rest = (kind: "add" | "remove", list: ListName) => pending[kind][list].filter((e) => !sent[kind][list].includes(e));
  return {
    add: { allow: rest("add", "allow"), block: rest("add", "block") },
    remove: { allow: rest("remove", "allow"), block: rest("remove", "block") },
  };
}
