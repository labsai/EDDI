/**
 * Re-applying an edit to a newer stored version — what a section of the Mail
 * control tab does after a 409 (someone else saved in between), and what the
 * channel page's `adoptStoredVersion` does for the whole document.
 *
 * `base` is the stored value the edit started from, `draft` the edit, `stored`
 * the value now stored. A field the user changed (draft differs from base)
 * keeps the user's value; every other field takes the stored one. A key the
 * user removed stays removed; one they added is kept.
 */

function same(a: unknown, b: unknown): boolean {
  return JSON.stringify(a) === JSON.stringify(b);
}

/** Field by field over one record. */
export function rebaseRecord<T extends object>(draft: T, base: T, stored: T): T {
  const d = draft as Record<string, unknown>;
  const b = base as Record<string, unknown>;
  const out: Record<string, unknown> = { ...(stored as Record<string, unknown>) };
  const keys = new Set([...Object.keys(d), ...Object.keys(b)]);
  for (const key of keys) {
    if (same(d[key], b[key])) continue;
    if (d[key] === undefined) delete out[key];
    else out[key] = d[key];
  }
  return out as T;
}

/**
 * Over a list of records matched by `keyOf` (targets by name): an item of
 * `stored` the user edited gets their changed fields; an item the user did not
 * touch, or one only the newer version has, is taken as stored.
 */
export function rebaseList<T extends object>(draft: readonly T[], base: readonly T[], stored: readonly T[], keyOf: (item: T) => string): T[] {
  return stored.map((item) => {
    const key = keyOf(item);
    const was = base.find((b) => keyOf(b) === key);
    const now = draft.find((d) => keyOf(d) === key);
    if (!was || !now || same(was, now)) return item;
    return rebaseRecord(now, was, item);
  });
}

/** Whether the edit still changes anything once applied to `stored`. */
export function changesSomething(draft: unknown, stored: unknown): boolean {
  return !same(draft, stored);
}
